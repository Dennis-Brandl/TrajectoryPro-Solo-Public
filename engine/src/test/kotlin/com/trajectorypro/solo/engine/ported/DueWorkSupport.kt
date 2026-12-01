package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 2026-01-01T00:00:00.000Z, the reference tests' fake-clock start. */
internal const val T0 = 1_767_225_600_000L

internal fun at(seconds: Long): Long = T0 + seconds * 1000

/**
 * Shared harness for the gate / repeating-script ports: a fake clock driven through
 * `pumpUntilQuiet()` (the reference's `pumpUntilQuiet(db, deps)`) over an in-memory store. Where a
 * reference test edits a row directly (`db.update(...)`), the tests use [store] the same way.
 */
internal abstract class DueWorkTestBase {
    protected val store = InMemoryEngineStore()
    protected val clock = FakeClock(T0)
    protected open fun scripts(): ScriptRunner = GraalScriptRunner()
    protected val engine by lazy { MissionEngine(store, clock, scripts(), zone = ZoneOffset.UTC) }

    protected fun step(oid: String, type: String, extra: String = ""): String =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    protected fun conn(from: String, to: String) = """{"from_step_id":"$from","to_step_id":"$to"}"""

    protected fun spec(oid: String, steps: List<String>, conns: List<String>, extra: String = ""): JsonElement =
        Json.parseToJsonElement(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0"${if (extra.isEmpty()) "" else ",$extra"},""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
        )

    protected fun linear(oid: String, middle: String, extra: String = ""): JsonElement =
        spec(oid, listOf(step("s", "START"), middle, step("e", "END")), listOf(conn("s", "g"), conn("g", "e")), extra)

    /** Create + run to quiet at the current clock. */
    protected fun start(spec: JsonElement): String {
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        return id
    }

    protected fun advance(seconds: Long) { clock.advance(seconds * 1000) }
    protected fun pump() = engine.pumpUntilQuiet()

    protected fun row(id: String, oid: String): StepRow? = store.transaction { steps(id) }.firstOrNull { it.stepOid == oid }
    protected fun state(id: String, oid: String): String? = row(id, oid)?.state
    protected fun status(id: String): String = engine.instance(id)!!.status
    protected fun engineState(id: String): JsonObject = engine.instance(id)!!.engineState

    /** (state, error) of every trace row of [oid], in order. */
    protected fun traceOf(id: String, oid: String): List<Pair<String, String?>> =
        store.transaction { trace(id) }.sortedBy { it.orderIndex }.filter { it.stepOid == oid }.map { it.state to it.error }

    /** Merge [props] into the root property store (the reference's `db.update(...propertyStore...)`). */
    protected fun setProps(id: String, vararg props: Pair<String, String>) {
        store.transaction {
            val r = instance(id)!!
            updateInstance(r.copy(propertyStore = JsonObject(r.propertyStore + props.map { it.first to JsonPrimitive(it.second) })))
        }
    }

    protected fun setStatus(id: String, status: String) {
        store.transaction { updateInstance(instance(id)!!.copy(status = status)) }
    }
}
