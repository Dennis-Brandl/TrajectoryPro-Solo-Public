package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineDeps
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UnsupportedActionGateway
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.WorkflowContext
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals

/**
 * A store that records every status a workflow_instance row passes through (the reference tests'
 * AFTER UPDATE trigger), so a transient status that never survives a whole pump is visible.
 */
internal class StatusLogStore(val inner: InMemoryEngineStore = InMemoryEngineStore()) : EngineStore {
    val log = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()
    override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
        val outer = this
        val tx = object : StoreTx by outer {
            override fun updateInstance(row: InstanceRow) {
                val before = outer.instance(row.id)?.status
                outer.updateInstance(row)
                if (before != row.status) log.getOrPut(row.id) { ArrayList() }.add(row.status)
            }
        }
        tx.block()
    }
}

/**
 * Shared harness for the Task 12 ports (operator controls, cleanup networks, Back, force complete):
 * the reference tests' `seedQueued` + `pumpUntilQuiet` + `requestStop(...)` flow over an in-memory
 * store and a fake clock. A reference `{kind:'user', userId}` actor is [JANE] (standalone records
 * the operator's name; OPERATOR lines read `[by Jane Doe]` where the reference shows the user id).
 */
internal abstract class ControlTestBase {
    protected val logStore = StatusLogStore()
    protected val store: EngineStore = logStore
    protected val clock = FakeClock(T0)
    protected val engine by lazy { MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC) }

    protected fun step(oid: String, type: String, extra: String = ""): String =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    protected fun conn(from: String, to: String, handle: String? = null) =
        """{"from_step_id":"$from","to_step_id":"$to"${handle?.let { ""","source_handle_id":"$it"""" } ?: ""}}"""

    protected fun spec(oid: String, steps: List<String>, conns: List<String>, extra: String = ""): JsonElement =
        Json.parseToJsonElement(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"},""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
        )

    /** Chain connections through [oids] in order. */
    protected fun chain(vararg oids: String): List<String> = oids.toList().zipWithNext { a, b -> conn(a, b) }

    protected fun start(spec: JsonElement): String {
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        return id
    }

    protected fun pump() = engine.pumpUntilQuiet()
    protected fun advance(seconds: Long) { clock.advance(seconds * 1000) }

    /** The reference `seedInstance(db, spec, status, engineState)`: a row at [status], never run by the engine. */
    protected fun seedInstance(spec: JsonElement, status: String, engineState: String? = null, neverStarted: Boolean = false): String {
        val id = engine.createInstance(spec, emptyMap(), start = false)
        store.transaction {
            val r = instance(id)!!
            updateInstance(r.copy(
                status = status, startedAt = if (neverStarted) null else clock.nowMs, queuedAt = clock.nowMs,
                engineState = engineState?.let { Json.parseToJsonElement(it) as JsonObject } ?: r.engineState,
            ))
        }
        return id
    }

    /** The reference `insertStep(db, id, nodeOid, stepOid, stepType, state, extra)`. */
    protected fun insertStep(id: String, nodeOid: String, stepOid: String, stepType: String, state: String, f: StepRow.() -> StepRow = { this }): StepRow {
        val row = StepRow(
            id = UUID.randomUUID().toString(), instanceId = id, stepOid = stepOid, contextPath = nodeOid, state = state,
            startedAt = clock.nowMs, wakeAt = null, stepParams = JsonObject(emptyMap()), nodeOid = nodeOid, stepType = stepType,
            createdAt = clock.nowMs, updatedAt = clock.nowMs,
        ).f()
        store.transaction { upsertStep(row) }
        return row
    }

    protected fun row(id: String, oid: String): StepRow? = store.transaction { steps(id) }.firstOrNull { it.stepOid == oid }
    protected fun state(id: String, oid: String): String? = row(id, oid)?.state
    protected fun inst(id: String): InstanceRow = engine.instance(id)!!
    protected fun status(id: String): String = inst(id).status
    protected fun engineState(id: String): JsonObject = inst(id).engineState
    protected fun prop(id: String, key: String): String? = (inst(id).propertyStore[key] as? JsonPrimitive)?.content
    protected fun statuses(id: String): List<String> = logStore.log[id] ?: emptyList()

    /** (step, state, error) of every trace row, in id order (the reference's `orderBy(traceEntry.id)`). */
    protected fun trace(id: String): List<Triple<String?, String, String?>> =
        store.transaction { trace(id) }.sortedBy { it.id }.map { Triple(it.stepOid, it.state, it.error) }

    protected fun operatorTrace(id: String): List<String?> = trace(id).filter { it.second == "OPERATOR" }.map { it.third }

    /** (step, state) of every row, sorted by step oid. */
    protected fun stepStates(id: String): List<Pair<String, String>> =
        store.transaction { steps(id) }.map { it.stepOid to it.state }.sortedBy { it.first }

    protected fun submit(id: String, oid: String, action: UserAction = UserAction("submit"), index: Int? = 0) =
        accepted(engine.submit(id, oid, action, index))

    protected fun accepted(o: SubmitOutcome) = assertEquals(SubmitOutcome.Accepted, o)

    /** Run to the first park, Stop it as Jane Doe, pump. */
    protected fun runAndStop(spec: JsonElement): String {
        val id = start(spec)
        assertEquals("running", status(id))
        accepted(engine.stop(id, actor = JANE))
        pump()
        return id
    }
    protected fun rejected(o: SubmitOutcome): String = (o as SubmitOutcome.Rejected).code

    /** The reference `db.transaction(tx => openContext(...))`: a context on the live row in one store transaction. */
    protected fun <T> inContext(id: String, block: WorkflowContext.() -> T): T = store.transaction {
        val deps = EngineDeps(clock, GraalScriptRunner(), UnsupportedActionGateway, ZoneOffset.UTC, null)
        WorkflowContext.open(this, instance(id)!!, deps).block()
    }

    /** Set [key] of root step [oid] in the running instance's own spec copy to [json] (the reference's spec patch). */
    protected fun patchStep(id: String, oid: String, key: String, json: String) = store.transaction {
        val r = instance(id)!!
        val steps = (r.specJson["steps"] as kotlinx.serialization.json.JsonArray).map { s ->
            val o = s as JsonObject
            if ((o["oid"] as JsonPrimitive).content == oid) JsonObject(o + (key to Json.parseToJsonElement(json))) else o
        }
        updateInstance(r.copy(specJson = JsonObject(r.specJson + ("steps" to kotlinx.serialization.json.JsonArray(steps)))))
    }

    /** Capture SEVERE/WARNING log lines of [loggerName] while [block] runs (the reference's `console.error` spy). */
    protected fun <T> captureLog(loggerName: String, block: () -> T): Pair<T, List<String>> {
        val lines = ArrayList<String>()
        val logger = Logger.getLogger(loggerName)
        val h = object : Handler() {
            override fun publish(r: LogRecord) { lines.add(r.message) }
            override fun flush() {}
            override fun close() {}
        }
        logger.addHandler(h)
        try { return block() to lines } finally { logger.removeHandler(h) }
    }

    protected companion object {
        const val JANE = "Jane Doe"
        const val CLEANUP_LOGGER = "com.trajectorypro.solo.engine.core.OperatorCleanup"
        const val ENV_SPECS =
            """"environment_specifications":[{"local_id":"env","oid":"env-1","version":"1.0.0","last_modified_date":"2026-01-01",""" +
                """"included_actions":[{"action_oid":"act-1","action_name":"DoThing","action_library":"lib-1"}]}]"""
        const val WAIT_FOREVER = """"script_config":{"source":"return false;","repeat":{"cycle_seconds":600}}"""
        const val THROW = """"script_config":{"source":"throw new Error(\"boom\");"}"""
        const val SAFE_SRC = """"script_config":{"source":"var x = 1;"}"""
        fun ret(command: String, extra: String = "") = """"return_config":{"command":"$command"${if (extra.isEmpty()) "" else ",$extra"}}"""
    }
}
