package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.ResourceCommand
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import java.util.logging.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// Port of the environment tier: core/env-scope.ts (tier routing), core/env-resource-bridge.ts
// (registry snapshot <-> manager, write-back diff), the registry half of
// mission-control-db/src/runtime/wc-resources.ts, and the env-tier parts of core/context.ts
// (openContext hydration + revoked-hold diff, persist() write-back, applyForeignReleases,
// capture/releaseEnvReservations, settleEnvTierAtTerminal).
//
// Standalone collapse (design §5.2, E.2.9): the "work center registry" is the store's ONE
// device-wide [EnvResourceRegistry] document, read and written inside the unit of work's own
// store transaction (the store serializes transactions, which is the "one fixed global order"
// E.2.9 asks for). A resource's identity is (environment oid, name), keyed `<envOid>:<name>`;
// wherever the reference uses an environment resource's bare `name` (manager key, waiter/holder
// rows, `envHolds[].name`), Solo uses that key. No NOTIFY: a granted waiter's instance keeps its
// READY row, so the next worker pass claims it.

private val envLog = Logger.getLogger("com.trajectorypro.solo.engine.core.EnvResources")

/** A hold in `engine_state.envHolds` / `envHoldsRevoked` (reference `HolderRow`). [name] is the registry key. */
internal data class EnvHold(val name: String, val stepOid: String, val amount: Int, val heldName: String?) {
    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "name" to JsonPrimitive(name), "stepOid" to JsonPrimitive(stepOid),
        "amount" to JsonPrimitive(amount), "heldName" to (heldName?.let { JsonPrimitive(it) } ?: JsonNull),
    ))

    companion object {
        private fun JsonElement?.s(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
        fun fromJson(e: JsonElement): EnvHold? {
            val o = e as? JsonObject ?: return null
            return EnvHold(
                o["name"].s() ?: return null, o["stepOid"].s() ?: "",
                (o["amount"] as? JsonPrimitive)?.let { it.intOrNull ?: it.content.toDoubleOrNull()?.toInt() } ?: 1,
                o["heldName"].s(),
            )
        }
        fun list(a: JsonArray): MutableList<EnvHold> = a.mapNotNull { fromJson(it) }.toMutableList()
        fun json(l: List<EnvHold>): JsonArray = JsonArray(l.map { it.toJson() })
    }
}

// ── env-scope.ts ──

/** env-scope.ts `EnvironmentScope`, plus the first declaring environment of each name (rule 2). */
internal class EnvironmentScope(val oids: Set<String>, val declaredNames: Set<String>, val declarerOf: Map<String, String>) {
    companion object { val EMPTY = EnvironmentScope(emptySet(), emptySet(), emptyMap()) }
}

/** env-scope.ts `collectEnvironmentScope`: root + every nested child, any depth. */
internal fun collectEnvironmentScope(spec: MasterWorkflowSpecification): EnvironmentScope {
    val oids = LinkedHashSet<String>()
    val names = LinkedHashSet<String>()
    val declarer = LinkedHashMap<String, String>()
    fun walk(s: MasterWorkflowSpecification) {
        for (env in s.environmentSpecifications ?: emptyList()) {
            oids.add(env.oid)
            for (r in env.resourcePropertySpecifications ?: emptyList()) {
                names.add(r.name)
                declarer.putIfAbsent(r.name, env.oid)
            }
        }
        for (c in s.childSpecs()) walk(c)
    }
    walk(spec)
    return EnvironmentScope(oids, names, declarer)
}

/** env-scope.ts `isEnvironmentCommand` (D.4.3 tier rule). */
internal fun isEnvironmentCommand(cmd: ResourceCommand, owningSpec: MasterWorkflowSpecification, scope: EnvironmentScope): Boolean {
    val sourceOid = cmd.resourceSourceOid ?: owningSpec.oid
    if (sourceOid in scope.oids) return true
    return cmd.resourceSourceType == "environment" && cmd.resourceName in scope.declaredNames
}

/**
 * The registry key of an environment command: `<envOid>:<name>`, the environment being the one
 * the command's `resource_source_oid` names (rule 1) or, for rule 2, the first environment of the
 * recipe that declares the name.
 */
