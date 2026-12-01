// Port of mission-control-db/src/scheduling/master-dao.ts (Copyright 2026 Dennis L. Brandl, Apache
// License 2.0), function by function.
//
// Master Schedule storage (spec 2026-11-08 section 5.3). A Master refers to workflows by lineage oid
// (S1, no FK), so deleting a workflow never blocks on a schedule.
//
// Not ported (removed from Solo): `source`, `external_key`, `upsertMasterScheduleByKey`, the API
// client names (`managedBy`), `definitionHash` / `masterDefinitionHashes` (S8: "changed" is the
// canonical toJson comparing unequal), the REST / package reasons. The change history is the
// master_schedule_change table (S8), not an audit-log read. See scheduling/SCHEDULING_CONFORMANCE.md.

package com.trajectorypro.solo.scheduling.masters

import com.trajectorypro.solo.scheduling.definition.DefinitionParse
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.definition.hasLoneSurrogate
import com.trajectorypro.solo.scheduling.definition.parseScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.parseValueSource
import com.trajectorypro.solo.scheduling.definition.toJson
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleError
import com.trajectorypro.solo.scheduling.recurrence.RecurrenceParse
import com.trajectorypro.solo.scheduling.recurrence.parseRecurrence
import com.trajectorypro.solo.scheduling.recurrence.toJson
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.MasterChangeRow
import com.trajectorypro.solo.scheduling.store.MasterItemRow
import com.trajectorypro.solo.scheduling.store.MasterScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleActorKind
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class MasterScheduleView(
    val id: String,
    val definition: ScheduleDefinition,
    val revision: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

/** The reason a create without one records (design section 12d; T4-2). */
const val INITIAL_VERSION = "Initial version"

/** How a [ScheduleActor.System] change is credited in the change history (T4-3). */
const val SYSTEM_ACTOR_NAME = "System"

/** The longest change reason the history keeps. */
const val MAX_CHANGE_REASON = 2000

/** Validate an editor body: `MASTER_SCHEDULE_INVALID` with every problem. */
fun parseOrThrow(input: JsonElement): ScheduleDefinition = when (val r = parseScheduleDefinition(input)) {
    is DefinitionParse.Ok -> r.value
    is DefinitionParse.Invalid -> throw ScheduleError("MASTER_SCHEDULE_INVALID", "The schedule is not valid", r.problems)
}

internal fun actorKind(a: ScheduleActor) = when (a) {
    is ScheduleActor.User -> ScheduleActorKind.USER
    ScheduleActor.System -> ScheduleActorKind.SYSTEM
}

/** The event log's actor name: null for the system, as the reference's `appendScheduleEvent`. */
internal fun eventActorName(a: ScheduleActor) = (a as? ScheduleActor.User)?.name

private fun changeActorName(a: ScheduleActor) = (a as? ScheduleActor.User)?.name ?: SYSTEM_ACTOR_NAME

private fun buildView(row: MasterScheduleRow, items: List<MasterItemRow>): MasterScheduleView {
    val children = items.groupBy { it.parentItemId }
    fun build(parent: String?): List<ScheduleItemInput> =
        (children[parent] ?: emptyList()).sortedBy { it.position }.map { it ->
            ScheduleItemInput(
                workflow = WorkflowRef(it.workflowOid, it.workflowName, it.workflowVersion),
                triggerOn = it.triggerOn,
                params = it.params.mapValues { (k, v) ->
                    parseValueSource(v, allowTrigger = parent != null).getOrElse { e ->
                        error("master ${row.id} item ${it.id}: stored value source $k is not valid: ${e.message}")
                    }
                },
                chain = build(it.id),
            )
        }
    val recurrence = when (val r = parseRecurrence(row.recurrence)) {
        is RecurrenceParse.Ok -> r.value
        is RecurrenceParse.Invalid -> error("master ${row.id}: stored recurrence is not valid: ${r.problems}")
    }
    return MasterScheduleView(
        id = row.id,
        definition = ScheduleDefinition(row.name, row.description, recurrence, build(null)),
        revision = row.revision,
        createdAt = row.createdAt,
        updatedAt = row.updatedAt,
    )
}

private fun ScheduleTx.loadView(id: String): MasterScheduleView? = master(id)?.let { buildView(it, masterItems(id)) }

/** The item tree as rows: each list's position from 0, chained items under their parent's id. */
private fun itemRows(masterId: String, list: List<ScheduleItemInput>, parent: String?, out: MutableList<MasterItemRow>) {
    for ((position, it) in list.withIndex()) {
        val id = UUID.randomUUID().toString()
        out += MasterItemRow(
            id = id,
            masterId = masterId,
            parentItemId = parent,
            position = position,
            workflowOid = it.workflow.oid,
            workflowName = it.workflow.name,
            workflowVersion = it.workflow.version,
            triggerOn = it.triggerOn,
            params = JsonObject(it.params.mapValues { (_, v) -> v.toJson() }),
        )
        if (it.chain.isNotEmpty()) itemRows(masterId, it.chain, id, out)
    }
}

private fun ScheduleTx.insertItems(masterId: String, items: List<ScheduleItemInput>) {
    val rows = ArrayList<MasterItemRow>()
    itemRows(masterId, items, null, rows)
    replaceMasterItems(masterId, rows)
}

/** Maps the unique-name violation to the typed error. */
private inline fun <T> mapWriteError(block: () -> T): T = try {
    block()
} catch (e: DuplicateKeyException) {
    if (e.key == "master_schedule_name_uq") {
        throw ScheduleError("MASTER_SCHEDULE_NAME_CONFLICT", "A Master Schedule with that name already exists here")
    }
    throw e
}

private fun ScheduleTx.appendMasterEvent(masterId: String, action: String, actor: ScheduleActor, now: Long, reason: String?, detail: JsonObject) =
    insertEvent(ScheduleEventRow(
        id = UUID.randomUUID().toString(), runtimeId = null, masterId = masterId, at = now, action = action,
        actorKind = actorKind(actor), actorName = eventActorName(actor), reason = reason, detail = detail,
    ))

private fun ScheduleTx.recordChange(masterId: String, name: String, version: Int, actor: ScheduleActor, reason: String?, now: Long, action: String) {
    insertMasterChange(MasterChangeRow(UUID.randomUUID().toString(), masterId, name, version, now, changeActorName(actor), reason))
    appendMasterEvent(masterId, action, actor, now, reason, buildJsonObject { put("name", name); put("revision", version) })
}

/** Why a Master was saved, for its change history. Refuses what the history cannot store; null stays null. */
fun checkChangeReason(reason: String?): String? {
    if (reason == null) return null
    val why = reason.trim()
    if (why.isEmpty()) throw ScheduleError("CONFIRMATION_REQUIRED", "A reason for the change is required")
    if (why.length > MAX_CHANGE_REASON) throw ScheduleError("CONFIRMATION_REQUIRED", "The reason is over $MAX_CHANGE_REASON characters")
    if (why.contains('\u0000')) throw ScheduleError("CONFIRMATION_REQUIRED", "The reason cannot contain the NUL character (\\u0000)")
    if (hasLoneSurrogate(why)) throw ScheduleError("CONFIRMATION_REQUIRED", "The reason cannot contain half of a Unicode character")
    return why
}

private fun ScheduleTx.insertMaster(def: ScheduleDefinition, actor: ScheduleActor, reason: String, now: Long): String {
    val id = UUID.randomUUID().toString()
    insertMaster(MasterScheduleRow(id, def.name, def.description, def.recurrence.toJson(), revision = 1, createdAt = now, updatedAt = now))
    insertItems(id, def.items)
    recordChange(id, def.name, 1, actor, reason, now, "master_created")
    return id
}

/** Rewrites content and bumps the revision. */
private fun ScheduleTx.rewriteMaster(current: MasterScheduleRow, def: ScheduleDefinition, actor: ScheduleActor, reason: String, now: Long): Int {
    val revision = current.revision + 1
    updateMaster(current.copy(
        name = def.name, description = def.description, recurrence = def.recurrence.toJson(), revision = revision, updatedAt = now,
    ))
    insertItems(current.id, def.items)
    recordChange(current.id, def.name, revision, actor, reason, now, "master_updated")
    return revision
}

/** [reason] null records [INITIAL_VERSION]. */
fun ScheduleTx.createMasterSchedule(def: ScheduleDefinition, actor: ScheduleActor, reason: String?, now: Long): MasterScheduleView {
    val why = checkChangeReason(reason) ?: INITIAL_VERSION
    val id = mapWriteError { insertMaster(def, actor, why, now) }
    return loadView(id)!!
}

/** An unchanged body changes nothing: no new version, and nothing in the change history. */
fun ScheduleTx.replaceMasterSchedule(id: String, def: ScheduleDefinition, actor: ScheduleActor, reason: String, now: Long): MasterScheduleView {
    val why = checkChangeReason(reason)!!
    val row = master(id) ?: throw ScheduleError("MASTER_SCHEDULE_NOT_FOUND", "MASTER_SCHEDULE_NOT_FOUND")
    val current = buildView(row, masterItems(id))
    if (current.definition.toJson() == def.toJson()) return current
    mapWriteError { rewriteMaster(row, def, actor, why, now) }
    return loadView(id)!!
}

fun ScheduleTx.getMasterSchedule(id: String): MasterScheduleView? = loadView(id)

/** Name order, ASCII case-insensitive. */
fun ScheduleTx.listMasterSchedules(): List<MasterScheduleView> = masters().map { buildView(it, masterItems(it.id)) }

/** Removes the Master and its items; its Runtimes stay (master link cleared) and so does its change history. */
fun ScheduleTx.deleteMasterSchedule(id: String, actor: ScheduleActor, now: Long) {
    val row = master(id) ?: throw ScheduleError("MASTER_SCHEDULE_NOT_FOUND", "MASTER_SCHEDULE_NOT_FOUND")
    deleteMaster(id)
    appendMasterEvent(id, "master_deleted", actor, now, null, buildJsonObject { put("name", row.name) })
}

/** Every saved version of a Master, oldest first: when, who and why. Outlives the Master's delete (S8). */
fun ScheduleTx.listMasterScheduleChanges(id: String): List<MasterChangeRow> = masterChanges(id)
