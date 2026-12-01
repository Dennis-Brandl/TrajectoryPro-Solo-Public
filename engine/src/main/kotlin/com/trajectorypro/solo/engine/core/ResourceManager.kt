package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.ResourceCommand
import com.trajectorypro.solo.engine.spec.ResourceProperty
import java.text.Collator
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// Port of core/resources.ts: InMemoryResourceManager (verbatim FIFO and grant semantics, D.4.1),
// its JSON round trip (the reference's SerializedResources shape, persisted in
// engine_state.resources), runGrantPass, and the command helpers splitResourceCommands /
// sortActivationCommands.

internal data class AcquireResult(val granted: Boolean, val name: String? = null)
internal data class ReceiveResult(val available: Boolean, val data: String = "")
internal data class GrantEntry(val stepOid: String, val resourceKey: String)
internal data class CountWaiter(val stepOid: String, val amount: Int)
internal data class SendWaiter(val stepOid: String, val data: String)

internal object ResourceType {
    const val BINARY_EXCLUSIVE = "binary exclusive use"
    const val BINARY_SHARED = "binary shared use with pool limits"
    const val COUNTABLE = "countable use with pool limits"
    const val NAMED_POOL = "named pool"
    const val SYNC = "sync"
    val KNOWN = setOf(BINARY_EXCLUSIVE, BINARY_SHARED, COUNTABLE, NAMED_POOL, SYNC)
}

/** One resource's live state (resources.ts `ResourceState`). */
internal sealed class ResState(val type: String, val ownerId: String, val scope: String, val resourceKey: String) {
    class BinaryExclusive(ownerId: String, scope: String, key: String, var inUse: Int = 0, var queue: MutableList<String> = ArrayList()) :
        ResState(ResourceType.BINARY_EXCLUSIVE, ownerId, scope, key)
    class BinaryShared(ownerId: String, scope: String, key: String, var inUse: Int = 0, val useLimit: Int, var queue: MutableList<String> = ArrayList()) :
        ResState(ResourceType.BINARY_SHARED, ownerId, scope, key)
    class Countable(ownerId: String, scope: String, key: String, var inUse: Int = 0, val useLimit: Int, var queue: MutableList<CountWaiter> = ArrayList()) :
        ResState(ResourceType.COUNTABLE, ownerId, scope, key)
    class NamedPool(
        ownerId: String, scope: String, key: String,
        var available: MutableList<String>, val originalNames: LinkedHashSet<String>, var queue: MutableList<String> = ArrayList(),
    ) : ResState(ResourceType.NAMED_POOL, ownerId, scope, key)
    class Sync(
        ownerId: String, scope: String, key: String,
        var sendQueue: MutableList<SendWaiter> = ArrayList(), var receiveQueue: MutableList<String> = ArrayList(),
        var pendingSync: MutableList<String> = ArrayList(),
        /** Spec 2026-11-27: each waiting Synchronize token's partner count (absent = 2). The group's count is the head waiter's. */
        var partners: MutableMap<String, Int> = LinkedHashMap(),
    ) : ResState(ResourceType.SYNC, ownerId, scope, key)
}

/**
 * resources.ts `InMemoryResourceManager`. Pools are pure state (counts or name lists): the
 * manager does NOT track who holds what. Fairness is strict FIFO (an acquire is granted at once
 * only if capacity allows AND the queue is empty). Grants a release makes are queued as
 * [GrantEntry]s and drained by [flushGranted]. Not thread-safe: one per unit of work.
 */
internal class InMemoryResourceManager {
    private val resources = LinkedHashMap<String, ResState>()
    private var pendingGrants = ArrayList<GrantEntry>()
    private val syncMatchedData = LinkedHashMap<String, String>()
    private val pendingNamedAssignments = LinkedHashMap<String, String>()

