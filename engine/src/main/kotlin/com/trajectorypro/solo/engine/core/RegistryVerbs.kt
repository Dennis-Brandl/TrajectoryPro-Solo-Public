package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.EnvironmentSpecification
import com.trajectorypro.solo.engine.spec.ResourceProperty
import com.trajectorypro.solo.engine.store.EnvDefinition
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvValueRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.store.TraceRow
import com.trajectorypro.solo.engine.store.workflowEnvKey

// Port of core/registry-verbs.ts (the operator verbs' pure core, D.4.5) and the work-center half
// of core/operator-verbs.ts (lock one resource, hydrate, apply, write back as the operator), plus
// the standalone registry ingest (design §5.2: the first import sets count and names, a same-type re-import keeps them and
// holds and waiters) adapted from mission-control-db's materializeEnvironmentRegistry.

/** registry-verbs.ts `OPERATOR_INSTANCE_ID`: every grant an operator verb causes is a handoff. */
internal const val OPERATOR_INSTANCE_ID = "00000000-0000-0000-0000-000000000000"

/**
 * Solo addition (no reference counterpart; the reference logs verbs in an unbounded table): the
 * registry document keeps only the newest [REGISTRY_LOG_RETAIN] [EnvResourceRegistry.log] entries,
 * oldest dropped first, so the one device-wide document cannot grow without bound.
 */
const val REGISTRY_LOG_RETAIN = 500

internal val RESOURCE_VERBS = listOf("release-holder", "release", "reset", "cancel-waiter", "clear-sync")

/** registry-verbs.ts `VerbError`: [code] is never part of the operator-facing message. */
class ResourceVerbException(val code: String, message: String) : RuntimeException(message)

/** One resource whose definition an import changed ([previous] and [incoming] in `describeDefinition` form). */
data class EnvDefinitionConflict(val key: String, val previous: String, val incoming: String, val message: String)

/** [MissionEngine.importEnvironmentDefinition]'s result: every warning (load problems and conflicts) and the conflicts themselves. */
data class EnvImportResult(val warnings: List<String>, val conflicts: List<EnvDefinitionConflict>)

/** A verb's outcome (the internal route's `{ok, summary, affectedInstanceIds}`). */
data class ResourceVerbResult(val summary: String, val affectedInstanceIds: List<String>)

internal data class ResourceVerbInput(
    val verb: String, val key: String, val holderId: Long? = null, val waiterId: Long? = null,
    val amount: Int? = null, val poolName: String? = null,
)

internal data class Touched(val instanceId: String, val stepOid: String, val detail: String)

internal data class ResourceVerbEffect(
    val deleteHolderIds: List<Long> = emptyList(),
    val extraDeleteWaiterIds: List<Long> = emptyList(),
    val affectedInstanceIds: List<String> = emptyList(),
    val touched: List<Touched> = emptyList(),
    val summary: String = "",
)

private val COUNTED = setOf(ResourceType.BINARY_EXCLUSIVE, ResourceType.BINARY_SHARED, ResourceType.COUNTABLE)
private fun units(w: EnvWaiterRow) = w.amount ?: 1

/** Capacity a resource's counter holds that no holder row or reserved grant explains: [units], and for a named pool the [names]. */
data class UntrackedCapacity(val units: Int, val names: List<String>)

/** [untrackedCapacity] of the registry row [key] (Commander's untracked release); nothing for an unknown key. */
fun EnvResourceRegistry.untrackedCapacity(key: String): UntrackedCapacity {
    val row = resources[key] ?: return UntrackedCapacity(0, emptyList())
    return untrackedCapacity(row, holders.filter { it.key == key }, waiters)
}

/** registry-verbs.ts `untrackedCapacity`: what the counter holds that no holder row or reserved grant explains. */
internal fun untrackedCapacity(row: EnvResourceRow, holders: List<EnvHolderRow>, waiters: List<EnvWaiterRow>): UntrackedCapacity {
    val granted = waiters.filter { it.key == row.key && it.granted }
    if (row.resourceType == ResourceType.NAMED_POOL) {
        val held = row.poolNames.filter { it !in row.availableNames }
        val tracked = (holders.map { it.heldName } + granted.map { it.grantedName }).toSet()
        val names = held.filter { it !in tracked }
        return UntrackedCapacity(names.size, names)
    }
    if (row.resourceType !in COUNTED) return UntrackedCapacity(0, emptyList())
    val ledger = holders.sumOf { it.amount } + granted.sumOf { units(it) }
    return UntrackedCapacity(maxOf(0, row.inUse - ledger), emptyList())
}

