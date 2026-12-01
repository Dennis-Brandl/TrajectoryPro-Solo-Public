package com.trajectorypro.solo.data.schedule

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// The scheduling tables (schema version 4), in the same solo.db as the engine and library tables.
// They mirror mission-control-db/src/db/schema/schedules.ts minus the columns Solo drops (see
// ScheduleRows.kt). No foreign keys: RoomScheduleStore keeps the links itself, in one transaction,
// as the in-memory store does. JSON columns are TEXT through Converters; `trigger_on` is a JSON
// array of strings encoded by the store.
//
// Tables whose reads break ties by insertion order (events, master changes, item runs, schedule
// history) carry an INTEGER PRIMARY KEY `seq` (AUTOINCREMENT, never reused or renumbered). Item runs
// and history also have a unique index on `id` (they are read and checked by id); events and changes
// are append-only and, like the in-memory lists, never looked up by id. The other tables are keyed by `id`.

/** The unique index is on the column, which is declared COLLATE NOCASE (ruling R5: ASCII-only fold; Room's `@Index` cannot carry a collation). */
@Entity(
    tableName = "master_schedule",
    indices = [Index(value = ["name"], unique = true, name = "master_schedule_name_uq")],
)
data class MasterScheduleEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
    val description: String?,
    val recurrence: JsonObject,
    val revision: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "master_schedule_item",
    indices = [Index(value = ["master_id", "position"])],
)
data class MasterScheduleItemEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "master_id") val masterId: String,
    @ColumnInfo(name = "parent_item_id") val parentItemId: String?,
    val position: Int,
    @ColumnInfo(name = "workflow_oid") val workflowOid: String,
    @ColumnInfo(name = "workflow_name") val workflowName: String,
    @ColumnInfo(name = "workflow_version") val workflowVersion: String?,
    /** JSON array of strings, or null. */
    @ColumnInfo(name = "trigger_on") val triggerOn: String?,
    val params: JsonObject,
)

/** S8: survives the Master's delete. */
@Entity(
    tableName = "master_schedule_change",
    indices = [Index(value = ["master_id", "at"])],
)
data class MasterScheduleChangeEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long,
    val id: String,
    @ColumnInfo(name = "master_id") val masterId: String,
    @ColumnInfo(name = "master_name") val masterName: String,
    val version: Int,
    val at: Long,
    @ColumnInfo(name = "actor_name") val actorName: String,
    val reason: String?,
)

@Entity(
    tableName = "runtime_schedule",
    indices = [
        Index(value = ["status", "next_fire_at"]),
        Index(value = ["master_schedule_id"]),
        Index(value = ["runtime_number"]),
    ],
)
data class RuntimeScheduleEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "master_schedule_id") val masterScheduleId: String?,
    @ColumnInfo(name = "runtime_number") val runtimeNumber: Int,
    val label: String,
    val name: String,
    val recurrence: JsonObject,
    @ColumnInfo(name = "time_zone") val timeZone: String,
    @ColumnInfo(name = "master_revision") val masterRevision: Int,
    val status: String,
    @ColumnInfo(name = "next_fire_at") val nextFireAt: Long?,
    @ColumnInfo(name = "missed_from") val missedFrom: Long?,
    @ColumnInfo(name = "missed_to") val missedTo: Long?,
    @ColumnInfo(name = "catchup_mode") val catchupMode: String?,
    @ColumnInfo(name = "catchup_cursor") val catchupCursor: Long?,
    @ColumnInfo(name = "catchup_to") val catchupTo: Long?,
    @ColumnInfo(name = "enabled_at") val enabledAt: Long,
    @ColumnInfo(name = "paused_at") val pausedAt: Long?,
    @ColumnInfo(name = "ended_at") val endedAt: Long?,
    @ColumnInfo(name = "removed_at") val removedAt: Long?,
)