    fun registerResource(resourceKey: String, spec: ResourceProperty, ownerId: String, scope: String? = null) {
        if (resourceKey in resources) return
        val resolvedScope = scope ?: if (spec.scope == "environment") "environment" else "workflow"
        val limit = spec.useLimit?.toInt() ?: 1
        resources[resourceKey] = when (spec.resourceType) {
            ResourceType.BINARY_EXCLUSIVE -> ResState.BinaryExclusive(ownerId, resolvedScope, resourceKey)
            ResourceType.BINARY_SHARED -> ResState.BinaryShared(ownerId, resolvedScope, resourceKey, useLimit = limit)
            ResourceType.COUNTABLE -> ResState.Countable(ownerId, resolvedScope, resourceKey, useLimit = limit)
            ResourceType.NAMED_POOL -> {
                val names = spec.names ?: emptyList()
                ResState.NamedPool(ownerId, resolvedScope, resourceKey, ArrayList(names), LinkedHashSet(names))
            }
            ResourceType.SYNC -> ResState.Sync(ownerId, resolvedScope, resourceKey)
            else -> throw IllegalStateException("Unknown resource type: \"${spec.resourceType}\"")
        }
    }

    fun unregisterResources(ownerId: String) {
        resources.entries.removeIf { it.value.ownerId == ownerId }
    }

    fun hasResource(resourceKey: String): Boolean = resourceKey in resources

    /** The live state of [resourceKey] (registry verbs, bridge). */
    fun state(resourceKey: String): ResState? = resources[resourceKey]
    fun keys(): List<String> = resources.keys.toList()

    /** `getSnapshot()[key].inUse` (mission-control-db `summarizeResource`): units currently held; 0 for sync. */
    fun inUseOf(resourceKey: String): Int = when (val r = resources[resourceKey]) {
        is ResState.BinaryExclusive -> r.inUse
        is ResState.BinaryShared -> r.inUse
        is ResState.Countable -> r.inUse
        is ResState.NamedPool -> r.originalNames.size - r.available.size
        is ResState.Sync, null -> 0
    }
    fun pendingGrants(): List<GrantEntry> = pendingGrants.toList()
    fun pendingNamedAssignments(): Map<String, String> = LinkedHashMap(pendingNamedAssignments)
    fun syncMatchedData(): Map<String, String> = LinkedHashMap(syncMatchedData)

    private fun getResource(key: String): ResState =
        resources[key] ?: throw IllegalStateException("Resource \"$key\" is not registered")

    private fun addGrant(stepOid: String, resourceKey: String) { pendingGrants.add(GrantEntry(stepOid, resourceKey)) }

    // ── Acquire / Release dispatchers ──

    fun acquire(resourceKey: String, stepOid: String, amount: Int? = null): AcquireResult {
        return when (val r = getResource(resourceKey)) {
            is ResState.BinaryExclusive -> {
                if (r.inUse == 0 && r.queue.isEmpty()) { r.inUse = 1; AcquireResult(true) }
                else { r.queue.add(stepOid); AcquireResult(false) }
            }
            is ResState.BinaryShared -> {
                if (r.inUse < r.useLimit && r.queue.isEmpty()) { r.inUse++; AcquireResult(true) }
                else { r.queue.add(stepOid); AcquireResult(false) }
            }
            is ResState.Countable -> acquireAmount(resourceKey, stepOid, amount ?: 1)
            is ResState.NamedPool -> acquireNamed(resourceKey, stepOid)
            else -> throw IllegalStateException("acquire() not supported for resource type \"${r.type}\"")
        }
    }

    fun release(resourceKey: String, amount: Int? = null, name: String? = null): Boolean {
        return when (val r = getResource(resourceKey)) {
            is ResState.BinaryExclusive -> {
                if (r.inUse == 0) return false
                r.inUse = 0
                tryGrantBinaryExclusive(r)
                true
            }
            is ResState.BinaryShared -> {
                if (r.inUse == 0) return false
                r.inUse--
                tryGrantBinaryShared(r)
                true
            }
            is ResState.Countable -> { releaseAmount(resourceKey, amount ?: 1); true }
            is ResState.NamedPool -> if (name == null) false else releaseNamed(resourceKey, name)
            else -> false
        }
    }

    private fun tryGrantBinaryExclusive(r: ResState.BinaryExclusive) {
        if (r.inUse == 0 && r.queue.isNotEmpty()) {
            val next = r.queue.removeAt(0)
            r.inUse = 1
            addGrant(next, r.resourceKey)
        }
    }

    private fun tryGrantBinaryShared(r: ResState.BinaryShared) {
        while (r.inUse < r.useLimit && r.queue.isNotEmpty()) {
            val next = r.queue.removeAt(0)
            r.inUse++
            addGrant(next, r.resourceKey)
        }
    }

    // ── Countable ──