private fun releaseOne(manager: InMemoryResourceManager, row: EnvResourceRow, amount: Int, heldName: String?): Boolean = when (row.resourceType) {
    ResourceType.BINARY_EXCLUSIVE, ResourceType.BINARY_SHARED -> manager.release(row.key)
    ResourceType.COUNTABLE -> manager.release(row.key, amount)
    ResourceType.NAMED_POOL -> {
        if (heldName == null) throw ResourceVerbException("NOTHING_TO_RELEASE", "holder on named pool \"${row.key}\" has no held name to return")
        manager.release(row.key, null, heldName)
    }
    else -> throw ResourceVerbException("NOT_SUPPORTED", "\"${row.key}\" is a ${row.resourceType} resource — it has nothing to release")
}

private fun clearSyncEffect(manager: InMemoryResourceManager, row: EnvResourceRow, waiters: List<EnvWaiterRow>, verb: String): ResourceVerbEffect {
    val mine = waiters.filter { it.key == row.key }
    manager.cancelQueuedWaiters(mine.filter { it.granted }.mapTo(LinkedHashSet()) { envToken(it.instanceId, it.stepOid) })
    manager.resetResources(setOf(row.key))
    return ResourceVerbEffect(
        extraDeleteWaiterIds = mine.filter { it.granted }.map { it.id },
        affectedInstanceIds = mine.map { it.instanceId }.distinct(),
        touched = mine.map { Touched(it.instanceId, it.stepOid, "$verb \"${row.key}\" — ${it.kind} cancelled by an operator") },
        summary = "$verb \"${row.key}\" (${mine.size} waiter row(s) dropped)",
    )
}

/** registry-verbs.ts `applyResourceVerb`: mutate [manager] as the verb does and report the rows to delete. */
internal fun applyResourceVerb(
    manager: InMemoryResourceManager, row: EnvResourceRow, holders: List<EnvHolderRow>, waiters: List<EnvWaiterRow>, input: ResourceVerbInput,
): ResourceVerbEffect {
    if (input.verb !in RESOURCE_VERBS) throw ResourceVerbException("VALIDATION", "unknown verb \"${input.verb}\"")
    when (input.verb) {
        "release-holder" -> {
            val h = holders.firstOrNull { it.id == input.holderId }
                ?: throw ResourceVerbException("HOLDER_NOT_FOUND", "no holder ${input.holderId ?: "?"} on \"${row.key}\"")
            val released = releaseOne(manager, row, h.amount, h.heldName)
            val detail = "release-holder \"${row.key}\"${h.heldName?.let { " ($it)" } ?: ""} amount ${h.amount}"
            return ResourceVerbEffect(
                deleteHolderIds = listOf(h.id), affectedInstanceIds = listOf(h.instanceId),
                touched = listOf(Touched(h.instanceId, h.stepOid, detail)),
                summary = if (released) detail else "$detail — ledger row removed; the counter was already free (ledger mismatch)",
            )
        }
        "release" -> {
            val cap = untrackedCapacity(row, holders, waiters)
            if (row.resourceType == ResourceType.NAMED_POOL) {
                val pn = input.poolName ?: throw ResourceVerbException("VALIDATION", "poolName is required to release a name from \"${row.key}\"")
                if (pn !in cap.names) {
                    throw ResourceVerbException(
                        "NOTHING_TO_RELEASE",
                        "\"$pn\" on \"${row.key}\" is ${if (cap.names.isNotEmpty()) "tracked; untracked names: ${cap.names.joinToString(", ")}" else "not an untracked held name"}",
                    )
                }
                manager.release(row.key, null, pn)
                return ResourceVerbEffect(summary = "release untracked name \"$pn\" on \"${row.key}\"")
            }
            if (row.resourceType !in COUNTED) throw ResourceVerbException("NOT_SUPPORTED", "\"${row.key}\" is a ${row.resourceType} resource — use clear-sync")
            val amount = input.amount ?: 1
            if (amount < 1) throw ResourceVerbException("VALIDATION", "amount must be a positive integer")
            if (row.resourceType != ResourceType.COUNTABLE && amount != 1) throw ResourceVerbException("VALIDATION", "\"${row.key}\" releases one unit at a time")
            if (cap.units < amount) {
                throw ResourceVerbException(
                    "NOTHING_TO_RELEASE",
                    "\"${row.key}\" has only ${cap.units} unaccounted unit(s); every other unit is held by a runtime workflow or reserved by a grant — use release-holder",
                )
            }
            releaseOne(manager, row, amount, null)
            return ResourceVerbEffect(summary = "release $amount untracked unit(s) on \"${row.key}\"")
        }
        "reset" -> {
            if (row.resourceType !in ResourceType.KNOWN) {
                throw ResourceVerbException("NOT_SUPPORTED", "\"${row.key}\" is a ${row.resourceType} resource — the engine cannot model it, so there is no state to reset")
            }
            if (row.resourceType == ResourceType.SYNC) return clearSyncEffect(manager, row, waiters, "reset")
            val grantedRows = waiters.filter { it.key == row.key && it.granted }
            manager.cancelQueuedWaiters(grantedRows.mapTo(LinkedHashSet()) { envToken(it.instanceId, it.stepOid) })
            manager.resetResources(setOf(row.key))
            return ResourceVerbEffect(
                deleteHolderIds = holders.map { it.id },
                extraDeleteWaiterIds = grantedRows.map { it.id },
                affectedInstanceIds = (holders.map { it.instanceId } + grantedRows.map { it.instanceId }).distinct(),
                touched = holders.map { Touched(it.instanceId, it.stepOid, "reset \"${row.key}\" — hold dropped by an operator") } +
                    grantedRows.map { Touched(it.instanceId, it.stepOid, "reset \"${row.key}\" — unconsumed grant dropped by an operator") },
                summary = "reset \"${row.key}\" (${holders.size} holder row(s) dropped, ${grantedRows.size} unconsumed grant(s) dropped; queue preserved)",
            )
        }
        "clear-sync" -> {
            if (row.resourceType != ResourceType.SYNC) throw ResourceVerbException("NOT_A_SYNC_RESOURCE", "\"${row.key}\" is a ${row.resourceType} resource, not sync")
            return clearSyncEffect(manager, row, waiters, "clear-sync")
        }
        else -> { // cancel-waiter
            val w = waiters.firstOrNull { it.id == input.waiterId && it.key == row.key }
                ?: throw ResourceVerbException("WAITER_NOT_FOUND", "no waiter ${input.waiterId ?: "?"} on \"${row.key}\"")
            manager.cancelQueuedWaiters(setOf(envToken(w.instanceId, w.stepOid)))
            if (w.granted) {
                if (row.resourceType in COUNTED) releaseOne(manager, row, units(w), null) else manager.runGrantPass(row.key)
            } else {
                manager.runGrantPass(row.key)
            }
            val detail = "cancel-waiter \"${row.key}\" (${w.kind}${if (w.granted) ", granted" else ""}) — wait cancelled by an operator"
            return ResourceVerbEffect(
                extraDeleteWaiterIds = if (w.granted) listOf(w.id) else emptyList(), affectedInstanceIds = listOf(w.instanceId),
                touched = listOf(Touched(w.instanceId, w.stepOid, detail)), summary = detail,
            )
        }
    }
}

