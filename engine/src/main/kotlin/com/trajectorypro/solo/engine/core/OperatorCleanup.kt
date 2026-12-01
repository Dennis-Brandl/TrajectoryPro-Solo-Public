package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.spec.TrySpecification
import com.trajectorypro.solo.engine.store.ControlEventRow
import java.util.logging.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Port of core/operator-cleanup.ts (the pure half) and core/operator-cleanup-flow.ts (the
// transactional half) plus transition.ts `tearDownForOperatorEnd` / `catchNetworkOids` /
// `cleanupAllowedOids` / `refuseOutsideCleanup` and context.ts `queueLiveCleanupActions`
// (spec C.1.9). While a CATCH cleanup network runs the instance sits in 'stopping_cleanup' /
// 'aborting_cleanup': running-like for dispatch, never pausable, never claimed by the control pass.
//
// v1 has no action client, so no step row ever carries an action instance: the pendingAborts queue
// is ported (and written) but can never receive an entry, and finalizeOrphanedActions (the loop's
// after-commit ABORT + DELETE sender) is not ported — it would only ever scan an empty queue.

private val cleanupLog: Logger = Logger.getLogger("com.trajectorypro.solo.engine.core.OperatorCleanup")

internal const val STOP = "stop"
internal const val ABORT = "abort"

internal val HALT_STATUS = mapOf(STOP to "stopping", ABORT to "aborting")
internal val CLEANUP_STATUS = mapOf(STOP to "stopping_cleanup", ABORT to "aborting_cleanup")
internal val FINAL_STATUS = mapOf(STOP to InstanceStatus.STOPPED, ABORT to InstanceStatus.ABORTED)
internal val OPERATOR_MODE = mapOf(STOP to "OPERATOR_STOP", ABORT to "OPERATOR_ABORT")
private val LABEL = mapOf(STOP to "Operator Stop", ABORT to "Operator Abort")

/** operator-cleanup.ts `OPERATOR_ABORT_CONFIRM_TIMEOUT_MS`. */
const val OPERATOR_ABORT_CONFIRM_TIMEOUT_MS = 30_000L

private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
private fun JsonElement?.strList(): List<String> = (this as? JsonArray)?.mapNotNull { it.str() } ?: emptyList()
private fun strs(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })

/** engine-state.ts `OperatorCleanup` (E.3), the typed view of `engine_state.operatorCleanup`. */
internal data class OperatorCleanup(
    val kind: String,
    /** 'halting' (confirmed abort waiting on its actions) | 'cleanup' (the network runs). */
    val phase: String,
    val catchOid: String,
    val haltStartedAt: String,
    val cleanupStartedAt: String?,
    val inheritedHolds: List<String>,
    val inheritedUse: Map<String, List<String>>,
    val abortPending: List<String>,
    val pendingAborts: JsonArray,
) {
    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "kind" to JsonPrimitive(kind), "phase" to JsonPrimitive(phase), "catchOid" to JsonPrimitive(catchOid),
        "haltStartedAt" to JsonPrimitive(haltStartedAt), "cleanupStartedAt" to cleanupStartedAt.json(),
        "inheritedHolds" to strs(inheritedHolds),
        "inheritedUse" to JsonObject(inheritedUse.mapValuesTo(LinkedHashMap()) { strs(it.value) }),
        "abortPending" to strs(abortPending), "pendingAborts" to pendingAborts,
    ))

    companion object {
        fun fromJson(o: JsonObject?): OperatorCleanup? {
            o ?: return null
            return OperatorCleanup(
                kind = o["kind"].str() ?: "", phase = o["phase"].str() ?: "", catchOid = o["catchOid"].str() ?: "",
                haltStartedAt = o["haltStartedAt"].str() ?: "", cleanupStartedAt = o["cleanupStartedAt"].str(),
                inheritedHolds = o["inheritedHolds"].strList(),
                inheritedUse = (o["inheritedUse"] as? JsonObject)?.mapValuesTo(LinkedHashMap()) { it.value.strList() } ?: emptyMap(),
                abortPending = o["abortPending"].strList(),
                pendingAborts = o["pendingAborts"] as? JsonArray ?: JsonArray(emptyList()),
            )
        }
    }
}

