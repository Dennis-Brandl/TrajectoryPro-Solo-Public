package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.ResourceCommand
import com.trajectorypro.solo.engine.spec.ResourceProperty
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.StepRow
import java.util.logging.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// Port of the resource half of core/transition.ts (C.4.10, D.4): tier routing
// (resolveResourceTier), counts from a property (amount_property, D.4.2), the activation
// attempt (tryActivateResources / attemptResourceCommands), the completion release with the
// environment tier's five-outcome revoked-hold guard (releaseResourceCompletionCommands),
// recordReleaseErrors, resumeGrantedSteps, failOperatorCancelledWaits, and the instance-wide
// sweeps (releaseAllInstanceResources); plus instance.ts's workflow-tier manager setup.
// Operator-cleanup inherited holds (spec 2026-11-06 U6) are honoured in attempt / release.

private val resLog = Logger.getLogger("com.trajectorypro.solo.engine.core.Resources")

/** transition.ts `buildResourceKey`: the workflow-tier manager key. */
internal fun buildResourceKey(cmd: ResourceCommand, ownerOid: String): String = "${cmd.resourceSourceOid ?: ownerOid}:${cmd.resourceName}"

private fun ResourceCommand.amountInt(): Int? = amount?.toInt()

/** The command as JSON (its source object when it was decoded from a spec). */
internal fun commandJson(cmd: ResourceCommand): JsonObject =
    if (cmd.raw.isNotEmpty()) cmd.raw else SpecJson.json.encodeToJsonElement(ResourceCommand.serializer(), cmd) as JsonObject

internal fun commandFromJson(e: JsonElement): ResourceCommand? {
    val o = e as? JsonObject ?: return null
    return runCatching { SpecJson.json.decodeFromJsonElement(ResourceCommand.serializer(), o) }.getOrNull()?.also { it.raw = o }
}

// ── counts from a property (D.4.2) ──

/** The command's property key, or null when it uses a literal `amount` (only the two pool commands read it). */
private fun amountPropertyOf(cmd: ResourceCommand): String? {
    if (cmd.commandType != "Acquire Pool Amount" && cmd.commandType != "Release Pool Amount") return null
    val key = cmd.amountProperty
    return if (key != null && key.isNotBlank()) key else null
}

/** Key of one command inside `resolvedAmounts[stepOid]`. */
private fun amountCommandKey(cmd: ResourceCommand): String =
    cmd.oid ?: "${cmd.commandType}|${cmd.resourceSourceOid ?: ""}|${cmd.resourceName}|${cmd.amountProperty ?: ""}"

private val COUNT = Regex("^\\d+$")

/** transition.ts `parseCount`: a decimal whole number of at least 1 (≤ 2^53−1), else null. */
internal fun parseCount(raw: String): Int? {
    val t = JsValues.trim(raw)
    if (!COUNT.matches(t)) return null
    val n = t.toBigInteger()
    if (n < java.math.BigInteger.ONE || n > java.math.BigInteger.valueOf(9_007_199_254_740_991L)) return null
    return if (n > java.math.BigInteger.valueOf(Int.MAX_VALUE.toLong())) Int.MAX_VALUE else n.toInt()
}

private fun badCountMessage(verb: String, cmd: ResourceCommand, key: String, raw: String) =
    "$verb of \"${cmd.resourceName}\" could not use \"$raw\" from $key as a count: it must be a whole number of at least 1"

/** transition.ts `acquireAmountOf`: frozen count for a property-sourced Acquire Pool Amount, else the literal. */
private fun acquireAmountOf(ctx: WorkflowContext, stepOid: String, cmd: ResourceCommand): Int? {
    val key = amountPropertyOf(cmd)
    if (key == null || cmd.commandType != "Acquire Pool Amount") return cmd.amountInt()
    val frozen = ((ctx.state.resolvedAmounts[stepOid] as? JsonObject)?.get(amountCommandKey(cmd)) as? JsonPrimitive)?.intOrNull
    if (frozen != null) return frozen
    return parseCount(ctx.props.resolveKey(key) ?: "") ?: cmd.amountInt() ?: 1
}