/**
 * operator-verbs.ts `workCenterResourceVerbTx` + `writeOperatorTraces`, inside ONE store
 * transaction (standalone: no lock-order hazard): hydrate the one resource, apply the verb, write
 * back as [OPERATOR_INSTANCE_ID], trace `OPERATOR` on every touched instance, and log the verb.
 */
internal fun runResourceVerb(tx: StoreTx, now: Long, input: ResourceVerbInput, actor: String?): ResourceVerbResult {
    val reg = tx.envResources()
    val snap = lockSnapshot(reg, listOf(input.key))
    val row = snap.resources.firstOrNull() ?: throw ResourceVerbException("RESOURCE_NOT_FOUND", "no resource \"${input.key}\" in the registry")
    val holders = resourceHolders(reg, input.key)
    val manager = snapshotToManager(snap)
    val effect = applyResourceVerb(manager, row, holders, snap.waiters, input)
    val d = diffRegistry(snap, manager, indexWaiters(snap), OPERATOR_INSTANCE_ID, emptyList())
    check(d.insertWaiters.isEmpty()) { "operator verb \"${input.verb}\" on \"${input.key}\" produced ${d.insertWaiters.size} waiter insert(s) — refusing to write" }
    val wake = (effect.affectedInstanceIds + d.foreignGrantInstanceIds).distinct()
    var next = applyOperatorRegistryWrites(reg, d.counters, d.deleteWaiterIds + effect.extraDeleteWaiterIds, d.grantWaiters, effect.deleteHolderIds)
    next = next.copy(log = (next.log + EnvRegistryLogEntry(now, input.verb, input.key, actor, effect.summary, wake)).takeLast(REGISTRY_LOG_RETAIN))
    tx.saveEnvResources(next)
    for (t in effect.touched) {
        if (tx.instance(t.instanceId) == null) continue
        val max = tx.trace(t.instanceId).maxOfOrNull { it.orderIndex } ?: 0
        tx.appendTrace(TraceRow(
            instanceId = t.instanceId, stepOid = t.stepOid, state = TraceState.OPERATOR, orderIndex = max + 1,
            error = "${t.detail} [by ${actor ?: "operator"}]", atMs = now,
        ))
    }
    return ResourceVerbResult(effect.summary, wake)
}