internal fun envKeyOf(cmd: ResourceCommand, owningSpec: MasterWorkflowSpecification, scope: EnvironmentScope): String {
    val sourceOid = cmd.resourceSourceOid ?: owningSpec.oid
    val envOid = if (sourceOid in scope.oids) sourceOid else scope.declarerOf[cmd.resourceName] ?: sourceOid
    return "$envOid:${cmd.resourceName}"
}

/** context.ts `envResourceNames`: every environment key the recipe's STEP commands reference (the lock set). */
internal fun envResourceKeys(spec: MasterWorkflowSpecification, scope: EnvironmentScope): List<String> {
    val keys = LinkedHashSet<String>()
    fun walk(s: MasterWorkflowSpecification) {
        for (step in s.steps) for (cmd in step.resourceCommandSpecifications ?: emptyList()) {
            if (isEnvironmentCommand(cmd, s, scope)) keys.add(envKeyOf(cmd, s, scope))
        }
        for (c in s.childSpecs()) walk(c)
    }
    walk(spec)
    return keys.sorted()
}

// ── env-resource-bridge.ts ──

private const val SEP = "::"

internal fun envToken(instanceId: String, stepOid: String): String = "$instanceId$SEP$stepOid"

internal data class ParsedToken(val instanceId: String, val stepOid: String)

/** Splits on the FIRST separator only (a step oid may contain `::`, an instance id never does). */
internal fun parseEnvToken(token: String): ParsedToken {
    val at = token.indexOf(SEP)
    if (at < 0) return ParsedToken("", token)
    return ParsedToken(token.substring(0, at), token.substring(at + SEP.length))
}

internal fun envSweepTokens(instanceId: String, oids: Set<String>): Set<String> = oids.mapTo(LinkedHashSet()) { envToken(instanceId, it) }

/** wc-resources.ts `WcRegistrySnapshot`: the locked rows for the keys a transition may touch. */
internal data class EnvSnapshot(val resources: List<EnvResourceRow>, val waiters: List<EnvWaiterRow>)

/** wc-resources.ts `lockRegistry`: rows for [keys] in key order, their waiters in id (FIFO) order. */
internal fun lockSnapshot(reg: EnvResourceRegistry, keys: Collection<String>): EnvSnapshot {
    if (keys.isEmpty()) return EnvSnapshot(emptyList(), emptyList())
    val wanted = keys.toSet()
    val rows = reg.resources.values.filter { it.key in wanted }.sortedBy { it.key }
    if (rows.isEmpty()) return EnvSnapshot(emptyList(), emptyList())
    val have = rows.map { it.key }.toSet()
    return EnvSnapshot(rows, reg.waiters.filter { it.key in have }.sortedBy { it.id })
}

/** env-resource-bridge.ts `snapshotToSerialized` + `fromJSON`: the manager state for the environment tier. */
internal fun snapshotToManager(snap: EnvSnapshot): InMemoryResourceManager {
    val byKey = snap.waiters.groupBy { it.key }
    val states = ArrayList<ResState>()
    for (r in snap.resources) {
        val queued = (byKey[r.key] ?: emptyList()).filter { !it.granted }
        fun token(w: EnvWaiterRow) = envToken(w.instanceId, w.stepOid)
        val owner = r.envOid
        when (r.resourceType) {
            ResourceType.BINARY_EXCLUSIVE -> states.add(ResState.BinaryExclusive(owner, "environment", r.key, if (r.inUse > 0) 1 else 0, queued.map(::token).toMutableList()))
            ResourceType.BINARY_SHARED -> states.add(ResState.BinaryShared(owner, "environment", r.key, r.inUse, r.useLimit ?: 1, queued.map(::token).toMutableList()))
            ResourceType.COUNTABLE -> states.add(ResState.Countable(
                owner, "environment", r.key, r.inUse, r.useLimit ?: 1,
                queued.map { CountWaiter(token(it), it.amount ?: 1) }.toMutableList(),
            ))
            ResourceType.NAMED_POOL -> states.add(ResState.NamedPool(
                owner, "environment", r.key, ArrayList(r.availableNames), LinkedHashSet(r.poolNames), queued.map(::token).toMutableList(),
            ))
            ResourceType.SYNC -> states.add(ResState.Sync(
                owner, "environment", r.key,
                queued.filter { it.kind == "send" }.map { SendWaiter(token(it), it.payload ?: "") }.toMutableList(),
                queued.filter { it.kind == "receive" }.map(::token).toMutableList(),
                queued.filter { it.kind == "sync" }.map(::token).toMutableList(),
                // Spec 2026-11-27: a Synchronize waiter's partner count lives in its row's `amount` (null = 2).
                queued.filter { it.kind == "sync" && it.amount != null }.associateTo(LinkedHashMap()) { token(it) to it.amount!! },
            ))
            else -> Unit // unknown type: skipped, never thrown (a load already warned)
        }
    }
    val grants = ArrayList<GrantEntry>()
    val named = LinkedHashMap<String, String>()
    val sync = LinkedHashMap<String, String>()
    for (w in snap.waiters) {
        if (!w.granted) continue
        val token = envToken(w.instanceId, w.stepOid)
        grants.add(GrantEntry(token, w.key))
        w.grantedName?.let { named[token] = it }
        w.grantedPayload?.let { sync[token] = it }
    }
    return InMemoryResourceManager.of(states, grants, named, sync)
}