// ── sync partner counts (spec 2026-11-27, D.4.2b) ──

/** A property value as a partner count: a decimal whole number of at least 2, else null. */
private fun parsePartners(raw: String): Int? = parseCount(raw)?.takeIf { it >= 2 }

/** How many partners a Synchronize waits for (`partners_property` read now, else `partners`, else 2), or the error. */
private fun partnersOf(ctx: WorkflowContext, cmd: ResourceCommand): Pair<Int, String?> {
    val key = cmd.partnersProperty?.takeIf { JsValues.trim(it).isNotEmpty() } ?: return (cmd.partners?.toInt() ?: 2) to null
    val raw = ctx.props.resolveKey(key) ?: ""
    val n = parsePartners(raw) ?: return 0 to
        "Synchronize on \"${cmd.resourceName}\" could not use \"$raw\" from $key as a partner count: it must be a whole number of at least 2"
    return n to null
}

// ── tier routing ──

internal class ResourceTier(val mgr: InMemoryResourceManager?, val key: String, val token: String, val env: Boolean)

/** transition.ts `resolveResourceTier`: which manager / key / queue token a command uses. */
internal fun resolveResourceTier(ctx: WorkflowContext, stepOid: String, cmd: ResourceCommand): ResourceTier {
    val res = ctx.res
    if (isEnvironmentCommand(cmd, ctx.spec, res.envScope)) {
        val key = envKeyOf(cmd, ctx.spec, res.envScope)
        if (res.envResources == null || key !in res.envKnownKeys) {
            throw IllegalStateException(
                "step \"$stepOid\": environment resource \"${cmd.resourceName}\" is not registered on this device (\"$key\") — " +
                    "the environment specification likely needs to be re-imported",
            )
        }
        return ResourceTier(res.envResources, key, envToken(ctx.root.id, stepOid), env = true)
    }
    return ResourceTier(res.resources, buildResourceKey(cmd, ctx.spec.oid), stepOid, env = false)
}

// ── blockedOnResources records ──

internal class BlockedRecord(val blockedOnName: String, val blockedOnType: String, val remaining: List<ResourceCommand>, val completion: List<ResourceCommand>)

private fun blockedJson(stepOid: String, cmd: ResourceCommand, remaining: List<ResourceCommand>, completion: List<ResourceCommand>) =
    JsonObject(linkedMapOf(
        "stepOid" to JsonPrimitive(stepOid),
        "blockedOn" to JsonObject(linkedMapOf("resource_name" to JsonPrimitive(cmd.resourceName), "command_type" to JsonPrimitive(cmd.commandType))),
        "remainingCommands" to JsonArray(remaining.map(::commandJson)),
        "completionCommands" to JsonArray(completion.map(::commandJson)),
    ))