// ── ingest (design §5.2) ──

private const val MAX_NAME_LENGTH = 255

private fun declarationProblem(r: ResourceProperty): String? {
    if (r.name.length > MAX_NAME_LENGTH) return "name exceeds $MAX_NAME_LENGTH characters"
    if (r.resourceType !in ResourceType.KNOWN) return "unknown resource_type \"${r.resourceType}\""
    val limit = r.useLimit
    if (limit != null && (limit.isNaN() || limit.isInfinite() || limit != Math.floor(limit) || limit < 0 || limit > Int.MAX_VALUE)) {
        return "use_limit is not a non-negative integer"
    }
    return null
}

/** work-center-runtime.ts `nextAvailableNames`: surviving names keep their state, brand-new names join free. */
internal fun nextAvailableNames(currentlyAvailable: List<String>, oldRoster: List<String>, newRoster: List<String>): List<String> {
    val wasKnown = oldRoster.toSet()
    val stillFree = newRoster.filter { it in currentlyAvailable }
    val brandNew = newRoster.filter { it !in wasKnown }
    return stillFree + brandNew.filter { it !in stillFree }
}

/**
 * resource-capacity.ts `readHeldNames`: names of [key] that holder rows hold, plus names granted to waiters that
 * have not used them yet.
 */
internal fun heldNames(reg: EnvResourceRegistry, key: String): Set<String> =
    (resourceHolders(reg, key).mapNotNull { it.heldName } +
        reg.waiters.filter { it.key == key && it.granted }.mapNotNull { it.grantedName }).toSet()

/**
 * resource-capacity.ts `freeNamesAfter` (reference `b512e2fa`): [nextAvailableNames] without any [held] name. A held
 * name that was dropped and is now added back looks brand-new to [nextAvailableNames]; it must not be handed out twice.
 */
internal fun freeNamesAfter(currentlyAvailable: List<String>, oldRoster: List<String>, newRoster: List<String>, held: Set<String>): List<String> =
    nextAvailableNames(currentlyAvailable, oldRoster, newRoster).filter { it !in held }

/**
 * work-center-runtime.ts `describeDefinition`: "type, use_limit N, names [..], "description"". On the same type the
 * count and names are the device's own and never part of a conflict, so [withCapacity] leaves them out.
 */
private fun describeDefinition(type: String, useLimit: Int?, poolNames: List<String>, description: String?, withCapacity: Boolean = true): String {
    val parts = arrayListOf(type)
    if (withCapacity && useLimit != null) parts.add("use_limit $useLimit")
    if (withCapacity && poolNames.isNotEmpty()) parts.add("names [${poolNames.joinToString(", ")}]")
    if (!description.isNullOrEmpty()) parts.add("\"$description\"")
    return parts.joinToString(", ")
}

/**
 * Register / redefine [env]'s resources in the registry, keyed `<env.oid>:<name>`. A new row takes the imported
 * definition. An existing row keeps its counters, holders and waiters, and (reference `78c5cb9b`):
 * - same type: only the description follows the import. The count, shares and names stay as they are, so a change
 *   made on the device survives a re-import, and a different count or roster is not a conflict;
 * - a type change: the whole imported definition replaces the row (free names by [freeNamesAfter]) and
 *   [EnvResourceRow.capacitySetAt] clears.
 * A changed type or description is reported as an [EnvDefinitionConflict] (work-center-runtime.ts `conflictWarning`,
 * incoming always wins) and its text is also in [EnvImportResult.warnings]. [EnvDefinition] always stores the latest
 * imported spec, so the imported values stay readable.
 */