private fun indexKey(key: String, token: String) = "$key\u0000$token"

/** env-resource-bridge.ts `indexWaiters`: (key, token) -> waiter id, queued rows only. */
internal fun indexWaiters(snap: EnvSnapshot): Map<String, Long> {
    val index = LinkedHashMap<String, Long>()
    for (w in snap.waiters) if (!w.granted) index[indexKey(w.key, envToken(w.instanceId, w.stepOid))] = w.id
    return index
}

internal data class QueuedToken(val token: String, val kind: String, val amount: Int?, val payload: String?)

/** env-resource-bridge.ts `queuedTokens`: every token queued on [key], in the manager's order. */
internal fun queuedTokens(manager: InMemoryResourceManager, key: String): List<QueuedToken> = when (val r = manager.state(key)) {
    is ResState.BinaryExclusive -> r.queue.map { QueuedToken(it, "acquire", null, null) }
    is ResState.BinaryShared -> r.queue.map { QueuedToken(it, "acquire", null, null) }
    is ResState.NamedPool -> r.queue.map { QueuedToken(it, "acquire", null, null) }
    is ResState.Countable -> r.queue.map { QueuedToken(it.stepOid, "acquire", it.amount, null) }
    is ResState.Sync -> r.sendQueue.map { QueuedToken(it.stepOid, "send", null, it.data) } +
        r.receiveQueue.map { QueuedToken(it, "receive", null, null) } + r.pendingSync.map { QueuedToken(it, "sync", r.partners[it], null) }
    null -> emptyList()
}

/** env-resource-bridge.ts `allManagerTokens`: every queued token plus every parked grant's token. */
internal fun allManagerTokens(manager: InMemoryResourceManager): List<String> =
    manager.keys().flatMap { k -> queuedTokens(manager, k).map { it.token } } + manager.pendingGrants().map { it.stepOid }

internal data class EnvCounter(val key: String, val inUse: Int, val availableNames: List<String>)
internal data class EnvGrantWrite(val id: Long, val grantedName: String?, val grantedPayload: String?)
internal data class EnvInsertWaiter(val key: String, val stepOid: String, val kind: String, val amount: Int?, val payload: String?)

internal data class RegistryDiff(
    val counters: List<EnvCounter>,
    val deleteWaiterIds: List<Long>,
    val grantWaiters: List<EnvGrantWrite>,
    val insertWaiters: List<EnvInsertWaiter>,
    val holders: List<EnvHold>,
    val foreignGrantInstanceIds: List<String>,
)

private fun countersFor(manager: InMemoryResourceManager, key: String): EnvCounter? = when (val r = manager.state(key)) {
    null -> null
    is ResState.NamedPool -> EnvCounter(key, r.originalNames.size - r.available.size, r.available.toList())
    is ResState.Sync -> EnvCounter(key, 0, emptyList())
    is ResState.BinaryExclusive -> EnvCounter(key, r.inUse, emptyList())
    is ResState.BinaryShared -> EnvCounter(key, r.inUse, emptyList())
    is ResState.Countable -> EnvCounter(key, r.inUse, emptyList())
}