    fun acquireAmount(resourceKey: String, stepOid: String, amount: Int): AcquireResult {
        val r = getResource(resourceKey) as? ResState.Countable
            ?: throw IllegalStateException("acquireAmount() not supported for \"${getResource(resourceKey).type}\"")
        if (r.inUse + amount <= r.useLimit && r.queue.isEmpty()) {
            r.inUse += amount
            return AcquireResult(true)
        }
        r.queue.add(CountWaiter(stepOid, amount))
        return AcquireResult(false)
    }

    fun releaseAmount(resourceKey: String, amount: Int) {
        val r = getResource(resourceKey) as? ResState.Countable
            ?: throw IllegalStateException("releaseAmount() not supported for \"${getResource(resourceKey).type}\"")
        r.inUse = maxOf(0, r.inUse - amount)
        tryGrantCountable(r)
    }

    private fun tryGrantCountable(r: ResState.Countable) {
        while (r.queue.isNotEmpty()) {
            val head = r.queue[0]
            if (r.inUse + head.amount <= r.useLimit) {
                r.queue.removeAt(0)
                r.inUse += head.amount
                addGrant(head.stepOid, r.resourceKey)
            } else {
                break // strict FIFO — don't skip a too-large request
            }
        }
    }

    // ── Named Pool ──

    fun acquireNamed(resourceKey: String, stepOid: String): AcquireResult {
        val r = getResource(resourceKey) as? ResState.NamedPool
            ?: throw IllegalStateException("acquireNamed() not supported for \"${getResource(resourceKey).type}\"")
        if (r.available.isNotEmpty() && r.queue.isEmpty()) return AcquireResult(true, r.available.removeAt(0))
        r.queue.add(stepOid)
        return AcquireResult(false)
    }

    fun releaseNamed(resourceKey: String, name: String): Boolean {
        val r = getResource(resourceKey) as? ResState.NamedPool ?: return false
        if (name !in r.originalNames) return false
        if (name in r.available) return false
        r.available.add(name)
        tryGrantNamed(r)
        return true
    }

    private fun tryGrantNamed(r: ResState.NamedPool) {
        while (r.available.isNotEmpty() && r.queue.isNotEmpty()) {
            val stepOid = r.queue.removeAt(0)
            val name = r.available.removeAt(0)
            pendingNamedAssignments[stepOid] = name
            addGrant(stepOid, r.resourceKey)
        }
    }

    fun consumePendingNamedAssignment(stepOid: String): String? = pendingNamedAssignments.remove(stepOid)

    // ── Sync ──

    fun send(resourceKey: String, stepOid: String, data: String): Boolean {
        val r = getResource(resourceKey) as? ResState.Sync
            ?: throw IllegalStateException("send() not supported for \"${getResource(resourceKey).type}\"")
        if (r.receiveQueue.isNotEmpty()) {
            val receiver = r.receiveQueue.removeAt(0)
            addGrant(stepOid, r.resourceKey)
            addGrant(receiver, r.resourceKey)
            syncMatchedData[receiver] = data
            return true
        }
        r.sendQueue.add(SendWaiter(stepOid, data))
        return false
    }

    fun receive(resourceKey: String, stepOid: String): ReceiveResult {
        val r = getResource(resourceKey) as? ResState.Sync
            ?: throw IllegalStateException("receive() not supported for \"${getResource(resourceKey).type}\"")
        if (r.sendQueue.isNotEmpty()) {
            val sender = r.sendQueue.removeAt(0)
            addGrant(sender.stepOid, r.resourceKey)
            return ReceiveResult(true, sender.data)
        }
        r.receiveQueue.add(stepOid)
        return ReceiveResult(false)
    }

    /**
     * Spec 2026-11-27: waits until the group (the head waiter's partner count, default 2) is full, then grants all of
     * it, in arrival order. The caller checks the count matches the group first ([syncGroupPartners]); the next
     * arrival after a release opens a new group.
     */
    fun synchronize(resourceKey: String, stepOid: String, partners: Int = 2): Boolean {
        val r = getResource(resourceKey) as? ResState.Sync
            ?: throw IllegalStateException("synchronize() not supported for \"${getResource(resourceKey).type}\"")
        r.pendingSync.add(stepOid)
        r.partners[stepOid] = partners
        val groupN = r.partners[r.pendingSync[0]] ?: 2
        if (r.pendingSync.size >= groupN) {
            repeat(groupN) {
                val token = r.pendingSync.removeAt(0)
                r.partners.remove(token)
                addGrant(token, r.resourceKey)
            }
            return true
        }
        return false
    }

