package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import kotlinx.serialization.json.JsonObject

// Workflow-level resources seen and freed by hand. A resource a workflow declares itself (scope "workflow") lives
// only in its run's `engine_state.resources`: one copy per run, gone with the run. This file is the read model for
// the Environments screen and the port of operator-verbs.ts `runInstanceResourceVerb`'s workflow-tier branch.

/** A step queued on a run's own resource: [kind] `acquire`, `send`, `receive` or `sync`; [amount] for a countable acquire. */
data class RunResourceWaiter(val stepOid: String, val stepName: String, val kind: String, val amount: Int?)

/**
 * One workflow-level resource of one run. [key] is what [MissionEngine.runResourceVerb] takes. [ownerName]: the
 * sub-workflow that declares it, null for the top-level workflow. [inUse] counts units, or names for a named pool;
 * [useLimit] is null for a named pool and a sync point.
 */
data class RunResource(
    val key: String,
    val name: String,
    val ownerName: String?,
    val type: String,
    val inUse: Int,
    val useLimit: Int?,
    val poolNames: List<String>,
    val availableNames: List<String>,
    val waiters: List<RunResourceWaiter>,
)

/** The workflow-level resources of one unfinished run. */
data class RunResources(val instanceId: String, val runtimeLabel: String, val resources: List<RunResource>)

/** Every unfinished run that has at least one workflow-level resource, in [readLiveRuns] order. */
internal fun readRunResources(tx: StoreTx): List<RunResources> =
    tx.instancesByStatus(InstanceStatus.LIVE)
        .sortedWith(compareBy({ it.queuedAt == null }, { it.queuedAt }, { it.createdAt }, { it.runtimeNumber }, { it.id }))
        .mapNotNull { inst ->
            val json = (EngineState.fromJson(inst.engineState).resources) ?: return@mapNotNull null
            val mgr = try { InMemoryResourceManager.fromJson(json) } catch (e: Exception) { return@mapNotNull null }
            val spec = try { com.trajectorypro.solo.engine.spec.SpecJson.parseElement(inst.specJson) } catch (e: Exception) { null }
            val rootOid = spec?.oid
            val list = mgr.keys().mapNotNull { key ->
                val st = mgr.state(key) ?: return@mapNotNull null
                if (st.scope == "environment") return@mapNotNull null
                val named = st as? ResState.NamedPool
                RunResource(
                    key = key,
                    name = key.removePrefix("${st.ownerId}:"),
                    ownerName = if (st.ownerId == rootOid) null else spec?.let { findSpecByOid(it, st.ownerId) }?.localId?.ifBlank { null } ?: st.ownerId,
                    type = st.type,
                    inUse = mgr.inUseOf(key),
                    useLimit = when (st) {
                        is ResState.BinaryExclusive -> 1
                        is ResState.BinaryShared -> st.useLimit
                        is ResState.Countable -> st.useLimit
                        else -> null
                    },
                    poolNames = named?.originalNames?.toList() ?: emptyList(),
                    availableNames = named?.available?.toList() ?: emptyList(),
                    waiters = queuedTokens(mgr, key).map { q ->
                        val def = spec?.let { findStepInSpec(it, q.token) }?.second
                        RunResourceWaiter(q.token, def?.localId?.ifBlank { null } ?: q.token, q.kind, q.amount)
                    },
                )
            }
            if (list.isEmpty()) null else RunResources(inst.id, inst.runtimeLabel, list)
        }

private val RUN_RESOURCE_VERBS = setOf("release", "reset", "clear-sync", "cancel-waiter")

private fun cancelledMessage(name: String) = "Resource \"$name\": wait cancelled by an operator"

/**
 * operator-verbs.ts `runInstanceResourceVerb`, workflow tier, inside the run's own unit of work: change the run's
 * resource manager, fail a cancelled step, resume the steps the change granted, trace `OPERATOR`, save the run and
 * log the verb. Refusals ([ResourceVerbException]) write nothing. One deliberate difference: `clear-sync` also
 * fails every step whose Send / Receive / Synchronize it dropped (the reference leaves them waiting for good, while
 * its environment-tier Clear fails them). A second: a step whose wait is cancelled does not run its Release commands.
 */
