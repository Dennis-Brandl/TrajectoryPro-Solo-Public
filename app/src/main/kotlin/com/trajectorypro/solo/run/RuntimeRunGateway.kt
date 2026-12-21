package com.trajectorypro.solo.run

import com.trajectorypro.solo.engine.core.WorkflowDiagram
import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.HistoryQuery
import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.engine.core.ResourceVerbResult
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.WhereItem
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.runtime.EngineRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * [RunGateway] over the app's [EngineRuntime]: writes go through [EngineRuntime.write] (the engine thread), reads
 * through [EngineRuntime.read] (IO). The actor of every call is [ACTOR].
 *
 * Activation token (P4): [submit] passes the view's `(stepRowId, startedAt)` to the engine. The engine's `back` and
 * `stopFromStep` take only the row id, so the gateway compares the row's current `startedAt` first, in the same
 * engine-thread write as the call (no other write can run in between), and answers `STEP_NOT_WAITING` on a mismatch.
 *
 * Busy (P3): [submit], [back], [stopFromStep] and [forceComplete] retry `INSTANCE_BUSY` up to [BUSY_ATTEMPTS] times,
 * [BUSY_DELAY_MS] apart, each attempt its own write (the engine thread is free in between), and return the last outcome.
 */
class RuntimeRunGateway(private val runtime: EngineRuntime) : RunGateway {
    override val changes: Flow<Unit> get() = runtime.changes
    override val scriptsUnavailable: String? get() = runtime.scriptsUnavailable

    override suspend fun liveRuns(): List<LiveRun> = runtime.read { liveRuns() }
    override suspend fun activeSteps(instanceId: String): List<ActiveStep> = runtime.read { activeSteps(instanceId) }
    override suspend fun resourceWaits(instanceId: String): List<String> = runtime.read { resourceWaits(instanceId) }
    override suspend fun stepView(instanceId: String, stepRowId: String): StepView? = runtime.read { stepView(instanceId, stepRowId) }
    override suspend fun whereYouAre(instanceId: String, stepRowId: String): List<WhereItem> =
        runtime.read { whereYouAre(instanceId, stepRowId) }
    override suspend fun diagram(instanceId: String, stepRowId: String?): WorkflowDiagram? = runtime.read { diagram(instanceId, stepRowId) }
    override suspend fun instanceSpec(instanceId: String): JsonObject? = runtime.read { instance(instanceId)?.specJson }
    override suspend fun instanceStatus(instanceId: String): String? = runtime.read { instance(instanceId)?.status }

    override suspend fun start(spec: JsonObject, params: Map<String, String>): StartResult = runtime.write {
        val id = createInstance(spec, params)
        StartResult(id, instance(id)?.runtimeLabel.orEmpty())
    }

    override suspend fun submit(step: StepView, action: UserAction): SubmitOutcome = retryBusy {
        submit(
            step.instanceId, step.stepOid, action, actor = ACTOR,
            expectedStepRowId = step.stepRowId, expectedStartedAt = step.startedAt,
        )
    }

    override suspend fun back(step: StepView): SubmitOutcome = retryBusy {
        staleToken(step) ?: back(step.instanceId, step.stepRowId, actor = ACTOR)
    }

    override suspend fun stopFromStep(step: StepView, reason: String?): SubmitOutcome = retryBusy {
        staleToken(step) ?: stopFromStep(step.instanceId, step.stepRowId, reason, actor = ACTOR)
    }

    override suspend fun control(instanceId: String, verb: ControlVerb, reason: String?): SubmitOutcome = runtime.write {
        when (verb) {
            ControlVerb.PAUSE -> pause(instanceId)
            ControlVerb.RESUME -> resume(instanceId)
            ControlVerb.STOP -> stop(instanceId, reason, actor = ACTOR)
            ControlVerb.ABORT -> abort(instanceId, reason, actor = ACTOR)
            ControlVerb.STOP_NOW -> skipCleanup(instanceId, "stop", actor = ACTOR)
            ControlVerb.ABORT_NOW -> skipCleanup(instanceId, "abort", actor = ACTOR)
        }
    }

    override suspend fun forceComplete(instanceId: String, stepRowId: String, reason: String?): SubmitOutcome = retryBusy {
        forceComplete(instanceId, stepRowId, reason, actor = ACTOR)
    }

    override suspend fun history(query: HistoryQuery): List<HistorySummary> = runtime.read { history(query) }
    override suspend fun historyRecord(id: String): HistoryRecord? = runtime.read { historyRecord(id) }
    override suspend fun historyOfInstance(instanceId: String): HistorySummary? = runtime.read { historyOfInstance(instanceId) }

    override suspend fun deleteHistory(historyIds: Collection<String>): Int = runtime.write { deleteHistory(historyIds) }

    override suspend fun registry(): EnvResourceRegistry = runtime.read { resourceRegistry() }

    override suspend fun runResources() = runtime.read { runResources() }

    override suspend fun registryVerb(verb: RegistryVerb): Result<ResourceVerbResult> = runtime.write {
        try {
            Result.success(
                when (verb) {
                    is RegistryVerb.ReleaseHolder -> releaseHolder(verb.key, verb.holder, actor = ACTOR)
                    is RegistryVerb.Reset -> resetResource(verb.key, actor = ACTOR)
                    is RegistryVerb.CancelWaiter -> cancelWaiter(verb.key, verb.waiter, actor = ACTOR)
                    is RegistryVerb.ClearSync -> clearSync(verb.key, actor = ACTOR)
                    is RegistryVerb.ReleaseUntracked -> releaseUntracked(verb.key, verb.amount, verb.poolName, actor = ACTOR)
                    is RegistryVerb.SetCapacity -> setResourceCapacity(verb.key, verb.useLimit, verb.names, actor = ACTOR)
                    is RegistryVerb.SetValue -> setEnvironmentValue(verb.envOid, verb.property, verb.entry, verb.value, actor = ACTOR)
                    is RegistryVerb.OfRun ->
                        runResourceVerb(verb.instanceId, verb.key, verb.verb, verb.amount, verb.poolName, verb.waiterStepOid, actor = ACTOR)
                },
            )
        } catch (e: ResourceVerbException) {
            Result.failure(e)
        }
    }

    private suspend fun retryBusy(block: MissionEngine.() -> SubmitOutcome): SubmitOutcome {
        var attempt = 1
        while (true) {
            val out = runtime.write(block)
            if (out !is SubmitOutcome.Rejected || out.code != INSTANCE_BUSY || attempt >= BUSY_ATTEMPTS) return out
            attempt++
            delay(BUSY_DELAY_MS)
        }
    }

    /** `STEP_NOT_WAITING` when [step]'s row is active under a different activation (a loop re-entry), else null. */
    private fun MissionEngine.staleToken(step: StepView): SubmitOutcome? {
        val current = activeSteps(step.instanceId).firstOrNull { it.stepRowId == step.stepRowId } ?: return null
        return if (current.startedAt == step.startedAt) null
        else SubmitOutcome.Rejected(STEP_NOT_WAITING, "Step ${step.stepOid} was re-activated since it was shown")
    }

    companion object {
        const val ACTOR = "user"
        const val BUSY_ATTEMPTS = 10
        const val BUSY_DELAY_MS = 100L
        private const val STEP_NOT_WAITING = "STEP_NOT_WAITING"
    }
}