@Entity(
    tableName = "runtime_schedule_item",
    indices = [Index(value = ["runtime_id", "position"])],
)
data class RuntimeScheduleItemEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "runtime_id") val runtimeId: String,
    @ColumnInfo(name = "parent_item_id") val parentItemId: String?,
    val position: Int,
    /** JSON array of strings, or null. */
    @ColumnInfo(name = "trigger_on") val triggerOn: String?,
    val params: JsonObject,
    @ColumnInfo(name = "library_master_id") val libraryMasterId: Long,
    @ColumnInfo(name = "spec_json") val specJson: JsonObject?,
    @ColumnInfo(name = "master_name") val masterName: String,
    @ColumnInfo(name = "master_oid") val masterOid: String,
    @ColumnInfo(name = "master_version") val masterVersion: String,
    @ColumnInfo(name = "master_state") val masterState: String,
    val disabled: Boolean,
    @ColumnInfo(name = "disabled_at") val disabledAt: Long?,
)

@Entity(
    tableName = "schedule_occurrence",
    indices = [
        Index(value = ["runtime_id", "scheduled_at"], unique = true, name = "schedule_occurrence_slot_uq"),
        Index(value = ["history_recorded_at", "fired_at"]),
    ],
)
data class ScheduleOccurrenceEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "runtime_id") val runtimeId: String,
    val number: Int,
    @ColumnInfo(name = "scheduled_at") val scheduledAt: Long,
    @ColumnInfo(name = "fired_at") val firedAt: Long?,
    val origin: String,
    @ColumnInfo(name = "history_recorded_at") val historyRecordedAt: Long?,
)

@Entity(
    tableName = "schedule_item_run",
    indices = [
        Index(value = ["id"], unique = true),
        Index(value = ["occurrence_id", "item_id"], unique = true, name = "schedule_item_run_uq"),
        Index(value = ["status", "created_at"]),
    ],
)
data class ScheduleItemRunEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long,
    val id: String,
    @ColumnInfo(name = "occurrence_id") val occurrenceId: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "parent_run_id") val parentRunId: String?,
    @ColumnInfo(name = "workflow_instance_id") val workflowInstanceId: String?,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String?,
    val status: String,
    @ColumnInfo(name = "final_state") val finalState: String?,
    @ColumnInfo(name = "trigger_values") val triggerValues: JsonObject?,
    val detail: String?,
    @ColumnInfo(name = "acknowledged_at") val acknowledgedAt: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "finished_at") val finishedAt: Long?,
    @ColumnInfo(name = "lost_seen_at") val lostSeenAt: Long?,
)

@Entity(
    tableName = "runtime_schedule_event",
    indices = [Index(value = ["runtime_id", "at"])],
)
data class ScheduleEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long,
    val id: String,
    @ColumnInfo(name = "runtime_id") val runtimeId: String?,
    @ColumnInfo(name = "master_id") val masterId: String?,
    val at: Long,
    val action: String,
    @ColumnInfo(name = "actor_kind") val actorKind: String,
    @ColumnInfo(name = "actor_name") val actorName: String?,
    val reason: String?,
    val detail: JsonObject?,
)

@Entity(
    tableName = "schedule_history",
    indices = [Index(value = ["id"], unique = true), Index(value = ["finished_at"])],
)
data class ScheduleHistoryEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long,
    val id: String,
    @ColumnInfo(name = "runtime_id") val runtimeId: String?,
    @ColumnInfo(name = "occurrence_id") val occurrenceId: String,
    val label: String,
    @ColumnInfo(name = "schedule_name") val scheduleName: String,
    @ColumnInfo(name = "occurrence_number") val occurrenceNumber: Int,
    @ColumnInfo(name = "scheduled_at") val scheduledAt: Long,
    @ColumnInfo(name = "fired_at") val firedAt: Long?,
    @ColumnInfo(name = "finished_at") val finishedAt: Long,
    val origin: String,
    val workflows: JsonArray,
)