internal var WorkflowContext.operatorCleanup: OperatorCleanup?
    get() = OperatorCleanup.fromJson(root.state.operatorCleanup)
    set(v) { root.updateState { copy(operatorCleanup = v?.toJson()) } }

// ── operator-cleanup.ts (pure) ──

/** U1: the ROOT spec's workflow-level row for [kind] (a child's Operator rows never fire, C3). */
internal fun operatorRowFor(spec: MasterWorkflowSpecification, kind: String): TrySpecification? =
    spec.trySpecifications?.firstOrNull { it.mode == OPERATOR_MODE[kind] }

/** §5.2 / C11 / C12: whether this Abort takes the confirmed path (halt, confirm, then the cleanup). */
internal fun wantsConfirmedAbort(root: WorkflowContext, skip: String?, hasStepRows: Boolean): Boolean =
    operatorRowFor(root.spec, ABORT) != null && skip != ABORT && hasStepRows && root.operatorCleanup?.kind != ABORT

/** True while an Operator cleanup network has been started (phase 'cleanup'). */
internal fun isCleanupActive(ctx: WorkflowContext): Boolean = ctx.operatorCleanup?.phase == "cleanup"

/** U6: the inheritedHolds key of an environment-tier hold (workflow-tier keys are the manager's own). */
internal fun envHoldKey(name: String): String = "env:$name"

/** U6: this cleanup step's Acquire on [key] is satisfied by a hold the run had when cleanup began. */
internal fun useInheritedHold(root: WorkflowContext, stepOid: String, key: String): Boolean {
    val oc = root.operatorCleanup ?: return false
    if (oc.phase != "cleanup" || key !in oc.inheritedHolds) return false
    val use = LinkedHashMap(oc.inheritedUse)
    use[stepOid] = (use[stepOid] ?: emptyList()) + key
    root.operatorCleanup = oc.copy(inheritedUse = use)
    return true
}

/**
 * U6: a Release on [key] by this step is a no-op (its Acquire was inherited). Consumes one matching
 * inheritedUse entry: this step's own first, else another cleanup step's.
 */
internal fun releasesInheritedHold(root: WorkflowContext, stepOid: String, key: String): Boolean {
    val oc = root.operatorCleanup ?: return false
    if (oc.phase != "cleanup") return false
    val owners = listOf(stepOid) + oc.inheritedUse.keys.filter { it != stepOid }
    for (owner in owners) {
        val keys = oc.inheritedUse[owner] ?: continue
        val idx = keys.indexOf(key)
        if (idx < 0) continue
        val use = LinkedHashMap(oc.inheritedUse)
        val rest = keys.toMutableList().apply { removeAt(idx) }
        if (rest.isEmpty()) use.remove(owner) else use[owner] = rest
        root.operatorCleanup = oc.copy(inheritedUse = use)
        return true
    }
    return false
}

/** U6: a cleanup step really releases [key]: the original hold is given back for good. */
internal fun forgetInheritedHold(root: WorkflowContext, key: String) {
    val oc = root.operatorCleanup ?: return
    if (oc.phase != "cleanup") return
    root.operatorCleanup = oc.copy(inheritedHolds = oc.inheritedHolds.filter { it != key })
}

/** A live action torn down with the cleanup network (ABORT + DELETE after commit). */
internal data class LiveActionRef(val stepRowId: String, val serverUri: String, val actionInstanceId: String)

/**
 * operator-cleanup.ts `queueCleanupAborts`: append [live] to the root's pendingAborts. `queuedAt`
 * uses the engine clock (the reference uses the wall clock; v1 never queues anything — no step row
 * carries an action instance).
 */
internal fun queueCleanupAborts(root: WorkflowContext, live: List<LiveActionRef>): Boolean {
    val oc = root.operatorCleanup ?: return false
    if (live.isEmpty()) return false
    val at = isoMs(root.now())
    val added = live.map {
        JsonObject(linkedMapOf(
            "stepRowId" to JsonPrimitive(it.stepRowId), "serverUri" to JsonPrimitive(it.serverUri),
            "actionInstanceId" to JsonPrimitive(it.actionInstanceId), "queuedAt" to JsonPrimitive(at),
        ))
    }
    root.operatorCleanup = oc.copy(pendingAborts = JsonArray(oc.pendingAborts + added))
    return true
}

