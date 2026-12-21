package com.trajectorypro.solo

import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.HistoryQuery
import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.ResourceVerbResult
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.WhereItem
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.run.ControlVerb
import com.trajectorypro.solo.run.RegistryVerb
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.StartResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.JsonObject

/**
 * An in-memory [RunGateway] for UI tests (shared by every screen test). Tests set the state the screens read and
 * the outcomes the writes return, then check the recorded calls. Nothing here changes state on its own: a test that
 * wants a submit to move the run on sets the new state and calls [emitChange].
 */
class FakeRunGateway : RunGateway {
    // ── state the reads return ──
    val changesFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val changes = changesFlow
    @Volatile override var scriptsUnavailable: String? = null

    @Volatile var liveRuns: List<LiveRun> = emptyList()
    /** By instance id; an instance not set here answers its [liveRuns] entry's active steps. */
    val activeSteps = ConcurrentHashMap<String, List<ActiveStep>>()
    /** By `(instanceId, stepRowId)`. */
    val stepViews = ConcurrentHashMap<Pair<String, String>, StepView>()
    /** By `(instanceId, stepRowId)`. */
    val whereYouAre = ConcurrentHashMap<Pair<String, String>, List<WhereItem>>()
    val specs = ConcurrentHashMap<String, JsonObject>()
    /** By instance id; an instance not set here answers its [liveRuns] entry's status. */
    val statuses = ConcurrentHashMap<String, String>()
    @Volatile var history: List<HistorySummary> = emptyList()
    val historyRecords = ConcurrentHashMap<String, HistoryRecord>()
    @Volatile var registry: EnvResourceRegistry = EnvResourceRegistry()

    // ── outcomes the writes return ──
    /** Queued outcomes for [submit], [back], [stopFromStep], [control] and [forceComplete], in call order; empty = [defaultOutcome]. */
    val outcomes = ConcurrentLinkedQueue<SubmitOutcome>()
    @Volatile var defaultOutcome: SubmitOutcome = SubmitOutcome.Accepted
    /** Thrown by [whereYouAre] alone when set ("Where you are" unavailable while the step still shows). */
    @Volatile var whereFailure: Exception? = null
    /** Thrown by every read and write when set (a load failure). */
    @Volatile var failure: Exception? = null
    /**
     * One write failing on its own while every read keeps working: the next call of the write named by the key
     * (`"submit"`, `"back"`, `"stopFromStep"`, `"control"`, `"forceComplete"`) throws the exception, once.
     */
    val failNextWrite = ConcurrentHashMap<String, Exception>()
    /**
     * Runs inside [submit], [back], [stopFromStep] and [forceComplete] after the call is recorded and before its
     * outcome returns, with the recorded call ([Submit], the back [StepView], [StopFromStep], [ForceComplete]): a
     * test changes the state here to stand for what the engine did in the same write.
     */
    @Volatile var onWrite: ((Any) -> Unit)? = null
    /** [submit], [back], [stopFromStep] and [forceComplete] suspend this long first (an answer in flight). */
    @Volatile var writeDelayMs: Long = 0
    /** How many [stepView] reads ran. */
    val stepViewReads = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var startResult: (JsonObject, Map<String, String>) -> StartResult = { _, _ -> StartResult("instance-${starts.size}", "RW-${starts.size}") }
    @Volatile var registryOutcome: (RegistryVerb) -> Result<ResourceVerbResult> = { Result.success(ResourceVerbResult("done", emptyList())) }
    /** Thrown by the next [registryVerb] alone (after it is recorded), once: a verb whose write itself fails. */
    @Volatile var failNextRegistryVerb: Exception? = null

    // ── recorded calls ──
    data class Submit(val step: StepView, val action: UserAction)
    data class StopFromStep(val step: StepView, val reason: String?)
    data class Control(val instanceId: String, val verb: ControlVerb, val reason: String?)
    data class ForceComplete(val instanceId: String, val stepRowId: String, val reason: String?)
    data class Start(val spec: JsonObject, val params: Map<String, String>)

    val submits = CopyOnWriteArrayList<Submit>()
    val backs = CopyOnWriteArrayList<StepView>()
    val stopsFromStep = CopyOnWriteArrayList<StopFromStep>()
    val controls = CopyOnWriteArrayList<Control>()
    val forceCompletes = CopyOnWriteArrayList<ForceComplete>()
    val starts = CopyOnWriteArrayList<Start>()
    val registryVerbs = CopyOnWriteArrayList<RegistryVerb>()
    val historyQueries = CopyOnWriteArrayList<HistoryQuery>()

    fun emitChange() { changesFlow.tryEmit(Unit) }

