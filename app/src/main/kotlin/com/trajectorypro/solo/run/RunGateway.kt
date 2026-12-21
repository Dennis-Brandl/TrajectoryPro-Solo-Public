package com.trajectorypro.solo.run

import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.HistoryQuery
import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.ResourceVerbResult
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.WhereItem
import com.trajectorypro.solo.engine.core.WorkflowDiagram
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.HistorySummary
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * The one way the app talks to the engine (design call P2; it mirrors `LibraryGateway`). The real implementation is
 * [RuntimeRunGateway]; UI tests use a fake. Every method suspends and does its work off the main thread.
 *
 * Writes that answer a step ([submit], [back], [stopFromStep], [forceComplete]) retry `INSTANCE_BUSY` (design call
 * P3) and return the last outcome; [submit], [back] and [stopFromStep] carry the step's activation token (P4), so a
 * stale or doubled answer comes back `STEP_NOT_WAITING`. The actor of every call is `"user"`.
 */
interface RunGateway {
    /** Emits after every engine write and wake (screens re-read on it). */
    val changes: Flow<Unit>

    /** Why scripts cannot run on this device, else null (the banner, design call P11). */
    val scriptsUnavailable: String?

    suspend fun liveRuns(): List<LiveRun>
    suspend fun activeSteps(instanceId: String): List<ActiveStep>
    /** The resource names [instanceId]'s steps are queued for (shown instead of `Working…`). */
    suspend fun resourceWaits(instanceId: String): List<String> = emptyList()
    suspend fun stepView(instanceId: String, stepRowId: String): StepView?
    suspend fun whereYouAre(instanceId: String, stepRowId: String): List<WhereItem>
    /** The diagram of the (sub-)workflow holding [stepRowId], or the top-level one with none; null when it cannot be read. */
    suspend fun diagram(instanceId: String, stepRowId: String?): WorkflowDiagram? = null
    suspend fun instanceSpec(instanceId: String): JsonObject?
    suspend fun instanceStatus(instanceId: String): String?

    /** Create and queue a run of [spec]; the engine starts it in the same write. */
    suspend fun start(spec: JsonObject, params: Map<String, String>): StartResult

    suspend fun submit(step: StepView, action: UserAction): SubmitOutcome
    suspend fun back(step: StepView): SubmitOutcome
    suspend fun stopFromStep(step: StepView, reason: String?): SubmitOutcome
    suspend fun control(instanceId: String, verb: ControlVerb, reason: String?): SubmitOutcome
    suspend fun forceComplete(instanceId: String, stepRowId: String, reason: String?): SubmitOutcome

    suspend fun history(query: HistoryQuery): List<HistorySummary>
    suspend fun historyRecord(id: String): HistoryRecord?
    suspend fun historyOfInstance(instanceId: String): HistorySummary?

    /** Delete the history records with these history ids (and what they recorded); unknown ids are ignored. Returns how many were deleted. */
    suspend fun deleteHistory(historyIds: Collection<String>): Int

    suspend fun registry(): EnvResourceRegistry

    /** Every unfinished run's workflow-level resources (the Environments screen's Running workflows group). */
    suspend fun runResources(): List<com.trajectorypro.solo.engine.core.RunResources> = emptyList()

    /** One Resources verb; the engine's `ResourceVerbException` comes back as [Result.failure]. */
    suspend fun registryVerb(verb: RegistryVerb): Result<ResourceVerbResult>
}

/** [RunGateway.start]'s result. */
data class StartResult(val instanceId: String, val runtimeLabel: String)

/** The run-level controls. [STOP_NOW] / [ABORT_NOW] skip the cleanup ("Stop now" / "Abort now"). Only Stop and Abort take a reason. */
enum class ControlVerb { PAUSE, RESUME, STOP, ABORT, STOP_NOW, ABORT_NOW }

/** The Environments screen's verbs (D.4.5, and the value change). */
sealed class RegistryVerb {
    abstract val key: String

    data class ReleaseHolder(override val key: String, val holder: Long) : RegistryVerb()
    data class Reset(override val key: String) : RegistryVerb()
    data class CancelWaiter(override val key: String, val waiter: Long) : RegistryVerb()
    data class ClearSync(override val key: String) : RegistryVerb()
    /** Commander's untracked release: [amount] units of a counted resource, or the untracked held [poolName] of a named pool. */
    data class ReleaseUntracked(override val key: String, val amount: Int?, val poolName: String?) : RegistryVerb()
    /** Reference `set-capacity`: new shares or count ([useLimit]) or names ([names]); the new room goes to waiting runs. */
    data class SetCapacity(override val key: String, val useLimit: Int?, val names: List<String>?) : RegistryVerb()
    /** Change one live value of an environment value property ([property].[entry] of environment [envOid]). */
    data class SetValue(val envOid: String, val property: String, val entry: String, val value: String) : RegistryVerb() {
        override val key: String get() = "$envOid:$property.$entry"
    }
    /**
     * A workflow-level resource [key] of the ONE run [instanceId]. [verb]: `release` (one unit, [amount] units of a
     * countable resource, or the held [poolName] of a named pool), `reset`, `clear-sync`, or `cancel-waiter` for the
     * queued step [waiterStepOid] (shown as [stepName]).
     */
    data class OfRun(
        val instanceId: String, override val key: String, val verb: String,
        val amount: Int? = null, val poolName: String? = null, val waiterStepOid: String? = null, val stepName: String? = null,
    ) : RegistryVerb()
}
