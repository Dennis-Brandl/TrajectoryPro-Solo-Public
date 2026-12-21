package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.store.VALUE_BY_DEVICE
import com.trajectorypro.solo.engine.store.VALUE_BY_WORKFLOW
import com.trajectorypro.solo.engine.store.workflowEnvKey

// Environment value properties, live on the device (design 2026-12-20). Port of context.ts's shared tier
// (`loadSharedValueProperties` at open, shared by reference with every child view, `writeSharedValueProperties` at
// persist), with ONE deliberate deviation: the reference keys a value by property name within a work center and
// every run there sees it; Solo keys it by environment, and a run sees only the values of the environments its own
// workflow includes, the way environment resources are keyed `<envOid>:<name>`.

/** A run's shared tier and, for each `Property.Entry` in it, the environment that owns the row. */
internal class SharedValues(val tier: SharedPropertyTier, val owner: Map<String, String>)

/**
 * The environments [row]'s workflow includes, in order: those recorded when its version was loaded (inline ones and
 * those from the package's environment files), then the inline ones of its spec tree, without duplicates.
 */
internal fun includedEnvOids(reg: EnvResourceRegistry, row: InstanceRow, spec: MasterWorkflowSpecification): List<String> {
    val out = LinkedHashSet(reg.workflowEnvs[workflowEnvKey(row.masterOid, row.masterVersion, row.masterState)] ?: emptyList())
    out.addAll(collectEnvironmentScope(spec).oids)
    return out.toList()
}

/**
 * openContext's shared-value half. A property name two included environments both declare belongs, whole, to the
 * first of them; the other's entries under that name are not this run's. Nothing is attached when no included
 * environment has a value (the reference attaches nothing for an empty work center).
 */
internal fun hydrateSharedValues(ctx: WorkflowContext, row: InstanceRow) {
    val reg = ctx.tx.envResources()
    if (reg.values.isEmpty()) return
    val rows = ArrayList<SharedValueRow>()
    val owner = LinkedHashMap<String, String>()
    val propertyOwner = HashMap<String, String>()
    for (envOid in includedEnvOids(reg, row, ctx.spec)) {
        for (v in reg.values) {
            if (v.envOid != envOid) continue
            if (propertyOwner.getOrPut(v.propertyName) { envOid } != envOid) continue
            rows.add(SharedValueRow(v.propertyName, v.entryName, v.value))
            owner["${v.propertyName}.${v.entryName}"] = envOid
        }
    }
    if (rows.isEmpty()) return
    val shared = SharedValues(SharedPropertyTier.fromRows(rows), owner)
    ctx.res.sharedValues = shared
    ctx.props.attachShared(shared.tier)
}

/**
 * persist()'s shared-value flush (also run by the terminal settle): each value a step wrote goes back to its row.
 * A row that is gone is skipped (wc-value-properties.ts: a miss is not an error), a write of the value the row
 * already has changes nothing, so "changed by a workflow" means the value moved, and a value over
 * [MAX_STORED_VALUE_LENGTH] is not kept (the run itself still sees it until its unit of work ends).
 */
internal fun flushSharedValues(root: WorkflowContext) {
    val shared = root.res.sharedValues ?: return
    val dirty = shared.tier.takeDirty()
    if (dirty.isEmpty()) return
    val reg = root.tx.envResources()
    val now = root.now()
    var changed = false
    val next = reg.values.map { v ->
        val key = "${v.propertyName}.${v.entryName}"
        val d = dirty.lastOrNull { "${it.propertyName}.${it.entryName}" == key } ?: return@map v
        if (shared.owner[key] != v.envOid || d.value == v.value) return@map v
        if (d.value.length > MAX_STORED_VALUE_LENGTH) {
            valueLog.warning("instance ${root.id}: a write of ${d.value.length} characters to \"$key\" is over $MAX_STORED_VALUE_LENGTH and was not kept on the device")
            return@map v
        }
        changed = true
        v.copy(value = d.value, changedAt = now, changedBy = VALUE_BY_WORKFLOW)
    }
    if (changed) root.tx.saveEnvResources(reg.copy(values = next))
}

/** Longest value the change dialog accepts for one entry. */
const val MAX_VALUE_LENGTH = 4000

/**
 * Longest value a load or a workflow's write may put in the registry. Every value lives in the ONE registry
 * document that every run reads at every unit of work, so an unbounded value could make the device unusable;
 * a run's own properties are bounded the same way by the instance row's size limit.
 */
const val MAX_STORED_VALUE_LENGTH = 65_536

private val valueLog = java.util.logging.Logger.getLogger("EnvValues")

/** The steps a changed value can unblock: they re-check on their own cycle, and at once when woken. */
private val VALUE_WATCHERS = setOf(StepState.WAITING_GATE, StepState.WAITING_SCRIPT)

/**
 * [MissionEngine.setEnvironmentValue], inside ONE store transaction (the counterpart of wc-value-properties.ts
 * `writeSharedValueProperty`: it never inserts, since properties come only from a loaded environment). Refusals
 * write nothing: `VALUE_NOT_FOUND` for an entry that is not there or is the `Description` annotation, `VALIDATION`
 * for a value over [MAX_VALUE_LENGTH]. The change is logged, and every waiting gate and repeating script of a
 * running workflow that includes the environment is made due now, so it re-checks without waiting for its cycle
 * (Solo's own addition; the reference leaves it to the cycle).
 */
internal fun runSetEnvValue(
    tx: StoreTx, now: Long, envOid: String, property: String, entry: String, value: String, actor: String?,
): ResourceVerbResult {
    val reg = tx.envResources()
    val i = reg.values.indexOfFirst { it.envOid == envOid && it.propertyName == property && it.entryName == entry }
    if (i < 0 || JsValues.lowerRoot(entry) == "description") {
        throw ResourceVerbException("VALUE_NOT_FOUND", "no value \"$property.$entry\" to change in this environment")
    }
    if (value.length > MAX_VALUE_LENGTH) {
        throw ResourceVerbException("VALIDATION", "the value is longer than $MAX_VALUE_LENGTH characters")
    }
    val woken = ArrayList<String>()
    for (inst in tx.instancesByStatus(InstanceStatus.RUNNING_LIKE)) {
        val waiting = tx.steps(inst.id).filter { it.state in VALUE_WATCHERS }
        if (waiting.isEmpty()) continue
        val spec = try { SpecJson.parseElement(inst.specJson) } catch (e: Exception) { MasterWorkflowSpecification() }
        if (envOid !in includedEnvOids(reg, inst, spec)) continue
        for (r in waiting) tx.upsertStep(r.copy(wakeAt = now, updatedAt = now))
        woken.add(inst.id)
    }
    val summary = "${reg.definitions[envOid]?.localId?.ifEmpty { null } ?: envOid} $property.$entry"
    val values = reg.values.toMutableList().also { it[i] = it[i].copy(value = value, changedAt = now, changedBy = VALUE_BY_DEVICE) }
    val log = (reg.log + EnvRegistryLogEntry(now, "set-value", "$envOid:$property.$entry", actor, summary, woken)).takeLast(REGISTRY_LOG_RETAIN)
    tx.saveEnvResources(reg.copy(values = values, log = log))
    return ResourceVerbResult(summary, woken)
}