/** env-resource-bridge.ts `diffRegistry`: the writes that make the registry match the manager. */
internal fun diffRegistry(
    snap: EnvSnapshot, manager: InMemoryResourceManager, index: Map<String, Long>, instanceId: String, holds: List<EnvHold>,
): RegistryDiff {
    val counters = ArrayList<EnvCounter>()
    val inserts = ArrayList<EnvInsertWaiter>()
    val stillQueued = HashSet<String>()
    for (r in snap.resources) {
        countersFor(manager, r.key)?.let { counters.add(it) }
        for (q in queuedTokens(manager, r.key)) {
            val k = indexKey(r.key, q.token)
            if (index[k] != null) { stillQueued.add(k); continue }
            val (owner, stepOid) = parseEnvToken(q.token)
            if (owner != instanceId) {
                envLog.warning(
                    "instance $instanceId: write-back found a FOREIGN queued token \"${q.token}\" on resource \"${r.key}\" " +
                        "with no matching waiter row loaded in this hydration — skipping it rather than mis-attributing the row to this instance",
                )
                continue
            }
            inserts.add(EnvInsertWaiter(r.key, stepOid, q.kind, q.amount, q.payload))
        }
    }
    val parked = LinkedHashMap<String, GrantEntry>()
    for (g in manager.pendingGrants()) parked[indexKey(g.resourceKey, g.stepOid)] = g
    val named = manager.pendingNamedAssignments()
    val matched = manager.syncMatchedData()

    val deletes = ArrayList<Long>()
    val grants = ArrayList<EnvGrantWrite>()
    val foreign = ArrayList<String>()
    for ((k, id) in index) {
        if (k in stillQueued) continue
        val grant = parked[k]
        if (grant == null) { deletes.add(id); continue }
        val owner = parseEnvToken(grant.stepOid).instanceId
        if (owner == instanceId) { deletes.add(id); continue }
        grants.add(EnvGrantWrite(id, named[grant.stepOid], matched[grant.stepOid]))
        if (owner !in foreign) foreign.add(owner)
    }
    for (w in snap.waiters) {
        if (!w.granted || w.instanceId != instanceId) continue
        if (indexKey(w.key, envToken(w.instanceId, w.stepOid)) !in parked) deletes.add(w.id)
    }
    return RegistryDiff(counters, deletes, grants, inserts, holds, foreign)
}

// ── wc-resources.ts (registry document operations) ──

/** wc-resources.ts `readHolders`: this instance's holder rows, id order. */
internal fun readHolders(reg: EnvResourceRegistry, instanceId: String): List<EnvHold> =
    reg.holders.filter { it.instanceId == instanceId }.sortedBy { it.id }.map { EnvHold(it.key, it.stepOid, it.amount, it.heldName) }

/** wc-resources.ts `readResourceHolders`: every holder row on [key], id order. */
internal fun resourceHolders(reg: EnvResourceRegistry, key: String): List<EnvHolderRow> =
    reg.holders.filter { it.key == key }.sortedBy { it.id }

private fun applyCountersAndWaiters(
    reg: EnvResourceRegistry, counters: List<EnvCounter>, deleteIds: List<Long>, grants: List<EnvGrantWrite>,
): EnvResourceRegistry {
    val resources = LinkedHashMap(reg.resources)
    for (c in counters) resources[c.key]?.let { resources[c.key] = it.copy(inUse = c.inUse, availableNames = c.availableNames) }
    val del = deleteIds.toSet()
    val grantById = grants.associateBy { it.id }
    val waiters = reg.waiters.filter { it.id !in del }.map { w ->
        grantById[w.id]?.let { g -> w.copy(granted = true, grantedName = g.grantedName, grantedPayload = g.grantedPayload) } ?: w
    }
    return reg.copy(resources = resources, waiters = waiters)
}

