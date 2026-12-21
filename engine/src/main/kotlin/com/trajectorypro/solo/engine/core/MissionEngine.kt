package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.spec.EnvironmentSpecification
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.canonicalStepType
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** A step awaiting an operator (row state `WAITING_USER`). */
data class WaitingStep(
    val stepRowId: String,
    val stepOid: String,
    val stepType: StepType,
    val contextPath: String,
    /** This activation's `started_at`; with [stepRowId] it is the activation token [MissionEngine.submit] can check. */
    val startedAt: Long? = null,
)

/**
 * The engine (standalone mode, E.8.1). Port of loop.ts's unit-of-work dispatcher plus the public
 * entry points (create, submit, read).
 *
 * Concurrency (C.11.1, design §5.1): a per-instance [ReentrantLock] replaces `FOR UPDATE SKIP
 * LOCKED` on the instance row. Every unit of work takes the instance lock with `tryLock` (a busy
 * instance is skipped, never waited on — a busy submit is rejected `INSTANCE_BUSY`) and runs as ONE [EngineStore.transaction] (all-or-nothing, E.8.3). Locks are
 * always taken BEFORE a store transaction opens, never inside one.
 *
 * Runtime IDs (E.5): standalone has no work center; runtime_number and `{SEQ}` come from one
 * device-wide counter set in the store ([RuntimeIds]); labels render in [zone].
 */
