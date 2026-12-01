package com.trajectorypro.solo.scheduling

import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.RunEnding
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.CreatedRun
import com.trajectorypro.solo.scheduling.ports.ScheduleCatalog
import com.trajectorypro.solo.scheduling.ports.ScheduleClock
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** A [ScriptRunner] that has no JavaScript: every SCRIPT / GATE fails, so a script step errors its run. */
object NoScriptRunner : ScriptRunner {
    const val MESSAGE = "No script runner in the scheduling tests"
    override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?) =
        ScriptResult.Failed(MESSAGE)
    override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> =
        ScriptResult.Failed(MESSAGE)
    override fun runGate(source: String, inputs: LinkedHashMap<String, String>) = ScriptResult.Failed(MESSAGE)
}

/**
 * The test-side [ScheduleEngine] (what the app's adapter does on the device): a real [MissionEngine]
 * on an [InMemoryEngineStore] and a [FakeClock]. Runs are created with `triggeredBy = "schedule"`
 * (S9); [pump] drives them; [submitWaiting] answers a parked USER_INTERACTION step.
 */
class EngineAdapter(
    val store: EngineStore = InMemoryEngineStore(),
    val clock: FakeClock = FakeClock(T0),
    scripts: ScriptRunner = NoScriptRunner,
    zone: ZoneId = ZoneOffset.UTC,
) : ScheduleEngine {
    val engine = MissionEngine(store, clock, scripts, zone = zone)

    /** The same instant as [clock], for the scheduler. */
    val scheduleClock = ScheduleClock { clock.nowMs }

    override fun createRun(spec: JsonObject, params: Map<String, String>, itemRunId: String, scheduleLabel: String): CreatedRun {
        val id = engine.createInstance(spec, params, triggeredBy = "schedule", scheduleItemRunId = itemRunId, scheduleLabel = scheduleLabel)
        return CreatedRun(id, store.transaction { instance(id)!!.runtimeLabel })
    }

    override fun ending(instanceId: String): ScheduleRunEnding? = engine.runEnding(instanceId)?.toPort()

    override fun exists(instanceId: String): Boolean = engine.instanceExists(instanceId)

    fun pump() = engine.pumpUntilQuiet()

    /** Submit every waiting step of [instanceId] once, then [pump]. */
    fun submitWaiting(instanceId: String) {
        for (w in engine.waitingSteps(instanceId)) {
            val r = engine.submit(instanceId, w.stepOid, UserAction("submit"), 0)
            check(r == SubmitOutcome.Accepted) { "submit ${w.stepOid} of $instanceId: $r" }
        }
        pump()
    }

    companion object {
        /** 2026-11-10T00:00:00Z. */
        const val T0 = 1_794_268_800_000L

        private fun step(oid: String, type: String, extra: String = "") =
            """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

        private fun conn(from: String, to: String) = """{"from_step_id":"$from","to_step_id":"$to"}"""

        private fun spec(oid: String, steps: List<String>, extra: String = ""): JsonObject {
            val oids = steps.map { (Json.parseToJsonElement(it) as JsonObject)["oid"].toString().trim('"') }
            val conns = oids.zipWithNext { a, b -> conn(a, b) }
            return Json.parseToJsonElement(
                """{"local_id":"$oid","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"},""" +
                    """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
            ) as JsonObject
        }

        /**
         * START -> END. Each of [params] is a literal starting parameter (default ""); each [outputs]
         * entry is an output id and the property key it reads (a starting parameter's id reads its value).
         */
        fun passThroughSpec(oid: String, params: List<String> = emptyList(), outputs: Map<String, String> = emptyMap()): JsonObject {
            val p = params.joinToString(",") { """{"id":"$it","default_value":"","value_type":"literal"}""" }
            val o = outputs.entries.joinToString(",") { """{"id":"${it.key}","target":"${it.value}"}""" }
            return spec(oid, listOf(step("start", "START"), step("end", "END")),
                """"starting_parameter_specifications":[$p],"output_parameter_specifications":[$o]""")
        }

        /** START -> USER_INTERACTION `ask` -> END: stays live until [submitWaiting]. */
        fun waitSpec(oid: String): JsonObject =
            spec(oid, listOf(step("start", "START"), step("ask", "USER_INTERACTION"), step("end", "END")))

        /** START -> SCRIPT [source] -> END: errors under [NoScriptRunner], or under any runner when [source] throws. */
        fun scriptSpec(oid: String, source: String = "output.X = 1;"): JsonObject =
            spec(oid, listOf(step("start", "START"), step("calc", "SCRIPT", """"script_config":{"source":"$source"}"""), step("end", "END")))
    }
}

/** The engine's [RunEnding] as the scheduler's port type (what the app adapter does). */
fun RunEnding.toPort() = ScheduleRunEnding(finalState, startingParams, outputs, finishedAt, runtimeLabel, startedAt)

/**
 * An in-memory [ScheduleCatalog] a test fills with [CatalogWorkflow]s. [options] picks one version
 * per lineage in S1 order: the newest `Effective`, else the newest of `Approved`, `InReview`, `InTest`,
 * `Draft` in that state order ("newest" = added last); a lineage with only `Superseded` / `Obsolete` is left out.
 */
class FakeCatalog : ScheduleCatalog {
    private val all = ArrayList<CatalogWorkflow>()

    fun add(w: CatalogWorkflow) { all += w }

    /** Replace the stored version with [w]'s `libraryMasterId` (a re-import of the same version). */
    fun replace(w: CatalogWorkflow) {
        val i = all.indexOfFirst { it.libraryMasterId == w.libraryMasterId }
        check(i >= 0) { "no catalog workflow ${w.libraryMasterId}" }
        all[i] = w
    }

    fun remove(libraryMasterId: Long) { all.removeIf { it.libraryMasterId == libraryMasterId } }

    override fun versions(oid: String): List<CatalogWorkflow> = all.filter { it.oid == oid }

    override fun options(): List<CatalogWorkflow> =
        all.map { it.oid }.distinct().mapNotNull { oid ->
            val versions = versions(oid)
            STATE_ORDER.firstNotNullOfOrNull { state -> versions.lastOrNull { it.state == state } }
        }

    companion object {
        val STATE_ORDER = listOf("Effective", "Approved", "InReview", "InTest", "Draft")
    }
}