/** wc-resources.ts `applyRegistryWrites`: counters, waiter deletes/grants/inserts, then this instance's holders replaced. */
internal fun applyRegistryWrites(reg: EnvResourceRegistry, instanceId: String, d: RegistryDiff, now: Long): EnvResourceRegistry {
    var r = applyCountersAndWaiters(reg, d.counters, d.deleteWaiterIds, d.grantWaiters)
    var nextWaiter = r.nextWaiterId
    val inserted = d.insertWaiters.map { i ->
        EnvWaiterRow(nextWaiter++, i.key, instanceId, i.stepOid, i.kind, i.amount, i.payload, enqueuedAt = now)
    }
    var nextHolder = r.nextHolderId
    val holders = r.holders.filter { it.instanceId != instanceId } +
        d.holders.map { h -> EnvHolderRow(nextHolder++, h.name, instanceId, h.stepOid, h.amount, h.heldName, now) }
    r = r.copy(waiters = r.waiters + inserted, nextWaiterId = nextWaiter, holders = holders, nextHolderId = nextHolder)
    return r
}

/** wc-resources.ts `applyOperatorRegistryWrites`. */
internal fun applyOperatorRegistryWrites(
    reg: EnvResourceRegistry, counters: List<EnvCounter>, deleteWaiterIds: List<Long>, grants: List<EnvGrantWrite>, deleteHolderIds: List<Long>,
): EnvResourceRegistry {
    val r = applyCountersAndWaiters(reg, counters, deleteWaiterIds, grants)
    val del = deleteHolderIds.toSet()
    return r.copy(holders = r.holders.filter { it.id !in del })
}

/** wc-resources.ts `releaseInstanceWaiters`: delete every waiter row of the instance; the keys they were on. */
internal fun releaseInstanceWaiters(reg: EnvResourceRegistry, instanceId: String): Pair<EnvResourceRegistry, List<String>> {
    val mine = reg.waiters.filter { it.instanceId == instanceId }
    return reg.copy(waiters = reg.waiters.filter { it.instanceId != instanceId }) to mine.map { it.key }.distinct()
}

internal data class ForeignRelease(val key: String, val resourceType: String, val amount: Int, val heldName: String?)

/** wc-resources.ts `consumeForeignHolders` (D.4.4 item 3): take a cross-workflow Release's units over from other instances' holder rows. */
internal fun consumeForeignHolders(reg: EnvResourceRegistry, instanceId: String, r: ForeignRelease): Pair<EnvResourceRegistry, List<String>> {
    val rows = resourceHolders(reg, r.key).filter { it.instanceId != instanceId }
    val deleteIds = HashSet<Long>()
    val updates = HashMap<Long, Int>()
    val affected = LinkedHashSet<String>()
    when (r.resourceType) {
        ResourceType.BINARY_EXCLUSIVE -> for (h in rows) { deleteIds.add(h.id); affected.add(h.instanceId) }
        ResourceType.NAMED_POOL -> if (r.heldName != null) {
            rows.firstOrNull { it.heldName == r.heldName }?.let { deleteIds.add(it.id); affected.add(it.instanceId) }
        }
        ResourceType.BINARY_SHARED, ResourceType.COUNTABLE -> {
            var left = if (r.resourceType == ResourceType.COUNTABLE) r.amount else 1
            for (h in rows) {
                if (left <= 0) break
                affected.add(h.instanceId)
                if (h.amount <= left) { deleteIds.add(h.id); left -= h.amount } else { updates[h.id] = h.amount - left; left = 0 }
            }
        }
        else -> Unit
    }
    val holders = reg.holders.filter { it.id !in deleteIds }.map { h -> updates[h.id]?.let { h.copy(amount = it) } ?: h }
    return reg.copy(holders = holders) to affected.toList()
}

// ── context.ts: hydration, write-back, terminal ──

/**
 * The resource managers of ONE unit of work, shared by reference between the root context and
 * every child view (reference `context.resources` / `context.root.envResources`).
 */