    /** The partner count of the group now waiting on a sync resource, or null when nobody waits. */
    fun syncGroupPartners(resourceKey: String): Int? {
        val r = getResource(resourceKey) as? ResState.Sync
            ?: throw IllegalStateException("syncGroupPartners() not supported for \"${getResource(resourceKey).type}\"")
        if (r.pendingSync.isEmpty()) return null
        return r.partners[r.pendingSync[0]] ?: 2
    }

    fun getSyncData(stepOid: String): String? = syncMatchedData[stepOid]
    fun clearSyncData(stepOid: String) { syncMatchedData.remove(stepOid) }

    fun flushGranted(knownStepOids: Set<String>? = null): List<GrantEntry> {
        if (knownStepOids == null) {
            val result = pendingGrants.toList()
            pendingGrants = ArrayList()
            return result
        }
        val (taken, remaining) = pendingGrants.partition { it.stepOid in knownStepOids }
        pendingGrants = ArrayList(remaining)
        return taken
    }

    /** Cancel queued waiters whose token is in [stepOids]; pool state is NOT modified. */
    fun cancelQueuedWaiters(stepOids: Set<String>) {
        for (state in resources.values) {
            when (state) {
                is ResState.BinaryExclusive -> state.queue = state.queue.filter { it !in stepOids }.toMutableList()
                is ResState.BinaryShared -> state.queue = state.queue.filter { it !in stepOids }.toMutableList()
                is ResState.NamedPool -> state.queue = state.queue.filter { it !in stepOids }.toMutableList()
                is ResState.Countable -> state.queue = state.queue.filter { it.stepOid !in stepOids }.toMutableList()
                is ResState.Sync -> {
                    state.sendQueue = state.sendQueue.filter { it.stepOid !in stepOids }.toMutableList()
                    state.receiveQueue = state.receiveQueue.filter { it !in stepOids }.toMutableList()
                    state.pendingSync = state.pendingSync.filter { it !in stepOids }.toMutableList()
                    for (s in stepOids) state.partners.remove(s)
                }
            }
        }
        pendingGrants = ArrayList(pendingGrants.filter { it.stepOid !in stepOids })
        for ((stepOid, name) in pendingNamedAssignments.entries.toList()) {
            if (stepOid !in stepOids) continue
            pendingNamedAssignments.remove(stepOid)
            for (state in resources.values) {
                if (state is ResState.NamedPool && name in state.originalNames && name !in state.available) {
                    state.available.add(name)
                    break
                }
            }
        }
    }

    /** Re-run the FIFO grant pass for ONE resource without releasing anything (not in the reference manager). */
    fun runGrantPass(resourceKey: String) {
        when (val r = resources[resourceKey] ?: return) {
            is ResState.BinaryExclusive -> tryGrantBinaryExclusive(r)
            is ResState.BinaryShared -> tryGrantBinaryShared(r)
            is ResState.Countable -> tryGrantCountable(r)
            is ResState.NamedPool -> tryGrantNamed(r)
            is ResState.Sync -> Unit
        }
    }

    /** Reset each named resource to its registered initial state; the queue is preserved and granted from. */
    fun resetResources(resourceKeys: Set<String>): List<String> {
        val reset = ArrayList<String>()
        for (key in resourceKeys) {
            when (val state = resources[key] ?: continue) {
                is ResState.BinaryExclusive -> { if (state.inUse > 0) reset.add(key); state.inUse = 0; tryGrantBinaryExclusive(state) }
                is ResState.BinaryShared -> { if (state.inUse > 0) reset.add(key); state.inUse = 0; tryGrantBinaryShared(state) }
                is ResState.Countable -> { if (state.inUse > 0) reset.add(key); state.inUse = 0; tryGrantCountable(state) }
                is ResState.NamedPool -> {
                    if (state.available.size != state.originalNames.size) reset.add(key)
                    state.available = ArrayList(state.originalNames)
                    tryGrantNamed(state)
                }
                is ResState.Sync -> { state.sendQueue = ArrayList(); state.receiveQueue = ArrayList(); state.pendingSync = ArrayList(); state.partners = LinkedHashMap() }
            }
        }
        return reset
    }