/**
 * context.ts `queueLiveCleanupActions`: every action still live on a non-terminal row goes into
 * pendingAborts, written to engine_state now (whether or not the caller persists afterwards).
 */
internal fun queueLiveCleanupActions(ctx: WorkflowContext) {
    val root = ctx.root
    if (root.operatorCleanup == null) return
    val live = root.rows()
        .filter { !StepState.isTerminal(it.state) && it.actionInstanceId != null && it.actionServerUri != null }
        .map { LiveActionRef(it.id, it.actionServerUri!!, it.actionInstanceId!!) }
    if (!queueCleanupAborts(root, live)) return
    val row = root.instanceRow()
    root.tx.updateInstance(row.copy(engineState = JsonObject(row.engineState + ("operatorCleanup" to (root.state.operatorCleanup ?: JsonNull)))))
}

// ── catch networks (transition.ts) ──

/** transition.ts `catchNetworkOids`: one catch_id's network (CATCH through RETURN), or empty. */
internal fun catchNetworkOids(ctx: WorkflowContext, catchId: String): Set<String> = catchNetworks(ctx)[catchId] ?: emptySet()

/**
 * transition.ts `cleanupAllowedOids` (§5.4): the root steps that may run while a cleanup is active —
 * the Operator CATCH's network plus every CATCH network reachable from its steps' own step-level
 * TRY rows (transitively).
 */
internal fun cleanupAllowedOids(root: WorkflowContext): Set<String> {
    val allowed = LinkedHashSet<String>()
    val oc = root.operatorCleanup ?: return allowed
    val opCatch = root.spec.steps.firstOrNull { it.oid == oc.catchOid }
    val startId = opCatch?.catchId
    if (startId.isNullOrEmpty()) return allowed
    val networks = catchNetworks(root)
    val pending = ArrayDeque(listOf(startId))
    val seen = HashSet<String>()
    while (pending.isNotEmpty()) {
        val cid = pending.removeLast()
        if (!seen.add(cid)) continue
        for (oid in networks[cid] ?: emptySet()) {
            allowed.add(oid)
            val def = root.spec.steps.firstOrNull { it.oid == oid }
            for (t in def?.trySpecifications ?: emptyList()) if (t.catchId.isNotEmpty()) pending.addLast(t.catchId)
        }
    }
    return allowed
}

/**
 * transition.ts `refuseOutsideCleanup` (§5.4 defence in depth): while a cleanup is active, a ROOT
 * step outside [cleanupAllowedOids] never activates — it is refused, logged, and the cleanup ends as
 * failed. Child contexts are never refused. Returns true when it refused (the instance settled).
 */
internal fun refuseOutsideCleanup(ctx: WorkflowContext, stepOid: String): Boolean {
    if (!ctx.isRoot || !isCleanupActive(ctx)) return false
    if (stepOid in cleanupAllowedOids(ctx)) return false
    val name = ctx.spec.steps.firstOrNull { it.oid == stepOid }?.localId ?: stepOid
    cleanupLog.severe(
        "instance ${ctx.id}: step '$name' is outside the Operator cleanup network and may not run while the cleanup is active — ending the cleanup",
    )
    endOperatorCleanup(ctx, CleanupEnd.Failure("step '$name' is outside the cleanup network"))
    return true
}

/**
 * transition.ts `tearDownForOperatorEnd` (§5.1 step 5): every non-terminal root row is torn down the
 * way returnAbandon does (active: cancelled run, IDLE, deleted, with its child subtree; READY:
 * CANCELLED), then resources are released. Returns the live actions those rows had.
 */
internal fun tearDownForOperatorEnd(root: WorkflowContext): List<LiveActionRef> {
    val all = root.rows().sortedWith(compareBy({ it.createdAt }, { it.seq }))
    val live = all.filter { !StepState.isTerminal(it.state) && it.actionInstanceId != null && it.actionServerUri != null }
        .map { LiveActionRef(it.id, it.actionServerUri!!, it.actionInstanceId!!) }
    val known = knownStepOids(root) // before tearDownActiveChild drops the childActive links
    for (row in all) {
        if (row.nodeOid != root.spec.oid) continue // child rows go with their proxy
        if (row.state in ACTIVE_ROW_STATES) {
            tearDownActiveChild(root, row.stepOid)
            root.recordStepRun(row.stepOid, "cancelled")
            root.recordTrace(row.stepOid, TraceState.IDLE)
            root.tx.deleteStep(row.id)
        } else if (row.state == StepState.READY) {
            root.updateRow(row.id) { copy(state = StepState.CANCELLED, updatedAt = root.now()) }
        }
    }
    releaseAllInstanceResources(root, known)
    return live
}