internal fun runInstanceResourceVerb(
    tx: StoreTx, deps: EngineDeps, instanceId: String, key: String, verb: String,
    amount: Int?, poolName: String?, waiterStepOid: String?, actor: String?,
): ResourceVerbResult {
    val row = tx.instance(instanceId) ?: throw ResourceVerbException("RUNTIME_NOT_FOUND", "runtime workflow not found")
    // As force-complete's `refuseUnlessRunning`: a verb fails and starts steps, which a paused or halting run must not do
    // (a failure there would not settle the run, and a grant would start work on a network that is being stopped).
    if (row.status == "paused" || row.status == "pausing") throw ResourceVerbException("INSTANCE_PAUSED", "Resume the workflow first")
    if (!InstanceStatus.isRunningLike(row.status)) throw ResourceVerbException("RUNTIME_INVALID_STATE", "runtime workflow is ${row.status}")
    if (verb !in RUN_RESOURCE_VERBS) throw ResourceVerbException("VALIDATION", "unknown verb \"$verb\"")
    val context = WorkflowContext.open(tx, row, deps)
    val mgr = context.res.resources
    val st = mgr?.state(key)?.takeIf { it.scope != "environment" }
        ?: throw ResourceVerbException("RESOURCE_NOT_FOUND", "no workflow-level resource \"$key\" on this runtime workflow")
    val name = key.removePrefix("${st.ownerId}:")
    val cancelled = ArrayList<String>()
    val summary: String

    when (verb) {
        "release" -> {
            when (st) {
                is ResState.Sync -> throw ResourceVerbException("NOT_SUPPORTED", "\"$name\" is a sync resource — use clear-sync")
                is ResState.NamedPool -> {
                    val pn = poolName ?: throw ResourceVerbException("VALIDATION", "poolName is required for a named pool")
                    if (pn !in st.originalNames || pn in st.available) throw ResourceVerbException("NOTHING_TO_RELEASE", "\"$pn\" of \"$name\" is not in use")
                }
                is ResState.Countable -> {
                    val n = amount ?: 1
                    if (n < 1) throw ResourceVerbException("VALIDATION", "amount must be a positive integer")
                    if (n > st.inUse) throw ResourceVerbException("NOTHING_TO_RELEASE", "\"$name\" has only ${st.inUse} unit(s) in use")
                }
                else -> Unit
            }
            val n = if (st is ResState.Countable) amount ?: 1 else null
            if (!mgr.release(key, n, poolName)) throw ResourceVerbException("NOTHING_TO_RELEASE", "\"$name\" has nothing to release")
            summary = "release \"$name\"" + (poolName?.let { " ($it)" } ?: "") + (n?.let { " amount $it" } ?: "")
        }
        "reset" -> {
            if (st is ResState.Sync) cancelled += queuedTokens(mgr, key).map { it.token }
            mgr.resetResources(setOf(key))
            summary = "reset \"$name\""
        }
        "clear-sync" -> {
            if (st !is ResState.Sync) throw ResourceVerbException("NOT_A_SYNC_RESOURCE", "\"$name\" is a ${st.type} resource, not sync")
            cancelled += queuedTokens(mgr, key).map { it.token }
            mgr.resetResources(setOf(key))
            summary = "clear-sync \"$name\""
        }
        else -> { // cancel-waiter: a step QUEUED on this resource only, never one already granted
            if (waiterStepOid == null || queuedTokens(mgr, key).none { it.token == waiterStepOid }) {
                throw ResourceVerbException("WAITER_NOT_FOUND", "step \"${waiterStepOid ?: "?"}\" is not queued on \"$name\"")
            }
            // A queued step whose row is not READY could not be failed: dropping it from the queue would strand it.
            if (tx.steps(instanceId).none { it.stepOid == waiterStepOid && it.state == StepState.READY }) {
                throw ResourceVerbException("WAITER_NOT_FOUND", "step \"$waiterStepOid\" is not waiting on \"$name\" right now — try again")
            }
            mgr.cancelQueuedWaiters(setOf(waiterStepOid))
            mgr.runGrantPass(key)
            cancelled += waiterStepOid
            summary = "cancel-waiter \"$name\" step \"${context.findStep(waiterStepOid)?.second?.localId?.ifBlank { null } ?: waiterStepOid}\""
        }
    }

    val by = "$summary [by ${actor ?: "operator"}]"
    var settled = false
    for (stepOid in cancelled.distinct()) {
        val found = context.findStep(stepOid) ?: continue
        val stepRow: StepRow = tx.steps(instanceId).firstOrNull { it.stepOid == stepOid && it.state == StepState.READY } ?: continue
        // nothingHeld: this tier keeps no record of who holds what, so the step's Release commands would free a unit
        // some OTHER step holds (the reference does exactly that). What the step did acquire earlier stays in use
        // and shows on the screen, where it can be released by hand.
        if (failStep(found.first, stepRow, "ERROR", cancelledMessage(name), nothingHeld = true)) { settled = true; break }
        settleIfComplete(context.root, stepRow.nodeOid)
        if ((tx.instance(instanceId)?.status ?: "") in InstanceStatus.TERMINAL) { settled = true; break }
    }
    if (!settled) settled = resumeGrantedSteps(context).settled
    if (!settled && (tx.instance(instanceId)?.status ?: "") !in InstanceStatus.TERMINAL) {
        context.recordTrace(if (verb == "cancel-waiter") waiterStepOid else null, TraceState.OPERATOR, null, by)
        context.persist()
    }
    deps.wakeStored.set(true)
    val reg = tx.envResources()
    val entry = EnvRegistryLogEntry(deps.now(), verb, "$instanceId:$key", actor, "${row.runtimeLabel}: $summary", listOf(instanceId))
    tx.saveEnvResources(reg.copy(log = (reg.log + entry).takeLast(REGISTRY_LOG_RETAIN)))
    return ResourceVerbResult(summary, listOf(instanceId))
}
