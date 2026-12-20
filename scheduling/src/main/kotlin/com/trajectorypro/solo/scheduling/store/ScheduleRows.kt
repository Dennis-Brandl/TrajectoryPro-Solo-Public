package com.trajectorypro.solo.scheduling.store

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// Row classes mirror mission-control-db/src/db/schema/schedules.ts, minus the columns Solo drops
// (work center, api_client, external_key, definition_hash, source, run_once, enabled_by_client, ...).
// Ids are UUID strings, instants are epoch-ms Longs, JSON columns are JsonObject / JsonArray.

/** How a run can end; a chained item's `triggerOn` is a non-empty subset of these. */
val SCHEDULE_ENDINGS = listOf("completed", "stopped", "aborted", "errored")

object RuntimeScheduleStatus {
    const val ACTIVE = "active"
    const val PAUSED = "paused"
    const val CANCELLED = "cancelled"
    const val FINISHED = "finished"
    val ALL = listOf(ACTIVE, PAUSED, CANCELLED, FINISHED)
    val LIVE = setOf(ACTIVE, PAUSED)
}

object OccurrenceOrigin {
    const val ON_TIME = "on_time"
    const val LATE = "late"
    const val RESUME = "resume"
    val ALL = listOf(ON_TIME, LATE, RESUME)
}

object ItemRunStatus {
    const val STARTED = "started"
    const val FINISHED = "finished"
    const val NOT_TRIGGERED = "not_triggered"
    const val SKIPPED_DISABLED = "skipped_disabled"
    const val HELD = "held"
    const val START_REQUESTED = "start_requested"
    const val CANCELLED = "cancelled"
    const val SKIPPED_ON_RESUME = "skipped_on_resume"
    const val FAILED_TO_START = "failed_to_start"
    const val LOST = "lost"
    val ALL = listOf(
        STARTED, FINISHED, NOT_TRIGGERED, SKIPPED_DISABLED, HELD, START_REQUESTED,
        CANCELLED, SKIPPED_ON_RESUME, FAILED_TO_START, LOST,
    )
}

object ScheduleActorKind {
    const val USER = "user"
    const val SYSTEM = "system"
}

data class MasterScheduleRow(
    val id: String,
    val name: String,
    val description: String?,
    val recurrence: JsonObject,
    val revision: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

data class MasterItemRow(
    val id: String,
    val masterId: String,
    val parentItemId: String?,
    val position: Int,
    val workflowOid: String,
    val workflowName: String,
    /** Null = resolve at Enable. */
    val workflowVersion: String?,
    val triggerOn: List<String>?,
    val params: JsonObject,
)

/** One version of a Master (S8); survives the Master's delete. */
data class MasterChangeRow(
    val id: String,
    val masterId: String,
    val masterName: String,
    val version: Int,
    val at: Long,
    val actorName: String,
    val reason: String?,
)

data class RuntimeScheduleRow(
    val id: String,
    /** Null once the Master is deleted. */
    val masterScheduleId: String?,
    val runtimeNumber: Int,
    val label: String,
    val name: String,
    val recurrence: JsonObject,
    val timeZone: String,
    val masterRevision: Int,
    val status: String,
    val nextFireAt: Long?,
    val missedFrom: Long?,
    val missedTo: Long?,
    val catchupMode: String?,
    val catchupCursor: Long?,
    val catchupTo: Long?,
    val enabledAt: Long,
    val pausedAt: Long?,
    val endedAt: Long?,
    val removedAt: Long?,
)

data class RuntimeItemRow(
    val id: String,
    val runtimeId: String,
    val parentItemId: String?,
    val position: Int,
    val triggerOn: List<String>?,
    val params: JsonObject,
    /** Soft link to the library master the item runs (no FK). */
    val libraryMasterId: Long,
    /** Null once the Runtime ends. */
    val specJson: JsonObject?,
    val masterName: String,
    val masterOid: String,
    val masterVersion: String,
    val masterState: String,
    val disabled: Boolean,
    val disabledAt: Long?,
)

data class OccurrenceRow(
    val id: String,
    val runtimeId: String,
    val number: Int,
    val scheduledAt: Long,
    val firedAt: Long?,
    val origin: String,
    val historyRecordedAt: Long?,
)

data class ItemRunRow(
    val id: String,
    val occurrenceId: String,
    val itemId: String,
    val parentRunId: String?,
    val workflowInstanceId: String?,
    val runtimeLabel: String?,
    val status: String,
    val finalState: String?,
    val triggerValues: JsonObject?,
    val detail: String?,
    val acknowledgedAt: Long?,
    val createdAt: Long,
    val finishedAt: Long?,
    val lostSeenAt: Long?,
)

data class ScheduleEventRow(
    val id: String,
    val runtimeId: String?,
    val masterId: String?,
    val at: Long,
    val action: String,
    val actorKind: String,
    val actorName: String?,
    val reason: String?,
    val detail: JsonObject?,
)

/** What finds a pass in History's search, without its workflows JSON. */
data class ScheduleHistoryBrief(val id: String, val label: String, val scheduleName: String, val finishedAt: Long)

/** One completed pass of a Runtime, frozen; outlives its Runtime and Master. */
data class ScheduleHistoryRow(
    val id: String,
    val runtimeId: String?,
    val occurrenceId: String,
    val label: String,
    val scheduleName: String,
    val occurrenceNumber: Int,
    val scheduledAt: Long,
    val firedAt: Long?,
    val finishedAt: Long,
    val origin: String,
    val workflows: JsonArray,
)