class MissionEngine(
    private val store: EngineStore,
    private val clock: EngineClock,
    private val scripts: ScriptRunner,
    private val actions: ActionGateway = UnsupportedActionGateway,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** E-signature re-authentication (design §7.6); the default refuses every signature step. */
    private val signatures: SignatureVerifier = NoSignatureVerifier,
) {
    /** Conformance harness only (reference `deps.harnessInitialProperties`). */
    internal var harnessInitialProperties: Map<String, String>? = null

    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val log = Logger.getLogger(MissionEngine::class.java.name)

    /**
     * Called (outside any transaction) after a unit of work stored a new `wake_at` (a parked
     * gate / repeating script, a re-armed cycle). Plan 7 re-reads [nextWakeAt] and re-arms its alarm.
     */
    @Volatile var onWake: (() -> Unit)? = null

    private fun fireWake(deps: EngineDeps) {
        if (!deps.wakeStored.getAndSet(false)) return
        try { onWake?.invoke() } catch (e: Exception) { log.log(Level.WARNING, "onWake hook failed", e) }
    }

    /** A fresh [EngineDeps] per unit of work, so its wake flag is that unit's own (never another thread's). */
    private fun deps() = EngineDeps(clock, scripts, actions, zone, harnessInitialProperties)

    /**
     * Run [block] holding [instanceId]'s lock; null when another unit holds it (SKIP LOCKED).
     * When the instance is terminal afterwards its map entry is pruned (while still held, so a
     * racer either fails `tryLock` on the old lock or creates a fresh one for a finished instance).
     */
    private fun <T> withInstanceLock(instanceId: String, block: () -> T): T? {
        val lock = locks.computeIfAbsent(instanceId) { ReentrantLock() }
        if (!lock.tryLock()) return null
        return runLocked(instanceId, lock, block)
    }

    /**
     * Run [block] holding [instanceId]'s lock, WAITING for a busy unit to finish (E.8.5 item 3:
     * control requests apply against the status the in-flight unit committed). A lock pruned while
     * this caller waited on it is discarded and a fresh one taken.
     */
    private fun <T> withInstanceLockBlocking(instanceId: String, block: () -> T): T {
        while (true) {
            val lock = locks.computeIfAbsent(instanceId) { ReentrantLock() }
            lock.lock()
            if (locks[instanceId] !== lock) { lock.unlock(); continue }
            return runLocked(instanceId, lock, block)
        }
    }

    private fun <T> runLocked(instanceId: String, lock: ReentrantLock, block: () -> T): T {
        try {
            return block()
        } finally {
            try {
                val status = store.transaction { instance(instanceId) }?.status
                if (status == null || status in InstanceStatus.TERMINAL) locks.remove(instanceId, lock)
            } finally {
                lock.unlock()
            }
        }
    }

    /** Number of per-instance lock entries currently held in the map (tests). */
    internal fun lockEntryCount(): Int = locks.size

    // ── public API ──

    /**
     * Create a run: `queued` when [start], else `pending`. Returns the instance id. A scheduled run
     * (Plan 6, S9) passes `triggeredBy = "schedule"`, its schedule item run's id as [scheduleItemRunId]
     * (a soft link, no FK) and [scheduleLabel] (`RS-12 / occurrence 7`), which settle copies into history.
     */
    fun createInstance(
        spec: JsonElement,
        startingParams: Map<String, String>,
        start: Boolean = true,
        triggeredBy: String = "manual",
        scheduleItemRunId: String? = null,
        scheduleLabel: String? = null,
    ): String {
        val obj = spec as? JsonObject ?: throw IllegalArgumentException("workflow spec must be a JSON object")
        val deps = deps()
        return store.transaction {
            insertNewInstance(this, deps, obj, startingParams, start, triggeredBy, scheduleItemRunId, scheduleLabel)
        }
    }

    /** Run units of work until one cycle does none (or [max] cycles). Test/foreground helper. */
    fun pumpUntilQuiet(max: Int = 10_000) {
        var cycles = 0
        while (cycles < max) {
            if (!runOnce()) return
            cycles++
        }
    }

    /**
     * submit.ts `submitUserAction`: apply [action] to the parked step [stepOid] and drive the
     * instance forward in one transaction. [actionIndex] null draws from
     * `engine_state.userActionCounter` (the reference's `'auto'`). [actor] is the operator's name
     * when the caller knows it: credited on the step run and stored as a signature row's
     * `operatorLoginName`. A null actor credits no one on the step run and stores
     * `operatorLoginName` = the signer's name on a `signed` row and `""` on a `failed` row. Any
     * other [Exception] thrown on the way (a store failure, an engine bug) is returned as
     * [ENGINE_ERROR] with the transaction rolled back (Solo addition; the reference propagates it).
     * An [Error] propagates.
     *
     * E-signature (C.4.11 / D.6, design §7.6): when the step's form_document holds an esignature
     * block, every action except `pause`, `resume`, `fail` and a YES_NO `no` (button output) needs a
     * signature: the [SignatureVerifier] is asked first, outside any transaction and lock. A refusal
     * rejects with its code (and, unless it is [SIGNATURE_REQUIRED], writes a `failed` audit row on
     * its own); a verification is bound to the step's current activation and recorded atomically
     * with the completion. submitCore re-checks the requirement under the lock, so a step that
     * re-parked in between, or a signature for an earlier activation, is rejected [SIGNATURE_REQUIRED].
     *
     * Activation guard (Solo addition): a screen the operator answered may have been re-activated
     * since it was shown (a cycle re-entry reuses the row id with a new `started_at`). When
     * [expectedStepRowId] / [expectedStartedAt] are given (from the [WaitingStep] the UI rendered)
     * and the step's current row differs in either, the submit is rejected `STEP_NOT_WAITING` and
     * nothing is written, so a stale or double submit never completes the next iteration. Null (the
     * default) skips the check.
     */
    fun submit(
        instanceId: String, stepOid: String, action: UserAction, actionIndex: Int? = null, actor: String? = null,
        expectedStepRowId: String? = null, expectedStartedAt: Long? = null,
    ): SubmitOutcome {
        val deps = deps()
        return try {
            var signature: VerifiedSignature? = null
            val need = store.read { signatureNeed(this, instanceId, stepOid, action) }
            if (need != null) {
                when (val check = signatures.verify(instanceId, need.row.id)) {
                    is SignatureCheck.Refused -> {
                        if (check.code != SIGNATURE_REQUIRED) {
                            store.transaction { insertSignature(failedSignatureRow(need, check.code, action, actor, clock.nowMs())) }
                        }
                        return SubmitOutcome.Rejected(check.code, signatureRefusalMessage(check.code))
                    }
                    is SignatureCheck.Verified -> signature = VerifiedSignature(
                        need.block, check.signerName, check.method, actor ?: check.signerName, need.row.id, need.row.startedAt,
                    )
                }
            }
            withInstanceLock(instanceId) {
                store.transaction {
                    submitCore(this, deps, instanceId, stepOid, action, actionIndex, actor, signature, ActivationToken.of(expectedStepRowId, expectedStartedAt))
                }
                SubmitOutcome.Accepted
            } ?: busy()
        } catch (r: SubmitRejection) {
            SubmitOutcome.Rejected(r.code, r.message)
        } catch (e: Exception) {
            engineError(e)
        } finally {
            fireWake(deps)
        }
    }

    fun instance(id: String): InstanceRow? = store.read { instance(id) }

    /** True while [instanceId]'s row exists (any status). */
    fun instanceExists(instanceId: String): Boolean = store.read { instance(instanceId) } != null

    /**
     * How [instanceId] ended, read from its runtime_history row (Plan 6: the scheduler's chain trigger);
     * null while it runs or when it is unknown. Outputs are keyed by each entry's `name`.
     */
    fun runEnding(instanceId: String): RunEnding? = store.read { history(instanceId) }?.let(RunEnding::of)

    /** Every instance whose status is not terminal ([InstanceStatus.LIVE]: incl. paused, pausing, stopping...), unordered. */
    fun liveInstances(): List<InstanceRow> = store.read { instancesByStatus(InstanceStatus.LIVE) }

    // ── operator controls (C.1.2, C.1.6-C.1.9, C.7) ──
    //
    // A control request only writes the transitional status (and, for Stop / Abort / skip, one
    // runtime_control_event row) in one transaction; the control pass ([runOnce]) does the work.
    // Standalone has no users: [actor] is the operator's name when the caller knows it (recorded on
    // the control event and in OPERATOR trace lines), else null. Rejections are
    // `RUNTIME_NOT_FOUND` / `RUNTIME_INVALID_STATE` (`cannot <verb> from <status>`).

    /** `requestPause`: running -> pausing. */
    fun pause(id: String): SubmitOutcome = control(id) { requestPause(this, clock.nowMs(), id) }

    /** `requestResume`: paused -> resuming. */
    fun resume(id: String): SubmitOutcome = control(id) { requestResume(this, clock.nowMs(), id) }

    /** `requestStop`: running / paused / pausing -> stopping. [reason] is stored on the control event (Solo addition). */
    fun stop(id: String, reason: String? = null, actor: String? = null): SubmitOutcome =
        control(id) { requestStop(this, clock.nowMs(), id, actor, reason) }

    /** `requestAbort`: queued / running / pausing / paused / resuming / stopping -> aborting; stopping_cleanup -> aborting (escalate). */
    fun abort(id: String, reason: String? = null, actor: String? = null): SubmitOutcome =
        control(id) { requestAbort(this, clock.nowMs(), id, actor, reason) }

    /**
     * `requestSkipCleanup` ("Stop now" / "Abort now"): [kind] `stop` from stopping / stopping_cleanup,
     * `abort` from aborting / aborting_cleanup; back to the halt status with `cleanup_skip = kind`.
     */
    fun skipCleanup(id: String, kind: String, actor: String? = null): SubmitOutcome {
        require(kind == STOP || kind == ABORT) { "kind must be 'stop' or 'abort'" }
        return control(id) { requestSkipCleanup(this, clock.nowMs(), id, kind, actor) }
    }

    /**
     * C.7.3 Stop from a step: the waiting screen [stepRowId] of a `running` instance whose fixed bar
     * allows Stop asks for the workflow stop (recorded with the step on the control event).
     * Rejections: `NOT_RUNNING`, `STEP_NOT_FOUND` (Solo: the reference's 404), `STEP_NOT_WAITING`,
     * `STOP_NOT_ALLOWED`, and the request's own `RUNTIME_*` codes.
     */
    fun stopFromStep(instanceId: String, stepRowId: String, reason: String? = null, actor: String? = null): SubmitOutcome =
        control(instanceId) { stopFromStepCore(this, clock.nowMs(), instanceId, stepRowId, actor, reason) }

    /**
     * C.7.2 Back on the waiting screen [stepRowId]: set it aside (run `went_back`) and reopen the
     * screen the cascade carried to it, prefilled with what was submitted there. Rejections:
     * `NOT_RUNNING` (not exactly `running`), `INSTANCE_BUSY`, `STEP_NOT_FOUND`, `STEP_NOT_WAITING`, `BACK_NOT_ALLOWED`.
     */
    fun back(instanceId: String, stepRowId: String, actor: String? = null): SubmitOutcome {
        val deps = deps()
        return try {
            withInstanceLock(instanceId) {
                store.transaction { goBackCore(this, deps, instanceId, stepRowId, actor) }
                SubmitOutcome.Accepted
            } ?: busy()
        } catch (r: SubmitRejection) {
            SubmitOutcome.Rejected(r.code, r.message)
        } catch (e: Exception) {
            engineError(e)
        } finally {
            fireWake(deps)
        }
    }

    /**
     * force-complete.ts `forceCompleteStep`: open a waiting GATE now, or complete a waiting
     * repeating SCRIPT with its pending outputs, through the same path a TRUE evaluation takes.
     * [fromPilot] may only force timed gates and repeating scripts. Rejections: `RUNTIME_NOT_FOUND`,
     * `INSTANCE_PAUSED`, `RUNTIME_INVALID_STATE`, `INSTANCE_BUSY`, `STEP_NOT_FOUND`,
     * `ALREADY_COMPLETED`, `NOT_FORCEABLE`, `ALREADY_OPEN`.
     */
    fun forceComplete(
        instanceId: String, stepRowId: String, reason: String? = null, actor: String? = null, fromPilot: Boolean = false,
    ): SubmitOutcome {
        val deps = deps()
        return try {
            store.read { forceCompletePrecheck(this, instanceId) }
            withInstanceLock(instanceId) {
                store.transaction { forceCompleteCore(this, deps, instanceId, stepRowId, reason, actor, fromPilot) }
                SubmitOutcome.Accepted
            } ?: busy()
        } catch (r: SubmitRejection) {
            SubmitOutcome.Rejected(r.code, r.message)
        } catch (e: Exception) {
            engineError(e)
        } finally {
            fireWake(deps)
        }
    }

    /** The tryLock found another unit of work holding the instance (never `NOT_RUNNING`: the run may well be running). */
    private fun busy() = SubmitOutcome.Rejected(INSTANCE_BUSY, "the engine is working this runtime workflow — try again")

    /** One control request: blocking lock (E.8.5 item 3), one store transaction. */
    private fun control(id: String, block: StoreTx.() -> Unit): SubmitOutcome = try {
        withInstanceLockBlocking(id) { store.transaction(block) }
        SubmitOutcome.Accepted
    } catch (r: ControlRejection) {
        SubmitOutcome.Rejected(r.code, r.message)
    } catch (r: SubmitRejection) {
        SubmitOutcome.Rejected(r.code, r.message)
    } catch (e: Exception) {
        engineError(e)
    }

    /**
     * [ENGINE_ERROR] for an unexpected [Exception] on an operator path (Plan 5). Every write of the call ran in a
     * store transaction that the throw rolled back (the store's poison rule turns a store failure into a
     * rolled-back [com.trajectorypro.solo.engine.store.StoreTransactionFailedException]). An [Error] is not caught.
     */
    private fun engineError(e: Exception): SubmitOutcome.Rejected {
        log.log(Level.WARNING, "operator call failed", e)
        return SubmitOutcome.Rejected(ENGINE_ERROR, e.message ?: e::class.simpleName ?: "engine error")
    }

    /** The ROOT property store (`workflow_instance.property_store`). */
    fun properties(id: String): Map<String, String> =
        store.read { instance(id) }?.propertyStore?.mapValues { JsValues.stringOf(it.value) } ?: emptyMap()

    /** Rows waiting for an operator (`WAITING_USER`), oldest first. */
    fun waitingSteps(instanceId: String): List<WaitingStep> =
        store.read { steps(instanceId) }
            .filter { it.state == StepState.WAITING_USER }
            .sortedWith(compareBy({ it.startedAt ?: it.createdAt }, { it.seq }))
            .mapNotNull { r -> canonicalStepType(r.stepType)?.let { WaitingStep(r.id, r.stepOid, it, r.contextPath, r.startedAt) } }

    // ── operator reads (Plan 5; implementations in OperatorReads.kt / WhereYouAre.kt) ──

    /** Every non-terminal run with its [ActiveStep]s, oldest `queuedAt` first. */
    fun liveRuns(): List<LiveRun> = store.read { readLiveRuns(this) }

    /** [instanceId]'s rows in READY, EXECUTING, any WAITING_* or PAUSED, oldest `startedAt` first (empty when the instance is gone). */
    fun activeSteps(instanceId: String): List<ActiveStep> = store.read { readActiveSteps(this, instanceId) }

    /**
     * The diagram of the (sub-)workflow holding step row [stepRowId] ([WorkflowDiagram]), or of the top-level workflow
     * with no [stepRowId]; null when it cannot be read.
     */
    fun diagram(instanceId: String, stepRowId: String?): WorkflowDiagram? = store.read { readDiagram(this, instanceId, stepRowId) }

    /** The resource names [instanceId]'s steps are queued for (any workflow level), first seen first. */
    fun resourceWaits(instanceId: String): List<String> = store.read { readResourceWaits(this, instanceId) }

    /** What the run screen shows for the waiting user step [stepRowId] (see [StepView]); null unless a USER_INTERACTION / YES_NO row is WAITING_USER or PAUSED. */
    fun stepView(instanceId: String, stepRowId: String): StepView? = store.read { readStepView(this, instanceId, stepRowId) }

    /** "Where you are": the steps of the (sub-)workflow holding [stepRowId], in walk order (where.ts). */
    fun whereYouAre(instanceId: String, stepRowId: String): List<WhereItem> = store.read { readWhereYouAre(this, instanceId, stepRowId) }

    /** History summaries matching [query], newest `finishedAt` first, then id. */
    fun history(query: HistoryQuery): List<HistorySummary> =
        store.read { historySummaries(query.finalStates, query.masterOids, query.limit.coerceAtLeast(0)) }

    /** The full record of the history row whose own id is [historyId] (not the instance id); null when absent. */
    fun historyRecord(historyId: String): HistoryRecord? = store.read { readHistoryRecord(this, historyId) }

    /**
     * Delete the history records whose own ids are in [historyIds] (see [StoreTx.deleteHistory]), in one transaction;
     * ids with no record are ignored. Returns how many records were deleted. Running workflows are not touched.
     */
    fun deleteHistory(historyIds: Collection<String>): Int = store.transaction { historyIds.count { deleteHistory(it) } }

    /** The history summary of [instanceId]; null while it runs (or when it never ended). */
    fun historyOfInstance(instanceId: String): HistorySummary? = store.read { historyByInstance(instanceId) }

    /** The instance row and its step rows in one read (for [deliveredForm]); null when the instance is gone. */
    internal fun readInstanceAndSteps(instanceId: String): Pair<InstanceRow, List<StepRow>>? =
        store.read { instance(instanceId)?.let { it to steps(instanceId) } }

    /**
     * Run every due gate / repeating-script row (`wake_at <= clock.nowMs()`) of a running-like
     * instance, one claimed row at a time (loop.ts processDueGateWork), until none is due.
     */
    fun runDue() {
        var units = 0
        while (units < MAX_DUE_UNITS) {
            val deps = deps() // one flag per unit
            val did = try { processDueWork(deps) } finally { fireWake(deps) }
            if (!did) break
            units++
        }
    }

    /**
     * Earliest pending `wake_at` among due-work rows (WAITING_GATE / WAITING_SCRIPT) of running-like
     * instances, or null when nothing is waiting on a timer. Plan 7 arms its alarm from this; a
     * paused instance's rows are excluded (nothing evaluates while paused).
     */
    fun nextWakeAt(): Long? = store.read {
        instancesByStatus(InstanceStatus.RUNNING_LIKE)
            .flatMap { steps(it.id) }
            .filter { it.state in DUE_WORK_STATES }
            .mapNotNull { it.wakeAt }
            .minOrNull()
    }

    // ── resources (D.4.3-D.4.5, design §5.2) ──

    /** The device-wide environment-tier registry (definitions, live counters, waiters, holders, verb log). */
    fun resourceRegistry(): EnvResourceRegistry = store.read { envResources() }

    /**
     * Register or redefine [env]'s environment-tier resources (keyed `<env.oid>:<name>`). The first
     * import sets a resource's count, shares and names; a re-import with the same type keeps them and
     * takes only the description, and a type change takes the whole imported definition (reference
     * `78c5cb9b`). Re-import never drops holds or waiters. Returns the load warnings and every
     * definition conflict (a changed type or description) for the import UI.
     */
    fun importEnvironmentDefinition(env: EnvironmentSpecification): EnvImportResult =
        store.transaction { importEnvironment(this, env, clock.nowMs()) }

    /**
     * Remember which environments were loaded with one stored workflow version ([envOids], in order: inline ones and
     * those from the package's environment files). A run of that version sees the value properties of these
     * environments; the stored workflow itself carries only the inline ones.
     */
    fun recordWorkflowEnvironments(masterOid: String, version: String, state: String, envOids: List<String>) {
        store.transaction { recordWorkflowEnvs(this, masterOid, version, state, envOids) }
    }

    /** D.4.5 `release-holder`: release one holder row's units and delete the row. */
    fun releaseHolder(resourceKey: String, holder: Long, actor: String? = null): ResourceVerbResult =
        resourceVerb(ResourceVerbInput("release-holder", resourceKey, holderId = holder), actor)

    /**
     * D.4.5 `release` (untracked): free capacity no holder or reserved grant accounts for — [amount] units of a counted
     * resource (default 1), or the untracked held [poolName] of a named pool. Refused with `NOTHING_TO_RELEASE` when
     * that much is not untracked ([EnvResourceRegistry.untrackedCapacity]).
     */
    fun releaseUntracked(resourceKey: String, amount: Int? = null, poolName: String? = null, actor: String? = null): ResourceVerbResult =
        resourceVerb(ResourceVerbInput("release", resourceKey, amount = amount, poolName = poolName), actor)

    /** D.4.5 `reset`: drop unconsumed grants and every holder row, restore the initial state, keep the queue. */
    fun resetResource(resourceKey: String, actor: String? = null): ResourceVerbResult =
        resourceVerb(ResourceVerbInput("reset", resourceKey), actor)

    /** D.4.5 `cancel-waiter`: remove one waiter (a granted one gives its reservation back). */
    fun cancelWaiter(resourceKey: String, waiter: Long, actor: String? = null): ResourceVerbResult =
        resourceVerb(ResourceVerbInput("cancel-waiter", resourceKey, waiterId = waiter), actor)

    /** D.4.5 `clear-sync`: empty a sync resource's queues and drop its granted waiters. */
    fun clearSync(resourceKey: String, actor: String? = null): ResourceVerbResult =
        resourceVerb(ResourceVerbInput("clear-sync", resourceKey), actor)

    /**
     * Reference `set-capacity`: change a resource's shares or count ([useLimit], binary shared / countable) or its
     * names ([names], named pool). The new room is granted to waiting runs at once, in arrival order; current holds
     * are kept, even above a lowered number. A same-type re-import keeps the change. Throws [ResourceVerbException]
     * (`RESOURCE_NOT_FOUND`, `NOT_SUPPORTED`, `VALIDATION`) without writing anything.
     */
    fun setResourceCapacity(resourceKey: String, useLimit: Int? = null, names: List<String>? = null, actor: String? = null): ResourceVerbResult =
        store.transaction { runSetCapacity(this, clock.nowMs(), resourceKey, useLimit, names, actor) }

    /**
     * Change one live value of an environment value property on the device. Running workflows that include the
     * environment see it at their next unit of work; their waiting gates and repeating scripts re-check now. Never
     * adds an entry. Throws [ResourceVerbException] (`VALUE_NOT_FOUND`, `VALIDATION`) without writing anything.
     */
    fun setEnvironmentValue(envOid: String, property: String, entry: String, value: String, actor: String? = null): ResourceVerbResult {
        val result = store.transaction { runSetEnvValue(this, clock.nowMs(), envOid, property, entry, value, actor) }
        if (result.affectedInstanceIds.isNotEmpty()) {
            try { onWake?.invoke() } catch (e: Exception) { log.log(Level.WARNING, "onWake hook failed", e) }
        }
        return result
    }

    /** Every unfinished run's workflow-level resources ([RunResources]); a run without any is left out. */
    fun runResources(): List<RunResources> = store.read { readRunResources(this) }

    /**
     * Free a workflow-level resource of ONE run by hand. [verb]: `release` (one unit; [amount] units of a countable
     * resource; the held [poolName] of a named pool), `reset`, `clear-sync`, or `cancel-waiter` for the step
     * [waiterStepOid] queued on it, which then fails catchably. Steps the change grants run at once; the run's step
     * log gets an `OPERATOR` line. Throws [ResourceVerbException] without writing anything: `RUNTIME_NOT_FOUND`,
     * `INSTANCE_PAUSED`, `RUNTIME_INVALID_STATE` (the run is finished or halting), `INSTANCE_BUSY`, `RESOURCE_NOT_FOUND`, `NOTHING_TO_RELEASE`,
     * `WAITER_NOT_FOUND`, `NOT_A_SYNC_RESOURCE`, `NOT_SUPPORTED`, `VALIDATION`.
     */
    fun runResourceVerb(
        instanceId: String, key: String, verb: String,
        amount: Int? = null, poolName: String? = null, waiterStepOid: String? = null, actor: String? = null,
    ): ResourceVerbResult {
        val deps = deps()
        return try {
            withInstanceLock(instanceId) {
                store.transaction { runInstanceResourceVerb(this, deps, instanceId, key, verb, amount, poolName, waiterStepOid, actor) }
            } ?: throw ResourceVerbException("INSTANCE_BUSY", "the engine is working this runtime workflow — try again")
        } finally {
            fireWake(deps)
        }
    }

    /** Every verb runs as ONE store transaction (no instance lock: the store serializes it with every unit). */
    internal fun resourceVerb(input: ResourceVerbInput, actor: String?): ResourceVerbResult =
        store.transaction { runResourceVerb(this, clock.nowMs(), input, actor) }

    // ── C.8.4 retention sweep (core/sweep.ts runSweep) ──

    /**
     * Delete retention-expired terminal instances: final status, `endedAt < now - [retentionMs]`,
     * owning no environment holder, oldest first, in batches of [batchSize], at most [maxBatches]
     * row-deleting batches (re-queried while a batch came back full). Each batch is ONE store
     * transaction that also drops the deleted instances' registry waiters; history, step runs,
     * signatures and control events survive. A candidate whose instance lock is busy is skipped
     * (`FOR UPDATE SKIP LOCKED`); locks are taken before the transaction opens. Returns rows deleted.
     * The host calls this on its own timer (reference: first after 5 s, then every 30 s), never
     * from the work loop.
     */
    fun sweepFinished(retentionMs: Long = 3_600_000, batchSize: Int = 500, maxBatches: Int = 10): Int {
        require(batchSize > 0) { "batchSize must be positive" }
        val cutoff = clock.nowMs() - retentionMs
        var deleted = 0
        var batches = 0
        while (batches < maxBatches) {
            val candidates = store.read { sweepCandidates(this, cutoff, batchSize) }
            if (candidates.isEmpty()) break
            val n = withInstanceLocksSkipping(candidates) { held ->
                if (held.isEmpty()) 0 else store.transaction { deleteSwept(this, held, cutoff) }
            }
            deleted += n
            if (n > 0) batches++
            if (n < batchSize) break
        }
        return deleted
    }

    /**
     * `tryLock` every id in [ids] (busy ones are skipped, never waited on), run [block] with the ids
     * actually held, then prune each held entry and unlock it. Only for instances that are terminal
     * (or gone) by the time [block] returns, so pruning matches [runLocked]'s rule.
     */
    private fun <T> withInstanceLocksSkipping(ids: List<String>, block: (List<String>) -> T): T {
        val held = ArrayList<Pair<String, ReentrantLock>>(ids.size)
        try {
            for (id in ids) {
                val lock = locks.computeIfAbsent(id) { ReentrantLock() }
                if (lock.tryLock()) held += id to lock
            }
            return block(held.map { it.first })
        } finally {
            for ((id, lock) in held) {
                locks.remove(id, lock)
                lock.unlock()
            }
        }
    }

    // ── loop.ts runOnce / runOneUnit ──

    /**
     * One unit of work, trying in order and returning on the first that did work (C.3.1):
     * acquire+start one queued instance; advance one READY step; one due gate / repeating-script
     * row; one control pass on a transitional instance. (finalizeOrphanedActions, the reference's
     * first unit, is not ported: v1 never queues a cleanup action to abort.)
     */
    internal fun runOnce(): Boolean {
        val deps = deps()
        return try {
            startOneQueued(deps) || advanceOneReady(deps) || processDueWork(deps) || runControlPass(deps)
        } catch (e: Exception) {
            log.log(Level.WARNING, "runOnce cycle failed", e)
            false
        } finally {
            fireWake(deps)
        }
    }

    /**
     * gate.ts `processDueGateWork` (C.4.7, C.8.1): claim ONE running-like instance with a due
     * WAITING_GATE / WAITING_SCRIPT row and evaluate its oldest-wake row. The store filters only on
     * `wake_at <= now`, so state and instance status are filtered here (paused / stopping
     * instances never evaluate, §5.7); instances are claimed oldest `updated_at` first, rows
     * `(wake_at, seq)`. A deterministic failure settles that instance errored (C2 posture).
     */
    private fun processDueWork(deps: EngineDeps): Boolean {
        val asOf = deps.now()
        val candidates = store.transaction {
            dueWakeups(asOf).map { it.first }.distinct().mapNotNull { instance(it) }
                .filter { InstanceStatus.isRunningLike(it.status) && dueRows(this, it.id, asOf).isNotEmpty() }
        }.sortedWith(compareBy({ it.updatedAt }, { it.runtimeNumber }))
        for (c in candidates) {
            val done = withInstanceLock(c.id) {
                try {
                    store.transaction {
                        val row = instance(c.id) ?: return@transaction false
                        if (!InstanceStatus.isRunningLike(row.status)) return@transaction false
                        val target = dueRows(this, c.id, asOf).firstOrNull() ?: run {
                            // Raced: bump updated_at so claim ordering does not head-of-line block.
                            updateInstance(row.copy(updatedAt = deps.now()))
                            return@transaction false
                        }
                        val ctx = WorkflowContext.open(this, row, deps)
                        val stepDef = ctx.findStep(target.stepOid)?.second
                        if (stepDef == null) {
                            // Defensive: unresolvable def, clear the timer so the row is never revisited.
                            ctx.updateRow(target.id) { copy(wakeAt = null, updatedAt = deps.now()) }
                            return@transaction true
                        }
                        if (target.state == StepState.WAITING_SCRIPT) evaluateScriptOnClaim(ctx, target, stepDef)
                        else evaluateGateOnClaim(ctx, target, stepDef)
                        true
                    }
                } catch (e: Exception) {
                    settleFailedInstance(c.id, e, deps)
                    log.log(Level.WARNING, "instance ${c.id} settled errored", e)
                    true
                }
            } ?: continue
            if (done) return true
        }
        return false
    }

    /** The instance's due-work rows (state WAITING_GATE / WAITING_SCRIPT, `wake_at <= asOf`), `(wake_at, seq)` order. */
    private fun dueRows(tx: StoreTx, instanceId: String, asOf: Long): List<StepRow> =
        tx.steps(instanceId)
            .filter { it.state in DUE_WORK_STATES && it.wakeAt != null && it.wakeAt <= asOf }
            .sortedWith(compareBy({ it.wakeAt }, { it.seq }))

    /** C.1.4: acquire + start is ONE atomic transaction; oldest `queued_at` first, busy skipped. */
    private fun startOneQueued(deps: EngineDeps): Boolean {
        val candidates = store.transaction { instancesByStatus(setOf(InstanceStatus.QUEUED)) }
            .sortedWith(compareBy({ it.queuedAt ?: Long.MAX_VALUE }, { it.updatedAt }, { it.runtimeNumber }))
        for (c in candidates) {
            val done = withInstanceLock(c.id) {
                try {
                    store.transaction {
                        val row = instance(c.id)?.takeIf { it.status == InstanceStatus.QUEUED } ?: return@transaction false
                        acquireAndStart(this, deps, row)
                        true
                    }
                } catch (e: Exception) {
                    // DIVERGENCE (Solo v1): loop.ts:725-732 gives the bounded retry ONLY to a tagged
                    // StartRecoveryFailedError and re-throws anything else (silent rollback to `queued`,
                    // no attempt count, no queued_at rotation). Here ANY throw out of the start
                    // transaction is counted the same way, so a poisoned run rotates to the back of the
                    // queue and settles errored at the cap instead of staying queued-oldest and stopping
                    // every later pump on itself.
                    val cause = (e as? StartRecoveryFailedError)?.cause ?: e
                    recoverFailedStart(c.id, cause, deps)
                    log.log(Level.WARNING, "instance ${c.id} start failed", cause)
                    true
                }
            } ?: continue
            if (done) return true
        }
        return false
    }

    /** C.3.5: claim the running-like instance with a READY row and the oldest `updated_at`. */
    private fun advanceOneReady(deps: EngineDeps): Boolean {
        val candidates = store.transaction {
            instancesByStatus(InstanceStatus.RUNNING_LIKE).filter { i -> steps(i.id).any { it.state == StepState.READY } }
        }.sortedWith(compareBy({ it.updatedAt }, { it.runtimeNumber }))
        for (c in candidates) {
            val done = withInstanceLock(c.id) {
                try {
                    store.transaction {
                        val row = instance(c.id) ?: return@transaction false
                        if (!InstanceStatus.isRunningLike(row.status)) return@transaction false
                        processReadyStep(WorkflowContext.open(this, row, deps))
                    }
                } catch (e: Exception) {
                    settleFailedInstance(c.id, e, deps)
                    log.log(Level.WARNING, "instance ${c.id} settled errored", e)
                    true
                }
            } ?: continue
            // A candidate that did no work (e.g. resource-blocked: it only rotated) must not end the
            // unit: try the next one, as processDueWork does (final review item 1).
            if (done) return true
        }
        return false
    }

    /**
     * control.ts `runControlPass`: claim the transitional instance with the oldest `updated_at`
     * (busy ones skipped) and run its pass in one transaction. A throw is recovered with
     * [recoverFailedControlPass] (never propagated). Returns whether the pass did work.
     */
    private fun runControlPass(deps: EngineDeps): Boolean {
        val candidates = store.transaction { instancesByStatus(TRANSITIONAL_STATUSES) }
            .sortedWith(compareBy({ it.updatedAt }, { it.runtimeNumber }))
        for (c in candidates) {
            val did: Boolean? = withInstanceLock(c.id) {
                try {
                    store.transaction {
                        val row = instance(c.id)?.takeIf { it.status in TRANSITIONAL_STATUSES } ?: return@transaction null
                        runControlPassOn(WorkflowContext.open(this, row, deps))
                    }
                } catch (e: Exception) {
                    recoverFailedControlPass(c.id, e, deps)
                    log.log(Level.WARNING, "instance ${c.id} control pass failed, recovery engaged", e)
                    true
                }
            }
            // A pass with nothing new to do (e.g. a stop waiting on a live action) moves on to the
            // next transitional instance instead of ending the unit (final review item 1).
            if (did == true) return true
        }
        return false
    }

    /**
     * control.ts `recoverFailedControlPass` (C.1.10): in a new transaction, below
     * [MAX_CONTROL_PASS_ATTEMPTS] count `controlPassAttempts` (the persist rotates `updated_at`, so
     * a poisoned instance never starves the others); at the cap trace ERRORED, record failed runs,
     * force every non-terminal row ERRORED with `wake_at` cleared and settle `errored` from the
     * transitional status it was claimed in.
     */
    private fun recoverFailedControlPass(instanceId: String, err: Throwable, deps: EngineDeps) {
        val message = err.message ?: err.toString()
        store.transaction {
            val row = instance(instanceId) ?: return@transaction
            if (row.status !in TRANSITIONAL_STATUSES) return@transaction
            val ctx = WorkflowContext.open(this, row, deps)
            val attempts = ctx.state.controlPassAttempts + 1
            if (attempts >= MAX_CONTROL_PASS_ATTEMPTS) {
                ctx.recordTrace(null, TraceState.ERRORED, null, "$message (after $attempts failed control-pass attempts)")
                ctx.recordFailedActiveRuns(message)
                forceNonTerminalRowsErrored(ctx, message, clearWake = true)
                ctx.persist()
                settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED, from = row.status, cleanupEndReason = engineErrorReason(message))
                return@transaction
            }
            ctx.updateState { copy(controlPassAttempts = attempts) }
            ctx.persist()
        }
    }

    /**
     * loop.ts `recoverFailedStart` (C.1.4): in a new transaction, if the row is still `queued`,
     * count `engine_state.startAttempts` (read and written raw: EngineState drops the key on load,
     * exactly as the reference's start path does); below [MAX_START_ATTEMPTS] rotate to the back
     * of the queue, at the cap trace ERRORED and settle `errored` from `queued`.
     */
    private fun recoverFailedStart(instanceId: String, err: Throwable, deps: EngineDeps) {
        val message = err.message ?: err.toString()
        store.transaction {
            val row = instance(instanceId) ?: return@transaction
            if (row.status != InstanceStatus.QUEUED) return@transaction
            val attempts = ((row.engineState["startAttempts"] as? JsonPrimitive)?.intOrNull ?: 0) + 1
            if (attempts >= MAX_START_ATTEMPTS) {
                val ctx = WorkflowContext.open(this, row, deps)
                ctx.recordTrace(null, TraceState.ERRORED, null, "$message (after $attempts failed start attempts)")
                settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED, from = InstanceStatus.QUEUED)
                return@transaction
            }
            val now = deps.now()
            updateInstance(row.copy(
                engineState = JsonObject(row.engineState + ("startAttempts" to JsonPrimitive(attempts))),
                queuedAt = now, updatedAt = now,
            ))
        }
    }

    /**
     * loop.ts `settleFailedInstance` (C.1.10): a transition threw and rolled back; in a new
     * transaction, if still running-like: trace ERRORED, failed runs for active rows, persist,
     * force non-terminal rows ERRORED (wake_at kept), settle `errored` from the current status.
     */
    internal fun settleFailedInstance(instanceId: String, err: Throwable, deps: EngineDeps = this.deps()) {
        val message = err.message ?: err.toString()
        store.transaction {
            val row = instance(instanceId) ?: return@transaction
            if (!InstanceStatus.isRunningLike(row.status)) return@transaction
            val ctx = WorkflowContext.open(this, row, deps)
            ctx.recordTrace(null, TraceState.ERRORED, null, message)
            ctx.recordFailedActiveRuns(message)
            queueLiveCleanupActions(ctx)
            ctx.persist()
            forceNonTerminalRowsErrored(ctx, message, clearWake = false)
            settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED, from = row.status, cleanupEndReason = engineErrorReason(message))
        }
    }

    companion object {
        /** loop.ts `MAX_START_ATTEMPTS`. */
        const val MAX_START_ATTEMPTS = 3

        /** Safety cap on due units per [runDue] call. */
        private const val MAX_DUE_UNITS = 100_000

        /** Row states the due-work unit evaluates (gate.ts `WAITING_STATES`). */
        private val DUE_WORK_STATES = setOf(StepState.WAITING_GATE, StepState.WAITING_SCRIPT)

        /** operator-cleanup.ts `engineErrorReason`: first line, trimmed, at most 200 chars. */
        internal fun engineErrorReason(message: String): String {
            val first = JsValues.trim(message.split(Regex("\r?\n")).first())
            return "engine error: " + if (first.length > 200) first.take(197) + "..." else first
        }
    }
}