internal fun blockedRecord(ctx: WorkflowContext, stepOid: String): BlockedRecord? {
    val o = ctx.state.blockedOnResources[stepOid] as? JsonObject ?: return null
    val on = o["blockedOn"] as? JsonObject
    fun cmds(k: String) = (o[k] as? JsonArray)?.mapNotNull(::commandFromJson) ?: emptyList()
    fun s(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull ?: ""
    return BlockedRecord(s(on?.get("resource_name")), s(on?.get("command_type")), cmds("remainingCommands"), cmds("completionCommands"))
}

private fun dropBlocked(ctx: WorkflowContext, stepOid: String) =
    ctx.updateState { copy(blockedOnResources = blockedOnResources.without(stepOid), resolvedAmounts = resolvedAmounts.without(stepOid)) }

// ── activation ──

private fun appendEnvHold(ctx: WorkflowContext, hold: EnvHold) =
    ctx.root.updateState { copy(envHolds = JsonArray(envHolds + hold.toJson())) }

/**
 * transition.ts `attemptResourceCommands`: attempt [remaining] in order; true iff every one was
 * granted. On a block, (re-)record `blockedOnResources` from the blocking command onward.
 */
internal fun attemptResourceCommands(
    ctx: WorkflowContext, stepOid: String, remaining: List<ResourceCommand>, completion: List<ResourceCommand>,
    /** The step's Synchronize partner count, resolved by [tryActivateResources]. A resumed attempt never re-runs a
     *  Synchronize (it sorts first and is granted or still parked), so omits it. */
    syncPartners: Int? = null,
): Boolean {
    for ((i, cmd) in remaining.withIndex()) {
        val tier = resolveResourceTier(ctx, stepOid, cmd)
        val mgr = tier.mgr ?: throw IllegalStateException(
            "step \"$stepOid\" declares resource_command_specifications but no workflow-tier ResourceManager is registered for spec \"${ctx.spec.oid}\"",
        )
        // Spec 2026-11-06 U6: a cleanup step's Acquire on a unit the workflow already held when the
        // cleanup began is granted at once without asking the manager (no new hold either).
        if ((cmd.commandType == "Acquire" || cmd.commandType == "Acquire Pool Amount") &&
            useInheritedHold(ctx.root, stepOid, if (tier.env) envHoldKey(tier.key) else tier.key)
        ) continue
        var blocked = false
        var grantedName: String? = null
        when (cmd.commandType) {
            "Acquire" -> {
                val r = mgr.acquire(tier.key, tier.token, cmd.amountInt())
                if (!r.granted) blocked = true
                else {
                    if (r.name != null && cmd.target != null) ctx.props.set(cmd.target, r.name)
                    grantedName = r.name
                }
            }
            "Acquire Pool Amount" -> if (!mgr.acquire(tier.key, tier.token, acquireAmountOf(ctx, stepOid, cmd)).granted) blocked = true
            "Send" -> {
                val data = cmd.source?.let { ctx.props.resolveKey(it) } ?: ""
                if (!mgr.send(tier.key, tier.token, data)) blocked = true
            }
            "Receive" -> {
                val r = mgr.receive(tier.key, tier.token)
                if (!r.available) blocked = true else if (cmd.target != null) ctx.props.setSyncTarget(cmd.target, r.data)
            }
            "Synchronize" -> if (!mgr.synchronize(tier.key, tier.token, syncPartners ?: 2)) blocked = true
            else -> Unit // Release / Release Pool Amount are completion commands
        }
        if (blocked) {
            ctx.updateState { copy(blockedOnResources = blockedOnResources.with(stepOid, blockedJson(stepOid, cmd, remaining.drop(i + 1), completion))) }
            return false
        }
        if (tier.env && (cmd.commandType == "Acquire" || cmd.commandType == "Acquire Pool Amount")) {
            val amount = if (cmd.commandType == "Acquire Pool Amount") acquireAmountOf(ctx, stepOid, cmd) ?: 1 else 1
            appendEnvHold(ctx, EnvHold(tier.key, stepOid, amount, grantedName))
        }
    }
    dropBlocked(ctx, stepOid)
    return true
}

internal sealed interface ResourceAttempt {
    object Granted : ResourceAttempt
    object Blocked : ResourceAttempt
    data class BadCount(val error: String) : ResourceAttempt
}

/**
 * transition.ts `tryActivateResources`: a step's FRESH resource attempt. Clears any catch-time
 * release marker and frozen counts, resolves + checks every property-sourced Acquire count
 * BEFORE any command runs (a bad count touches no manager), freezes them, then attempts.
 */
internal fun tryActivateResources(ctx: WorkflowContext, stepOid: String, cmds: List<ResourceCommand>): ResourceAttempt {
    ctx.updateState { copy(releasedOnCatch = releasedOnCatch.without(stepOid), resolvedAmounts = resolvedAmounts.without(stepOid)) }
    val (activation, completion) = splitResourceCommands(cmds)
    val frozen = LinkedHashMap<String, JsonElement>()
    for (cmd in activation) {
        val key = amountPropertyOf(cmd) ?: continue
        if (cmd.commandType != "Acquire Pool Amount") continue
        val raw = ctx.props.resolveKey(key) ?: ""
        val n = parseCount(raw) ?: return ResourceAttempt.BadCount(badCountMessage("Acquire", cmd, key, raw))
        frozen[amountCommandKey(cmd)] = JsonPrimitive(n)
    }
    // Spec 2026-11-27: the Synchronize partner count (the validator allows one sync command per step). A bad count, or
    // one that differs from the group already waiting, fails the step before anything is attempted, so it never joins
    // (or disturbs) the waiting group.
    var syncPartners: Int? = null
    val syncCmd = activation.firstOrNull { it.commandType == "Synchronize" }
    if (syncCmd != null) {
        val (n, error) = partnersOf(ctx, syncCmd)
        if (error != null) return ResourceAttempt.BadCount(error)
        val tier = resolveResourceTier(ctx, stepOid, syncCmd)
        val groupN = tier.mgr?.syncGroupPartners(tier.key)
        if (groupN != null && groupN != n) {
            return ResourceAttempt.BadCount("Sync \"${syncCmd.resourceName}\" is waiting for $groupN partners; this step expects $n")
        }
        syncPartners = n
    }
    if (frozen.isNotEmpty()) ctx.updateState { copy(resolvedAmounts = resolvedAmounts.with(stepOid, JsonObject(frozen))) }
    return if (attemptResourceCommands(ctx, stepOid, sortActivationCommands(activation), completion, syncPartners)) ResourceAttempt.Granted else ResourceAttempt.Blocked
}

// ── completion release ──

private fun findExactEnvHold(holds: List<EnvHold>, name: String, stepOid: String, heldName: String?) =
    holds.indexOfFirst { it.name == name && it.stepOid == stepOid && (heldName == null || it.heldName == heldName) }

private fun findAnyEnvHold(holds: List<EnvHold>, name: String, heldName: String?) =
    holds.indexOfFirst { it.name == name && (heldName == null || it.heldName == heldName) }

private fun warnReleaseSkipped(instanceId: String, stepOid: String, name: String) =
    resLog.warning("instance $instanceId step $stepOid: Release \"$name\" skipped — its hold was released by an operator or another workflow")

private fun removeEnvHoldAt(holds: MutableList<EnvHold>, idx: Int, released: Boolean, releasedAmount: Int) {
    if (!released) return
    val remaining = holds[idx].amount - releasedAmount
    if (remaining <= 0) holds.removeAt(idx) else holds[idx] = holds[idx].copy(amount = remaining)
}

private fun absorbIntoMarker(revoked: MutableList<EnvHold>, name: String, stepOid: String, heldName: String?, excess: Int): Int {
    if (excess <= 0) return 0
    var i = findExactEnvHold(revoked, name, stepOid, heldName)
    if (i < 0) i = findAnyEnvHold(revoked, name, heldName)
    if (i < 0) return 0
    val absorbed = minOf(excess, revoked[i].amount)
    removeEnvHoldAt(revoked, i, true, absorbed)
    return absorbed
}

/**
 * transition.ts `releaseResourceCompletionCommands`: run a completing step's Release /
 * Release Pool Amount commands (sorted by name). Returns the bad-count messages (nothing was
 * released for those commands).
 */
internal fun releaseResourceCompletionCommands(ctx: WorkflowContext, stepOid: String, cmds: List<ResourceCommand>): List<String> {
    val errors = ArrayList<String>()
    for (cmd in sortCompletionCommands(splitResourceCommands(cmds).completion)) {
        if (cmd.commandType != "Release" && cmd.commandType != "Release Pool Amount") continue
        val tier = resolveResourceTier(ctx, stepOid, cmd)
        val mgr = tier.mgr ?: continue
        var amount = cmd.amountInt()
        val amountKey = amountPropertyOf(cmd)
        if (amountKey != null) {
            val raw = ctx.props.resolveKey(amountKey) ?: ""
            val n = parseCount(raw)
            if (n == null) { errors.add(badCountMessage("Release", cmd, amountKey, raw)); continue }
            amount = n
        }
        // Spec 2026-11-06 U6: the matching Acquire was satisfied by an inherited hold — nothing to
        // give back; a real Release during the cleanup gives the inherited hold back for good.
        val holdKey = if (tier.env) envHoldKey(tier.key) else tier.key
        if (releasesInheritedHold(ctx.root, stepOid, holdKey)) continue
        forgetInheritedHold(ctx.root, holdKey)
        val name = cmd.target?.let { ctx.props.get(it) }
        if (!tier.env) {
            mgr.release(tier.key, amount, name)
            continue
        }
        val root = ctx.root
        val holds = EnvHold.list(root.state.envHolds)
        val revoked = EnvHold.list(root.state.envHoldsRevoked)
        val releasedAmount = amount ?: 1
        fun save() = root.updateState { copy(envHolds = EnvHold.json(holds), envHoldsRevoked = EnvHold.json(revoked)) }

        val exactHold = findExactEnvHold(holds, tier.key, stepOid, name)
        if (exactHold >= 0) {
            val absorbed = absorbIntoMarker(revoked, tier.key, stepOid, name, releasedAmount - holds[exactHold].amount)
            if (absorbed > 0) warnReleaseSkipped(root.id, stepOid, tier.key)
            val released = mgr.release(tier.key, if (absorbed > 0) releasedAmount - absorbed else amount, name)
            removeEnvHoldAt(holds, exactHold, released, releasedAmount - absorbed)
            save(); continue
        }
        val exactRevoked = findExactEnvHold(revoked, tier.key, stepOid, name)
        if (exactRevoked >= 0) {
            removeEnvHoldAt(revoked, exactRevoked, true, releasedAmount)
            warnReleaseSkipped(root.id, stepOid, tier.key)
            save(); continue
        }
        val anyRevoked = findAnyEnvHold(revoked, tier.key, name)
        if (anyRevoked >= 0) {
            removeEnvHoldAt(revoked, anyRevoked, true, releasedAmount)
            warnReleaseSkipped(root.id, stepOid, tier.key)
            save(); continue
        }
        val anyHold = findAnyEnvHold(holds, tier.key, name)
        if (anyHold >= 0) {
            val absorbed = absorbIntoMarker(revoked, tier.key, stepOid, name, releasedAmount - holds[anyHold].amount)
            if (absorbed > 0) warnReleaseSkipped(root.id, stepOid, tier.key)
            val released = mgr.release(tier.key, if (absorbed > 0) releasedAmount - absorbed else amount, name)
            removeEnvHoldAt(holds, anyHold, released, releasedAmount - absorbed)
            save(); continue
        }
        // 5. This instance never held it: the reference model's unconditional (cross-workflow) release.
        if (mgr.release(tier.key, amount, name)) root.res.foreignReleases.add(ForeignRelease(tier.key, "", releasedAmount, name))
    }
    return errors
}

/** transition.ts `recordReleaseErrors`: one instance-level ERRORED trace row per bad release count. */
internal fun recordReleaseErrors(ctx: WorkflowContext, stepOid: String, errors: List<String>) {
    if (errors.isEmpty()) return
    val stepName = ctx.stepDef(stepOid)?.localId ?: stepOid
    for (message in errors) {
        resLog.warning("instance ${ctx.root.id} step $stepOid: $message — nothing was released")
        ctx.recordTrace(null, TraceState.ERRORED, null, "Step \"$stepName\": $message — nothing was released")
    }
}

// ── grants ──

internal data class ResumeResult(val settled: Boolean, val resumedAny: Boolean)

private class ResolvedGrant(val mgr: InMemoryResourceManager, val queueKey: String, val stepOid: String, val resourceKey: String, val env: Boolean)

/**
 * transition.ts `resumeGrantedSteps`: for each pending grant (workflow tier: all; environment
 * tier: this instance's own tokens) deliver sync data / a reserved name, continue the step's
 * remaining activation commands, and run it the rest of the way, cascading if it completes.
 */
internal fun resumeGrantedSteps(ctx: WorkflowContext): ResumeResult {
    val res = ctx.res
    val root = ctx.root
    val mgr = res.resources
    val envMgr = res.envResources
    val granted = ArrayList<ResolvedGrant>()
    mgr?.flushGranted()?.forEach { granted.add(ResolvedGrant(mgr, it.stepOid, it.stepOid, it.resourceKey, false)) }
    envMgr?.flushGranted(envSweepTokens(root.id, knownStepOids(root)))?.forEach {
        granted.add(ResolvedGrant(envMgr, it.stepOid, parseEnvToken(it.stepOid).stepOid, it.resourceKey, true))
    }
    val resumedAny = granted.isNotEmpty()

    for (grant in granted) {
        val pending = blockedRecord(ctx, grant.stepOid)
        if (pending == null) {
            if (grant.env) resLog.warning("instance ${root.id}: dropped an environment grant for resource \"${grant.resourceKey}\" (token \"${grant.queueKey}\") — no blockedOnResources record for step \"${grant.stepOid}\"")
            continue
        }
        val found = ctx.findStep(grant.stepOid)
        if (found == null) {
            if (grant.env) resLog.warning("instance ${root.id}: dropped an environment grant for resource \"${grant.resourceKey}\" (token \"${grant.queueKey}\") — step \"${grant.stepOid}\" not found anywhere in the spec tree")
            dropBlocked(ctx, grant.stepOid)
            continue
        }
        val (stepCtx, stepDef) = found
        val cmds = stepDef.resourceCommandSpecifications ?: emptyList()

        grant.mgr.getSyncData(grant.queueKey)?.let { data ->
            cmds.firstOrNull { it.commandType == "Receive" }?.target?.let { stepCtx.props.setSyncTarget(it, data) }
            grant.mgr.clearSyncData(grant.queueKey)
        }
        val assignedName = grant.mgr.consumePendingNamedAssignment(grant.queueKey)
        val acquireCmd = cmds.firstOrNull { c ->
            if (c.commandType != "Acquire" && c.commandType != "Acquire Pool Amount") return@firstOrNull false
            if (isEnvironmentCommand(c, stepCtx.spec, res.envScope) != grant.env) return@firstOrNull false
            if (grant.env) envKeyOf(c, stepCtx.spec, res.envScope) == grant.resourceKey else buildResourceKey(c, stepCtx.spec.oid) == grant.resourceKey
        }
        if (assignedName != null && acquireCmd?.target != null) stepCtx.props.set(acquireCmd.target, assignedName)
        if (grant.env && acquireCmd != null) {
            val amount = if (acquireCmd.commandType == "Acquire Pool Amount") acquireAmountOf(stepCtx, grant.stepOid, acquireCmd) ?: 1 else 1
            appendEnvHold(ctx, EnvHold(grant.resourceKey, grant.stepOid, amount, assignedName))
        }

        if (!attemptResourceCommands(stepCtx, grant.stepOid, pending.remaining, pending.completion)) {
            stepCtx.recordTrace(grant.stepOid, TraceState.WAITING)
            continue
        }
        val grantedRow = root.row(grant.stepOid)
        if (grantedRow == null) {
            if (grant.env) resLog.warning("instance ${root.id}: dropped an environment grant for resource \"${grant.resourceKey}\" (token \"${grant.queueKey}\") — no step_instance row for step \"${grant.stepOid}\"")
            continue
        }
        val result = runStepActivation(stepCtx, grantedRow, stepDef)
        if (result.settled) return ResumeResult(true, resumedAny)
        if (result.completed && drainCascade(stepCtx, listOf(grantedRow.stepOid))) return ResumeResult(true, resumedAny)
        settleIfComplete(root, grantedRow.nodeOid)
    }
    return ResumeResult(false, resumedAny)
}

/**
 * transition.ts `failOperatorCancelledWaits` (Phase 4a D12): a READY row blocked on an
 * environment resource whose token is in no queue and no pending grant had its wait cancelled by
 * an operator; fail it `ERROR` (TRY-catchable). Returns none | failed | settled.
 */
internal fun failOperatorCancelledWaits(ctx: WorkflowContext, readyRows: List<StepRow>): String {
    val envMgr = ctx.res.envResources ?: return "none"
    val live = allManagerTokens(envMgr).toSet()
    var failed = false
    for (row in readyRows) {
        val pending = blockedRecord(ctx, row.stepOid) ?: continue
        if (pending.blockedOnName.isEmpty() && pending.blockedOnType.isEmpty()) continue
        val (stepCtx, stepDef) = ctx.findStep(row.stepOid) ?: continue
        val cmd = stepDef.resourceCommandSpecifications?.firstOrNull {
            it.resourceName == pending.blockedOnName && it.commandType == pending.blockedOnType
        } ?: continue
        if (!isEnvironmentCommand(cmd, stepCtx.spec, ctx.res.envScope)) continue
        if (envKeyOf(cmd, stepCtx.spec, ctx.res.envScope) !in ctx.res.envKnownKeys) continue
        if (envToken(ctx.root.id, row.stepOid) in live) continue
        val settled = failStep(stepCtx, row, "ERROR", "Resource \"${pending.blockedOnName}\": wait cancelled by an operator")
        if (settled) return "settled"
        failed = true
        settleIfComplete(ctx.root, row.nodeOid)
    }
    return if (failed) "failed" else "none"
}

// ── sweeps ──

/** context.ts `knownStepOids`: this context's steps plus those of currently active children. */
internal fun knownStepOids(ctx: WorkflowContext): Set<String> = collectStepOidsUnder(ctx.spec, ctx.root.state.childActive)

/** context.ts `knownStepOidsUnder`. */
internal fun knownStepOidsUnder(root: WorkflowContext, specOid: String): Set<String> =
    findSpecByOid(root.spec, specOid)?.let { collectStepOidsUnder(it, root.state.childActive) } ?: emptySet()

private fun collectStepOidsUnder(spec: MasterWorkflowSpecification, childActive: JsonObject): Set<String> {
    val result = LinkedHashSet<String>()
    fun collect(s: MasterWorkflowSpecification) {
        for (step in s.steps) {
            result.add(step.oid)
            val childOid = (childActive[step.oid] as? JsonPrimitive)?.contentOrNull ?: continue
            findSpecByOid(s, childOid)?.let { collect(it) }
        }
    }
    collect(spec)
    return result
}

/** Cancel queued waiters (and give back unconsumed environment reservations) of [known] in both tiers. */
internal fun cancelWaitersOf(ctx: WorkflowContext, known: Set<String>, flushWorkflow: Boolean) {
    ctx.res.resources?.let { it.cancelQueuedWaiters(known); if (flushWorkflow) it.flushGranted(known) }
    if (ctx.res.envResources != null) sweepEnvTokens(ctx.root, envSweepTokens(ctx.root.id, known))
}

/** transition.ts `releaseAllInstanceResources` (ABANDON / RESTART). Held units stay held. */
internal fun releaseAllInstanceResources(ctx: WorkflowContext, known: Set<String> = knownStepOids(ctx)) =
    cancelWaitersOf(ctx, known, flushWorkflow = true)

// ── instance.ts: workflow-tier manager ──

/** instance.ts:83-106: create the workflow-tier manager when the recipe uses resources and register its own. */
internal fun initWorkflowResources(ctx: WorkflowContext) {
    val spec = ctx.spec
    val hasSpecs = !spec.resourcePropertySpecifications.isNullOrEmpty()
    val hasCmds = spec.steps.any { !it.resourceCommandSpecifications.isNullOrEmpty() }
    val childHasCmds = spec.childSpecs().any { c -> c.steps.any { !it.resourceCommandSpecifications.isNullOrEmpty() } }
    val hasEnv = spec.environmentSpecifications?.any { !it.resourcePropertySpecifications.isNullOrEmpty() } == true
    if (!(hasSpecs || hasCmds || childHasCmds || hasEnv)) return
    val mgr = InMemoryResourceManager()
    ctx.res.resources = mgr
    for (r: ResourceProperty in spec.resourcePropertySpecifications ?: emptyList()) {
        if (r.scope != "environment") mgr.registerResource("${spec.oid}:${r.name}", r, spec.oid, "workflow")
    }
}

/** The resource gate shared by materializeAndActivate and processReadyStep. */
internal fun stepHasResourceCommands(def: com.trajectorypro.solo.engine.spec.MasterWorkflowStep) =
    !def.resourceCommandSpecifications.isNullOrEmpty()