internal fun importEnvironment(tx: StoreTx, env: EnvironmentSpecification, now: Long): EnvImportResult {
    val warnings = ArrayList<String>()
    val conflicts = ArrayList<EnvDefinitionConflict>()
    var reg: EnvResourceRegistry = tx.envResources()
    val resources = LinkedHashMap(reg.resources)
    for (r in env.resourcePropertySpecifications ?: emptyList()) {
        val problem = declarationProblem(r)
        if (problem != null) { warnings.add("Resource \"${r.name}\" was not loaded: $problem."); continue }
        val key = "${env.oid}:${r.name}"
        val poolNames = if (r.resourceType == ResourceType.NAMED_POOL) r.names ?: emptyList() else emptyList()
        val limit = r.useLimit?.toInt()
        val existing = resources[key]
        if (existing == null) {
            resources[key] = EnvResourceRow(key, env.oid, r.name, r.resourceType, limit, poolNames, poolNames, 0, r.description)
            continue
        }
        val typed = existing.resourceType != r.resourceType
        if (typed || existing.description != r.description) {
            val previous = describeDefinition(existing.resourceType, existing.useLimit, existing.poolNames, existing.description, typed)
            val incoming = describeDefinition(r.resourceType, limit, poolNames, r.description, typed)
            val outcome = if (typed) {
                "The latest import now owns it; holds and waiters are kept. Its type changed, so its count, shares and " +
                    "names were reset to the values in the imported definition."
            } else {
                "The newer description is used; the count, shares and names on this device are kept, and so are holds and waiters."
            }
            val message = "Resource \"${r.name}\" of environment \"${env.oid}\" was declared as ($previous) and is now declared by " +
                "\"${env.localId}\" v${env.version} as ($incoming). $outcome"
            conflicts.add(EnvDefinitionConflict(key, previous, incoming, message))
            warnings.add(message)
        }
        resources[key] = if (!typed) {
            existing.copy(description = r.description)
        } else {
            existing.copy(
                resourceType = r.resourceType, useLimit = limit, poolNames = poolNames,
                availableNames = freeNamesAfter(existing.availableNames, existing.poolNames, poolNames, heldNames(reg, key)),
                description = r.description, capacitySetAt = null,
            )
        }
    }
    val def = EnvDefinition(
        env.oid, env.localId, env.version, now, (env.resourcePropertySpecifications ?: emptyList()).map { it.raw },
        valueProperties = (env.valuePropertySpecifications ?: emptyList()).map { it.raw },
        actionProperties = (env.actionPropertySpecifications ?: emptyList()).map { it.raw },
        propertiesLoaded = true,
    )
    reg = reg.copy(resources = resources, definitions = reg.definitions + (env.oid to def), values = seedValues(reg.values, env, warnings))
    tx.saveEnvResources(reg)
    return EnvImportResult(warnings, conflicts)
}

/** Longest value-property or entry name loaded (the limit resource names already have on Solo). */
const val MAX_VALUE_NAME_LENGTH = 255

/**
 * work-center-runtime.ts `materializeEnvironmentRegistry`, value-property part: an entry that has no row yet is
 * added with its loaded value; an existing row is left alone, so a load never resets a value a workflow or the
 * user changed. `Description` is seeded like any other entry, and a property without entries adds nothing. (The
 * reference's malformed-`entries` warnings have no counterpart: such a file does not decode on Solo.)
 */
private fun seedValues(current: List<EnvValueRow>, env: EnvironmentSpecification, warnings: MutableList<String>): List<EnvValueRow> {
    val out = ArrayList(current)
    val have = current.filter { it.envOid == env.oid }.mapTo(HashSet()) { it.propertyName to it.entryName }
    for (p in env.valuePropertySpecifications ?: emptyList()) {
        if (p.name.length > MAX_VALUE_NAME_LENGTH) {
            warnings.add("Value property was not loaded: name exceeds $MAX_VALUE_NAME_LENGTH characters.")
            continue
        }
        for (e in p.entries) {
            if (e.name.length > MAX_VALUE_NAME_LENGTH) {
                warnings.add("Value property \"${p.name}\" entry was not loaded: name exceeds $MAX_VALUE_NAME_LENGTH characters.")
                continue
            }
            if ((p.name to e.name) in have) continue
            if (e.value.length > MAX_STORED_VALUE_LENGTH) {
                warnings.add("Value property \"${p.name}\" entry \"${e.name}\" was not loaded: value exceeds $MAX_STORED_VALUE_LENGTH characters.")
                continue
            }
            have.add(p.name to e.name)
            out.add(EnvValueRow(env.oid, p.name, e.name, e.value))
        }
    }
    return out
}

/** [MissionEngine.recordWorkflowEnvironments]. */
internal fun recordWorkflowEnvs(tx: StoreTx, masterOid: String, version: String, state: String, envOids: List<String>) {
    val reg = tx.envResources()
    tx.saveEnvResources(reg.copy(workflowEnvs = reg.workflowEnvs + (workflowEnvKey(masterOid, version, state) to envOids.distinct())))
}