internal class ResourceRuntime {
    /** Workflow tier (one per instance, serialized into engine_state.resources). */
    var resources: InMemoryResourceManager? = null
    var envScope: EnvironmentScope = EnvironmentScope.EMPTY
    /** Environment tier hydrated from the registry; never written into engine_state. */
    var envResources: InMemoryResourceManager? = null
    var envSnapshot: EnvSnapshot? = null
    var envIndex: Map<String, Long>? = null
    var envKnownKeys: Set<String> = emptySet()
    /** The keys locked at hydration (re-read after each write-back). */
    var envLockKeys: List<String> = emptyList()
    /** The environment value properties this run sees (EnvValues.kt); null when its environments have none. */
    var sharedValues: SharedValues? = null
    /** transition.ts outcome 5: environment Releases by an instance that held none (applied at write-back). */
    val foreignReleases = ArrayList<ForeignRelease>()
}

/**
 * openContext's environment-tier half: hydrate the manager for the keys this recipe references,
 * then diff the persisted ledger (`envHolds`) against the live holder rows as a MULTISET on
 * (name, step, heldName, amount); what an operator or another workflow took away becomes a
 * revoked-hold marker (a partly-shrunk count-pool row yields a marker for the difference).
 */
internal fun hydrateEnvTier(ctx: WorkflowContext) {
    val res = ctx.res
    val keys = envResourceKeys(ctx.spec, res.envScope)
    if (keys.isEmpty()) return
    val reg = ctx.tx.envResources()
    val snap = lockSnapshot(reg, keys)
    res.envLockKeys = keys
    res.envSnapshot = snap
    res.envIndex = indexWaiters(snap)
    res.envKnownKeys = snap.resources.map { it.key }.toSet()
    res.envResources = snapshotToManager(snap)

    val persisted = EnvHold.list(ctx.state.envHolds)
    val live = readHolders(reg, ctx.id)
    val unmatched = live.toMutableList()
    val leftover = ArrayList<EnvHold>()
    for (p in persisted) {
        val i = unmatched.indexOfFirst { it == p }
        if (i >= 0) unmatched.removeAt(i) else leftover.add(p)
    }
    val newlyRevoked = ArrayList<EnvHold>()
    for (p in leftover) {
        val i = unmatched.indexOfFirst { it.name == p.name && it.stepOid == p.stepOid && it.heldName == p.heldName && it.amount < p.amount }
        if (i >= 0) {
            newlyRevoked.add(p.copy(amount = p.amount - unmatched[i].amount))
            unmatched.removeAt(i)
        } else {
            newlyRevoked.add(p)
        }
    }
    ctx.updateState {
        copy(
            envHoldsRevoked = JsonArray(envHoldsRevoked + newlyRevoked.map { it.toJson() }),
            envHolds = EnvHold.json(live),
        )
    }
}

/** persist()'s environment write-back (also run by the terminal settle). No-op when the tier was never hydrated. */
internal fun writeBackEnvTier(root: WorkflowContext) {
    val res = root.res
    val manager = res.envResources ?: return
    val snap = res.envSnapshot ?: return
    val index = res.envIndex ?: return
    val holds = EnvHold.list(root.state.envHolds)
    for (h in holds) {
        check(h.name in res.envKnownKeys) {
            "WorkflowContext ${root.id}: envHolds names resource \"${h.name}\", which was not locked in this hydration — known keys: [${res.envKnownKeys.joinToString(", ")}]"
        }
    }
    val diff = diffRegistry(snap, manager, index, root.id, holds)
    var reg = applyRegistryWrites(root.tx.envResources(), root.id, diff, root.now())
    reg = applyForeignReleases(root, reg)
    root.tx.saveEnvResources(reg)
    // Re-baseline so a second write-back in the same transaction is idempotent.
    val fresh = lockSnapshot(reg, res.envLockKeys)
    res.envSnapshot = fresh
    res.envIndex = indexWaiters(fresh)
}

/** context.ts `applyForeignReleases`: drain the queued cross-workflow releases into holder takeovers. */
private fun applyForeignReleases(root: WorkflowContext, start: EnvResourceRegistry): EnvResourceRegistry {
    val res = root.res
    if (res.foreignReleases.isEmpty()) return start
    val pending = res.foreignReleases.toList()
    res.foreignReleases.clear()
    var reg = start
    for (r in pending) {
        val row = res.envSnapshot?.resources?.firstOrNull { it.key == r.key }
        if (row == null || r.key !in res.envKnownKeys) {
            envLog.warning("instance ${root.id}: a Release of \"${r.key}\" by a workflow that held none of it could not be matched to a locked registry row — the counter changed, but no holder row was taken over")
            continue
        }
        reg = consumeForeignHolders(reg, root.id, r.copy(resourceType = row.resourceType)).first
    }
    return reg
}