// ── operator-cleanup-flow.ts ──

/** Why an Operator cleanup ended (operator-cleanup-flow.ts `OperatorCleanupEnd`). */
internal sealed interface CleanupEnd {
    object Return : CleanupEnd
    object Drained : CleanupEnd
    data class Failure(val message: String) : CleanupEnd
    object Skipped : CleanupEnd
}

private fun findCatch(root: WorkflowContext, catchId: String) =
    root.spec.steps.firstOrNull { it.canonical() == StepType.CATCH.wire && it.catchId == catchId }

/** control-events.ts `latestControlEvent`: newest event for [verb] (at, then id). */
internal fun latestControlEvent(ctx: WorkflowContext, verb: String): ControlEventRow? =
    ctx.tx.controlEvents(ctx.id).filter { it.verb == verb }.maxWithOrNull(compareBy({ it.atMs }, { it.id }))

/** control-events.ts `toView(..).actorName`: a person's display name (else login), else the label. */
internal fun ControlEventRow.actorName(): String =
    if (actorKind == "user") actorDisplayName ?: actorLoginName ?: "" else actorLabel ?: ""

/**
 * `afterHaltDrained`: called at the halt pass's drained point. Settles exactly as without a cleanup
 * (`FINAL_STATUS[kind]` from `HALT_STATUS[kind]`) when the root has no row for [kind], its CATCH is
 * missing, or the operator asked to skip; ends an already-running cleanup as skipped (the skip's
 * re-halt); otherwise starts the cleanup. Returns true when the instance settled.
 */
internal fun afterHaltDrained(root: WorkflowContext, kind: String): Boolean {
    val row = operatorRowFor(root.spec, kind)
    val catchStep = row?.let { findCatch(root, it.catchId) }
    val oc = root.operatorCleanup
    val alreadyRan = oc?.kind == kind && oc.phase == "cleanup"
    var skip = false
    if (alreadyRan || (row != null && catchStep != null)) skip = root.instanceRow().cleanupSkip == kind
    if (alreadyRan) {
        if (!skip) {
            // Only the operator's skip request moves a running cleanup back to the halt.
            cleanupLog.severe(
                "instance ${root.id}: ${LABEL[kind]} halt drained after its cleanup started, but cleanup_skip is not '$kind' — leaving the instance as it is",
            )
            return false
        }
        endOperatorCleanup(root, CleanupEnd.Skipped)
        return true
    }
    if (row == null || catchStep == null || skip) {
        settleTerminal(root, FINAL_STATUS.getValue(kind), FINAL_STATUS.getValue(kind), from = HALT_STATUS.getValue(kind))
        return true
    }
    startOperatorCleanup(root, kind)
    return false
}

