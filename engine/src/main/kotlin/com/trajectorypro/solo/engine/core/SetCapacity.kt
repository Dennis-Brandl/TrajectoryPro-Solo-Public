package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.StoreTx

// Port of MissionEngine/src/core/set-capacity.ts and mission-control-db/src/runtime/resource-capacity.ts (reference
// 435b2445, b512e2fa): the operator changes a resource's shares, count or names. One transaction: write the new
// capacity, hydrate a manager from the CHANGED row, run the grant pass the new room allows, write the handoffs. Holders
// are never touched: a lower count lets current holds finish, and a removed held name is retired (in neither list),
// so its later release discards it. A same-type re-import keeps what this sets (importEnvironment).

/** resource-capacity.ts `MAX_POOL_NAMES`. */
const val MAX_POOL_NAMES = 500

/** resource-capacity.ts `MAX_NAME_LENGTH` (dao/names.ts), for a pool's names; resource names on import allow 255. */
const val MAX_POOL_NAME_LENGTH = 200

/** The types whose capacity is a number: shares (binary shared) or a count (countable). */
private val CAPACITY_COUNTED = setOf(ResourceType.BINARY_SHARED, ResourceType.COUNTABLE)

/** What [setResourceCapacity] can change on a resource of [resourceType]: a number, names, or nothing. */
enum class CapacityKind { NUMBER, NAMES, NONE }

fun capacityKind(resourceType: String): CapacityKind = when (resourceType) {
    in CAPACITY_COUNTED -> CapacityKind.NUMBER
    ResourceType.NAMED_POOL -> CapacityKind.NAMES
    else -> CapacityKind.NONE
}

/** resource-capacity.ts `validUseLimit`: a whole number of at least 1 (Int already caps it at 2147483647). */
fun validUseLimit(n: Int): Boolean = n >= 1

/** resource-capacity.ts `checkPoolNames`: the trimmed roster, or the reason it is refused. */
fun checkPoolNames(names: List<String>): Result<List<String>> {
    fun no(m: String) = Result.failure<List<String>>(IllegalArgumentException(m))
    val list = names.map { it.trim() }
    if (list.isEmpty()) return no("a named resource needs at least one name")
    if (list.size > MAX_POOL_NAMES) return no("a named resource can have at most $MAX_POOL_NAMES names")
    if (list.any { it.isEmpty() }) return no("a name cannot be blank")
    list.firstOrNull { it.length > MAX_POOL_NAME_LENGTH }?.let { return no("\"${it.take(20)}…\" is longer than $MAX_POOL_NAME_LENGTH characters") }
    val seen = HashSet<String>()
    for (n in list) if (!seen.add(n)) return no("\"$n\" is listed twice")
    return Result.success(list)
}

/**
 * set-capacity.ts `setResourceCapacityTx`, inside ONE store transaction: [useLimit] for a binary shared or countable
 * resource, [names] for a named pool. Refusals (`RESOURCE_NOT_FOUND`, `NOT_SUPPORTED`, `VALIDATION`) write nothing.
 * Solo has one user, so the row keeps only the time ([com.trajectorypro.solo.engine.store.EnvResourceRow.capacitySetAt]);
 * [actor] goes to the registry log. The granted runs are woken by the write's settle, as for the other verbs.
 */
internal fun runSetCapacity(tx: StoreTx, now: Long, key: String, useLimit: Int?, names: List<String>?, actor: String?): ResourceVerbResult {
    val reg = tx.envResources()
    val snap = lockSnapshot(reg, listOf(key))
    val row = snap.resources.firstOrNull() ?: throw ResourceVerbException("RESOURCE_NOT_FOUND", "no resource \"$key\" in the registry")
    val next = when (capacityKind(row.resourceType)) {
        CapacityKind.NUMBER -> {
            if (names != null || useLimit == null) throw ResourceVerbException("VALIDATION", "\"${row.name}\" takes a number, not names")
            if (!validUseLimit(useLimit)) throw ResourceVerbException("VALIDATION", "the number must be a whole number of at least 1")
            row.copy(useLimit = useLimit, capacitySetAt = now)
        }
        CapacityKind.NAMES -> {
            if (useLimit != null || names == null) throw ResourceVerbException("VALIDATION", "\"${row.name}\" takes names, not a number")
            val list = checkPoolNames(names).getOrElse { throw ResourceVerbException("VALIDATION", it.message ?: "bad names") }
            val free = freeNamesAfter(row.availableNames, row.poolNames, list, heldNames(reg, key))
            row.copy(poolNames = list, availableNames = free, capacitySetAt = now)
        }
        CapacityKind.NONE -> throw ResourceVerbException(
            "NOT_SUPPORTED", "\"${row.name}\" is a ${row.resourceType} resource, which has no count or names to change",
        )
    }
    // The changed row goes into the registry FIRST: applyCountersAndWaiters only updates rows that exist, and the grant
    // pass must see the new room, so a raised count or a new name goes to the head of the queue now.
    val changedReg = reg.copy(resources = reg.resources + (key to next))
    val changed = snap.copy(resources = listOf(next))
    val manager = snapshotToManager(changed)
    manager.runGrantPass(key)
    val d = diffRegistry(changed, manager, indexWaiters(changed), OPERATOR_INSTANCE_ID, emptyList())
    check(d.insertWaiters.isEmpty()) { "set-capacity on \"$key\" produced ${d.insertWaiters.size} waiter insert(s) — refusing to write" }
    val wake = d.foreignGrantInstanceIds.distinct()
    val what = if (next.resourceType == ResourceType.NAMED_POOL) "names [${next.poolNames.joinToString(", ")}]" else "limit ${next.useLimit}"
    val summary = "set-capacity \"$key\" to $what"
    var out = applyOperatorRegistryWrites(changedReg, d.counters, d.deleteWaiterIds, d.grantWaiters, emptyList())
    out = out.copy(log = (out.log + EnvRegistryLogEntry(now, "set-capacity", key, actor, summary, wake)).takeLast(REGISTRY_LOG_RETAIN))
    tx.saveEnvResources(out)
    return ResourceVerbResult(summary, wake)
}