    private fun check() { failure?.let { throw it } }
    private fun nextOutcome(): SubmitOutcome = outcomes.poll() ?: defaultOutcome
    private fun failWrite(name: String) { failNextWrite.remove(name)?.let { throw it } }
    private suspend fun written(call: Any): SubmitOutcome {
        if (writeDelayMs > 0) kotlinx.coroutines.delay(writeDelayMs)
        onWrite?.invoke(call); return nextOutcome()
    }

    override suspend fun liveRuns(): List<LiveRun> { check(); return liveRuns }
    val resourceWaits = ConcurrentHashMap<String, List<String>>()
    val diagrams = ConcurrentHashMap<Pair<String, String?>, com.trajectorypro.solo.engine.core.WorkflowDiagram>()
    override suspend fun diagram(instanceId: String, stepRowId: String?) = run { check(); diagrams[instanceId to stepRowId] }
    override suspend fun resourceWaits(instanceId: String): List<String> { check(); return resourceWaits[instanceId].orEmpty() }
    override suspend fun activeSteps(instanceId: String): List<ActiveStep> {
        check(); return activeSteps[instanceId] ?: liveRuns.firstOrNull { it.instanceId == instanceId }?.activeSteps.orEmpty()
    }
    override suspend fun stepView(instanceId: String, stepRowId: String): StepView? {
        check(); stepViewReads.incrementAndGet(); return stepViews[instanceId to stepRowId]
    }
    override suspend fun whereYouAre(instanceId: String, stepRowId: String): List<WhereItem> {
        check(); whereFailure?.let { throw it }; return whereYouAre[instanceId to stepRowId].orEmpty()
    }
    override suspend fun instanceSpec(instanceId: String): JsonObject? { check(); return specs[instanceId] }
    override suspend fun instanceStatus(instanceId: String): String? {
        check(); return statuses[instanceId] ?: liveRuns.firstOrNull { it.instanceId == instanceId }?.status
    }

    override suspend fun start(spec: JsonObject, params: Map<String, String>): StartResult {
        check(); val r = startResult(spec, params); starts += Start(spec, params); return r
    }

    override suspend fun submit(step: StepView, action: UserAction): SubmitOutcome {
        check(); failWrite("submit"); val c = Submit(step, action); submits += c; return written(c)
    }
    override suspend fun back(step: StepView): SubmitOutcome { check(); failWrite("back"); backs += step; return written(step) }
    override suspend fun stopFromStep(step: StepView, reason: String?): SubmitOutcome {
        check(); failWrite("stopFromStep"); val c = StopFromStep(step, reason); stopsFromStep += c; return written(c)
    }
    override suspend fun control(instanceId: String, verb: ControlVerb, reason: String?): SubmitOutcome {
        check(); failWrite("control"); controls += Control(instanceId, verb, reason); return nextOutcome()
    }
    override suspend fun forceComplete(instanceId: String, stepRowId: String, reason: String?): SubmitOutcome {
        check(); failWrite("forceComplete"); val c = ForceComplete(instanceId, stepRowId, reason); forceCompletes += c; return written(c)
    }

    override suspend fun history(query: HistoryQuery): List<HistorySummary> {
        check(); historyQueries += query
        val states = query.finalStates
        val oids = query.masterOids
        return history.filter { (states == null || it.finalState in states) && (oids == null || it.masterOid in oids) }.take(query.limit)
    }
    override suspend fun historyRecord(id: String): HistoryRecord? { check(); return historyRecords[id] }
    override suspend fun historyOfInstance(instanceId: String): HistorySummary? { check(); return history.firstOrNull { it.instanceId == instanceId } }

    /** Each [deleteHistory] call's ids; the ids leave [history] and a change is emitted, as the engine does. */
    val deletedHistory = CopyOnWriteArrayList<List<String>>()
    /** When set, [deleteHistory] waits for it (a write queued behind a busy engine). */
    @Volatile var deleteGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    override suspend fun deleteHistory(historyIds: Collection<String>): Int {
        check(); failWrite("deleteHistory")
        deleteGate?.await()
        deletedHistory += historyIds.toList()
        val before = history.size
        history = history.filter { it.id !in historyIds }
        emitChange()
        return before - history.size
    }

    override suspend fun registry(): EnvResourceRegistry { check(); return registry }
    @Volatile var runResources: List<com.trajectorypro.solo.engine.core.RunResources> = emptyList()
    override suspend fun runResources() = runResources
    override suspend fun registryVerb(verb: RegistryVerb): Result<ResourceVerbResult> {
        check(); registryVerbs += verb
        failNextRegistryVerb?.let { failNextRegistryVerb = null; throw it }
        return registryOutcome(verb)
    }
}