    // ── Serialization (resources.ts toJSON / fromJSON; engine_state.resources) ──

    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "resources" to JsonArray(resources.map { (k, st) -> JsonArray(listOf(JsonPrimitive(k), stateToJson(st))) }),
        "pendingGrants" to JsonArray(pendingGrants.map { grantJson(it) }),
        "syncMatchedData" to pairs(syncMatchedData),
        "pendingNamedAssignments" to pairs(pendingNamedAssignments),
    ))

    companion object {
        private fun strs(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })
        private fun pairs(m: Map<String, String>) = JsonArray(m.map { (k, v) -> JsonArray(listOf(JsonPrimitive(k), JsonPrimitive(v))) })
        private fun grantJson(g: GrantEntry) = JsonObject(linkedMapOf("stepOid" to JsonPrimitive(g.stepOid), "resourceKey" to JsonPrimitive(g.resourceKey)))

        private fun stateToJson(st: ResState): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["type"] = JsonPrimitive(st.type)
            when (st) {
                is ResState.BinaryExclusive -> { m["inUse"] = JsonPrimitive(st.inUse); m["queue"] = strs(st.queue) }
                is ResState.BinaryShared -> { m["inUse"] = JsonPrimitive(st.inUse); m["useLimit"] = JsonPrimitive(st.useLimit); m["queue"] = strs(st.queue) }
                is ResState.Countable -> {
                    m["inUse"] = JsonPrimitive(st.inUse); m["useLimit"] = JsonPrimitive(st.useLimit)
                    m["queue"] = JsonArray(st.queue.map { JsonObject(linkedMapOf("stepOid" to JsonPrimitive(it.stepOid), "amount" to JsonPrimitive(it.amount))) })
                }
                is ResState.NamedPool -> {
                    m["available"] = strs(st.available); m["originalNames"] = strs(st.originalNames.toList()); m["queue"] = strs(st.queue)
                }
                is ResState.Sync -> {
                    m["sendQueue"] = JsonArray(st.sendQueue.map { JsonObject(linkedMapOf("stepOid" to JsonPrimitive(it.stepOid), "data" to JsonPrimitive(it.data))) })
                    m["receiveQueue"] = strs(st.receiveQueue); m["pendingSync"] = strs(st.pendingSync)
                    m["partners"] = JsonObject(st.partners.mapValues { JsonPrimitive(it.value) })
                }
            }
            m["ownerId"] = JsonPrimitive(st.ownerId)
            m["scope"] = JsonPrimitive(st.scope)
            m["resourceKey"] = JsonPrimitive(st.resourceKey)
            return JsonObject(m)
        }

        private fun JsonElement?.s(): String = (this as? JsonPrimitive)?.contentOrNull ?: ""
        private fun JsonElement?.i(): Int = (this as? JsonPrimitive)?.let { it.intOrNull ?: it.content.toDoubleOrNull()?.toInt() } ?: 0
        private fun JsonElement?.strList(): MutableList<String> =
            (this as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toMutableList() ?: ArrayList()

        private fun stateFromJson(o: JsonObject): ResState? {
            val owner = o["ownerId"].s(); val scope = o["scope"].s(); val key = o["resourceKey"].s()
            return when (o["type"].s()) {
                ResourceType.BINARY_EXCLUSIVE -> ResState.BinaryExclusive(owner, scope, key, o["inUse"].i(), o["queue"].strList())
                ResourceType.BINARY_SHARED -> ResState.BinaryShared(owner, scope, key, o["inUse"].i(), o["useLimit"].i(), o["queue"].strList())
                ResourceType.COUNTABLE -> ResState.Countable(
                    owner, scope, key, o["inUse"].i(), o["useLimit"].i(),
                    (o["queue"] as? JsonArray)?.mapNotNull { q -> (q as? JsonObject)?.let { CountWaiter(it["stepOid"].s(), it["amount"].i()) } }?.toMutableList() ?: ArrayList(),
                )
                ResourceType.NAMED_POOL -> ResState.NamedPool(owner, scope, key, o["available"].strList(), LinkedHashSet(o["originalNames"].strList()), o["queue"].strList())
                ResourceType.SYNC -> ResState.Sync(
                    owner, scope, key,
                    (o["sendQueue"] as? JsonArray)?.mapNotNull { q -> (q as? JsonObject)?.let { SendWaiter(it["stepOid"].s(), it["data"].s()) } }?.toMutableList() ?: ArrayList(),
                    o["receiveQueue"].strList(), o["pendingSync"].strList(),
                    // Absent in state saved before 2026-11-27: every waiter then pairs at 2.
                    (o["partners"] as? JsonObject)?.entries?.associateTo(LinkedHashMap()) { (k, v) -> k to v.i() } ?: LinkedHashMap(),
                )
                else -> null
            }
        }

        fun fromJson(json: JsonObject): InMemoryResourceManager {
            val mgr = InMemoryResourceManager()
            for (entry in json["resources"] as? JsonArray ?: JsonArray(emptyList())) {
                val pair = entry as? JsonArray ?: continue
                val key = pair.getOrNull(0).s()
                val st = (pair.getOrNull(1) as? JsonObject)?.let { stateFromJson(it) } ?: continue
                mgr.resources[key] = st
            }
            for (g in json["pendingGrants"] as? JsonArray ?: JsonArray(emptyList())) {
                val o = g as? JsonObject ?: continue
                mgr.pendingGrants.add(GrantEntry(o["stepOid"].s(), o["resourceKey"].s()))
            }
            fun readPairs(k: String, into: MutableMap<String, String>) {
                for (p in json[k] as? JsonArray ?: JsonArray(emptyList())) {
                    val a = p as? JsonArray ?: continue
                    into[a.getOrNull(0).s()] = a.getOrNull(1).s()
                }
            }
            readPairs("syncMatchedData", mgr.syncMatchedData)
            readPairs("pendingNamedAssignments", mgr.pendingNamedAssignments)
            return mgr
        }

        /** Build a manager from fully-formed states (the environment bridge's snapshotToSerialized). */
        internal fun of(
            states: List<ResState>, grants: List<GrantEntry>, named: Map<String, String>, sync: Map<String, String>,
        ): InMemoryResourceManager {
            val mgr = InMemoryResourceManager()
            for (s in states) mgr.resources[s.resourceKey] = s
            mgr.pendingGrants.addAll(grants)
            mgr.pendingNamedAssignments.putAll(named)
            mgr.syncMatchedData.putAll(sync)
            return mgr
        }
    }
}