/** `startOperatorCleanup` (C.1.9 steps 1-8). */
internal fun startOperatorCleanup(root: WorkflowContext, kind: String) {
    val row = operatorRowFor(root.spec, kind)
    val catchStep = row?.let { findCatch(root, it.catchId) }
        ?: error("startOperatorCleanup: no ${OPERATOR_MODE[kind]} row with a CATCH on ${root.id}")
    val catchOid = catchStep.oid
    val nowIso = isoMs(root.now())

    // 1. Who sent it (U8 / C7).
    val actor = latestControlEvent(root, kind)
    val name = actor?.actorName()?.takeIf { it.isNotEmpty() } ?: "system"

    // 2. The halted main flow's queued resource waiters are dropped; the cleanup network's own stay.
    val network = catchNetworkOids(root, row.catchId)
    val others = knownStepOids(root).filterTo(LinkedHashSet()) { it !in network }
    root.res.resources?.cancelQueuedWaiters(others)
    if (root.res.envResources != null) sweepEnvTokens(root, envSweepTokens(root.id, others))

    // 3. U6: every unit the workflow holds right now stays held for the cleanup.
    val inherited = LinkedHashSet<String>()
    root.res.resources?.let { m -> for (k in m.keys()) if (m.inUseOf(k) > 0) inherited.add(k) }
    for (h in EnvHold.list(root.state.envHolds)) inherited.add(envHoldKey(h.name))
    val prev = root.operatorCleanup
    root.operatorCleanup = OperatorCleanup(
        kind = kind, phase = "cleanup", catchOid = catchOid,
        haltStartedAt = prev?.haltStartedAt ?: actor?.let { isoMs(it.atMs) } ?: nowIso,
        cleanupStartedAt = nowIso, inheritedHolds = inherited.toList(), inheritedUse = emptyMap(), abortPending = emptyList(),
        pendingAborts = prev?.pendingAborts ?: JsonArray(emptyList()),
    )

    // 4. The CATCH's trigger info (C7): there is no trigger step.
    root.updateState {
        copy(activeCatches = activeCatches.with(catchOid, JsonObject(linkedMapOf(
            "catch_oid" to JsonPrimitive(catchOid),
            "trigger_step_oid" to JsonPrimitive(""),
            "trigger_step_name" to JsonPrimitive(""),
            "trigger_reason" to JsonPrimitive(OPERATOR_MODE.getValue(kind)),
            "error_message" to JsonPrimitive("${if (kind == STOP) "Stopped" else "Aborted"} by operator $name"),
            "activated_at" to JsonPrimitive(nowIso),
        ))))
    }

    // 5. History marker. Standalone has no user ids: a person is recorded by the login name the
    //    request carried (`[by <name>]`, the operator-verb convention); anything else by its label.
    val login = actor?.actorLoginName
    val by = if (actor?.actorKind == "user" && login != null) "[by $login]" else "(by $name)"
    root.recordTrace(null, TraceState.OPERATOR, null, "${LABEL[kind]} cleanup started $by")

    // 6. Still visibly stopping/aborting, but running-like for dispatch.
    val inst = root.instanceRow()
    if (inst.status != HALT_STATUS[kind]) error("startOperatorCleanup: ${root.id} is not '${HALT_STATUS[kind]}'")
    root.tx.updateInstance(inst.copy(status = CLEANUP_STATUS.getValue(kind), updatedAt = root.now()))

    // 7. Run the network (a CATCH has no predecessor: its own oid is the source).
    val settled = activateAndCascade(root, catchOid, catchOid)
    if (!settled) settleIfComplete(root, root.spec.oid)

    // 8.
    root.persist()
}

/**
 * `endOperatorCleanup`: tear the network down, trace why, and settle `FINAL_STATUS[kind]` (U3 / C2,
 * never errored) from whichever of the cleanup or halt status the instance is in. A no-op on an
 * instance in neither (already settled).
 */
internal fun endOperatorCleanup(ctx: WorkflowContext, reason: CleanupEnd) {
    val root = ctx.root
    val oc = root.operatorCleanup ?: return
    val status = root.instanceRow().status
    val from = when (status) {
        CLEANUP_STATUS[oc.kind] -> status
        HALT_STATUS[oc.kind] -> status
        else -> return
    }

    // 1. Live actions are queued for ABORT + DELETE after commit (durable, in this transaction).
    queueCleanupAborts(root, tearDownForOperatorEnd(root))

    // 2.
    val why = when (reason) {
        CleanupEnd.Return -> "RETURN reached"
        CleanupEnd.Drained -> "cleanup finished"
        is CleanupEnd.Failure -> "step failed: ${reason.message}"
        CleanupEnd.Skipped -> "skipped by operator"
    }
    root.recordTrace(null, TraceState.OPERATOR, null, "${LABEL[oc.kind]} cleanup ended: $why")

    // 3-5.
    root.updateState { copy(activeCatches = activeCatches.without(oc.catchOid)) }
    root.persist()
    settleTerminal(root, FINAL_STATUS.getValue(oc.kind), FINAL_STATUS.getValue(oc.kind), from = from)
}

/** The settleTerminal redirect's OPERATOR line (context.ts). */
internal fun cleanupLabel(kind: String): String = LABEL.getValue(kind)
