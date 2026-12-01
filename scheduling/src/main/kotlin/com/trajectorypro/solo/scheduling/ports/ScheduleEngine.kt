// The scheduler's ports to the rest of Solo. `:scheduling` main never depends on `:engine` or
// `:library`: the app adapts MissionEngine to [ScheduleEngine] and the library to [ScheduleCatalog]
// (the JVM tests use EngineAdapter / FakeCatalog).

package com.trajectorypro.solo.scheduling.ports

import com.trajectorypro.solo.scheduling.definition.DefinitionProblem
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject

/** A run the scheduler created: the engine's instance id and its `RW-n` label. */
data class CreatedRun(val instanceId: String, val runtimeLabel: String)

interface ScheduleEngine {
    /**
     * Create and queue a run of [spec] with `triggeredBy = "schedule"`, linked to the schedule item run
     * [itemRunId] and labelled [scheduleLabel] (`RS-12 / occurrence 7`, S9). Joins the caller's
     * transaction on the device (S4); it only inserts.
     */
    fun createRun(spec: JsonObject, params: Map<String, String>, itemRunId: String, scheduleLabel: String): CreatedRun

    /** How [instanceId] ended; null while it runs or when it is unknown. */
    fun ending(instanceId: String): ScheduleRunEnding?

    /** True while the engine still has [instanceId]'s row. */
    fun exists(instanceId: String): Boolean
}

/** `:scheduling`'s own copy of the engine's `RunEnding` (no `:engine` dependency in main); the app adapter maps one to the other. */
data class ScheduleRunEnding(
    val finalState: String,
    val startingParams: Map<String, String>,
    val outputs: Map<String, String>,
    val finishedAt: Long,
    val runtimeLabel: String,
    /** When the run started (its history row's `startedAt`); null if it never did. */
    val startedAt: Long?,
)

/** One stored library version of a workflow, as the scheduler sees it. */
data class CatalogWorkflow(
    val libraryMasterId: Long,
    val oid: String,
    val name: String,
    val version: String,
    val state: String,
    val spec: JsonObject,
    /** ACTION PROXY / Action-Property bindings: refused at Enable with `WORKFLOW_NEEDS_V2` (S1). */
    val needsV2: Boolean,
    val startingParams: List<CatalogParam>,
    /** Output parameter ids. */
    val outputs: List<String>,
)

/** A starting parameter: [default] is a literal, or a property key when [isProperty]. */
data class CatalogParam(val id: String, val default: String, val isProperty: Boolean)

interface ScheduleCatalog {
    /** Every stored version of the lineage [oid]. */
    fun versions(oid: String): List<CatalogWorkflow>

    /** The editor's picker: one representative per lineage (S1 order). */
    fun options(): List<CatalogWorkflow>
}

fun interface ScheduleClock { fun nowMs(): Long }

/** The phone's current zone (S2): `ZoneId.systemDefault()` at each call on the device. */
fun interface ZoneProvider { fun zone(): ZoneId }

/** Who did something (S3): the Settings signer name (`You` when blank), or the scheduler itself. */
sealed interface ScheduleActor {
    data class User(val name: String) : ScheduleActor
    data object System : ScheduleActor
}

/** A refused schedule operation: the reference's `DaoError` code and message, with the definition [problems] when there are any. */
class ScheduleError(val code: String, message: String, val problems: List<DefinitionProblem> = emptyList()) : RuntimeException(message)