// ── Resource command helpers (resources.ts splitResourceCommands / sortActivationCommands) ──

private val ACTIVATION_COMMANDS = setOf("Acquire", "Acquire Pool Amount", "Send", "Receive", "Synchronize")
private val SYNC_COMMANDS = setOf("Send", "Receive", "Synchronize")

/**
 * JavaScript `a.localeCompare(b)` in the reference container's `en-US` (C.4.10, D.4.1): ICU
 * collation, tertiary strength — NOT code-unit order.
 */
internal fun localeCompare(a: String, b: String): Int = COLLATOR.get().compare(a, b)

/** One en-US collator per thread (a Collator is not safe for concurrent use), cloned from one prototype. */
private val COLLATOR_PROTOTYPE: Collator = Collator.getInstance(Locale.US)
private val COLLATOR: ThreadLocal<Collator> = ThreadLocal.withInitial { COLLATOR_PROTOTYPE.clone() as Collator }

internal data class SplitCommands(val activation: List<ResourceCommand>, val completion: List<ResourceCommand>)

internal fun splitResourceCommands(commands: List<ResourceCommand>): SplitCommands {
    val (activation, completion) = commands.partition { it.commandType in ACTIVATION_COMMANDS }
    return SplitCommands(activation, completion)
}

/** Sync commands first, then by `resource_name` (stable sort, [localeCompare]). */
internal fun sortActivationCommands(commands: List<ResourceCommand>): List<ResourceCommand> =
    commands.sortedWith { a, b ->
        val aSync = if (a.commandType in SYNC_COMMANDS) 0 else 1
        val bSync = if (b.commandType in SYNC_COMMANDS) 0 else 1
        if (aSync != bSync) aSync - bSync else localeCompare(a.resourceName, b.resourceName)
    }

/** Completion commands sorted by `resource_name` alone (transition.ts:415). */
internal fun sortCompletionCommands(commands: List<ResourceCommand>): List<ResourceCommand> =
    commands.sortedWith { a, b -> localeCompare(a.resourceName, b.resourceName) }