/** context.ts `ownEnvTokens`: this instance's tokens, read from the live manager. */
internal fun ownEnvTokens(root: WorkflowContext): Set<String> {
    val manager = root.res.envResources ?: return emptySet()
    return allManagerTokens(manager).filterTo(LinkedHashSet()) { parseEnvToken(it).instanceId == root.id }
}

/** context.ts `captureEnvReservations`: MUST run before the cancel sweep for the same tokens. */
internal fun captureEnvReservations(root: WorkflowContext, ownTokens: Set<String>): List<EnvHold> {
    val manager = root.res.envResources ?: return emptyList()
    val live = manager.flushGranted(ownTokens)
    if (live.isEmpty()) return emptyList()
    val byToken = (root.res.envSnapshot?.waiters ?: emptyList())
        .filter { it.granted && it.instanceId == root.id }
        .associateBy { envToken(it.instanceId, it.stepOid) }
    val out = ArrayList<EnvHold>()
    for (g in live) {
        val w = byToken[g.stepOid]
        if (w == null) {
            envLog.warning("instance ${root.id}: a pending environment grant for resource \"${g.resourceKey}\" (token \"${g.stepOid}\") has no matching hydration-time waiter row — skipping the give-back for this one reservation")
            continue
        }
        out.add(EnvHold(w.key, w.stepOid, w.amount ?: 1, w.grantedName))
    }
    return out
}

/** context.ts `releaseEnvReservations`: run AFTER the cancel sweep. */
internal fun releaseEnvReservations(root: WorkflowContext, reservations: List<EnvHold>) {
    val manager = root.res.envResources ?: return
    for (r in reservations) manager.release(r.name, r.amount, r.heldName)
}

/** Capture, cancel, give back: the shape every mid-instance environment sweep takes. */
internal fun sweepEnvTokens(root: WorkflowContext, tokens: Set<String>) {
    val manager = root.res.envResources ?: return
    val reservations = captureEnvReservations(root, tokens)
    manager.cancelQueuedWaiters(tokens)
    releaseEnvReservations(root, reservations)
}

/**
 * context.ts `settleEnvTierAtTerminal` (D.4.4): holds survive the run; queue entries, unconsumed
 * grants (given back with one release each, cascading FIFO) and the instance's waiter rows go; the
 * grant pass re-runs on every other key a waiter was removed from; revoked markers are cleared.
 */
internal fun settleEnvTierAtTerminal(root: WorkflowContext) {
    val res = root.res
    val manager = res.envResources ?: return
    if (res.envSnapshot == null || res.envIndex == null) return

    val ownTokens = ownEnvTokens(root)
    val reservations = captureEnvReservations(root, ownTokens)
    val (afterWaiters, touched) = releaseInstanceWaiters(root.tx.envResources(), root.id)
    root.tx.saveEnvResources(afterWaiters)
    manager.cancelQueuedWaiters(ownTokens)

    val released = HashSet<String>()
    for (r in reservations) {
        if (!manager.hasResource(r.name)) {
            envLog.warning("instance ${root.id}: cannot give back an unconsumed grant on \"${r.name}\" — this hydration never modelled it; skipping")
            continue
        }
        manager.release(r.name, r.amount, r.heldName)
        released.add(r.name)
    }
    for (key in touched) {
        if (key in released) continue
        if (key !in res.envKnownKeys) {
            envLog.warning("instance ${root.id}: removed a waiter row for \"$key\", which this hydration never locked — no FIFO grant pass could be run for it here")
            continue
        }
        if (manager.hasResource(key)) manager.runGrantPass(key)
    }
    writeBackEnvTier(root)

    if (root.state.envHoldsRevoked.isNotEmpty()) {
        root.updateState { copy(envHoldsRevoked = JsonArray(emptyList())) }
        val row = root.instanceRow()
        root.tx.updateInstance(row.copy(engineState = JsonObject(row.engineState + ("envHoldsRevoked" to JsonArray(emptyList())))))
    }
}
