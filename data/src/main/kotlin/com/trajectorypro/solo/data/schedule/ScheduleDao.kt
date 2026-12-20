package com.trajectorypro.solo.data.schedule

import com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/**
 * Blocking queries behind [RoomScheduleStore]. Callers run them off the main thread. Every ORDER BY
 * matches `InMemoryScheduleStore` (the behavioural reference), including its insertion-order ties
 * (`seq`).
 */
@Dao
interface ScheduleDao {
    // ── masters ──

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertMaster(e: MasterScheduleEntity)

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateMaster(e: MasterScheduleEntity): Int

    @Query("DELETE FROM master_schedule WHERE id = :id")
    fun deleteMaster(id: String)

    @Query("SELECT * FROM master_schedule WHERE id = :id")
    fun master(id: String): MasterScheduleEntity?

    /** Another Master whose name equals [name] under NOCASE (the `master_schedule_name_uq` rule). */
    @Query("SELECT id FROM master_schedule WHERE name = :name AND id <> :id LIMIT 1")
    fun otherMasterNamed(name: String, id: String): String?

    /** `name` is declared NOCASE, so the first key folds ASCII case; the second breaks ties in binary order. */
    @Query("SELECT * FROM master_schedule ORDER BY name, name COLLATE BINARY")
    fun masters(): List<MasterScheduleEntity>

    @Query("SELECT * FROM master_schedule_item WHERE master_id = :masterId ORDER BY position, id")
    fun masterItems(masterId: String): List<MasterScheduleItemEntity>

    @Query("DELETE FROM master_schedule_item WHERE master_id = :masterId")
    fun deleteMasterItems(masterId: String)

    /** REPLACE: like the in-memory map, a row with an existing id overwrites it. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertMasterItems(items: List<MasterScheduleItemEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertMasterChange(e: MasterScheduleChangeEntity)

    @Query("SELECT * FROM master_schedule_change WHERE master_id = :masterId ORDER BY at, seq")
    fun masterChanges(masterId: String): List<MasterScheduleChangeEntity>

    // ── runtimes ──

    @Query("SELECT COALESCE(MAX(runtime_number), 0) FROM runtime_schedule")
    fun maxRuntimeNumber(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertRuntime(e: RuntimeScheduleEntity)

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateRuntime(e: RuntimeScheduleEntity): Int

    @Query("UPDATE runtime_schedule SET master_schedule_id = NULL WHERE master_schedule_id = :masterId")
    fun unlinkRuntimes(masterId: String)

    @Query("SELECT * FROM runtime_schedule WHERE id = :id")
    fun runtime(id: String): RuntimeScheduleEntity?

    @Query("SELECT * FROM runtime_schedule ORDER BY runtime_number DESC, id")
    fun runtimes(): List<RuntimeScheduleEntity>

    @Query("SELECT * FROM runtime_schedule WHERE master_schedule_id = :masterId AND status IN ('active', 'paused') ORDER BY runtime_number LIMIT 1")
    fun liveRuntimeOfMaster(masterId: String): RuntimeScheduleEntity?

    @Query(
        "SELECT * FROM runtime_schedule WHERE status = 'active' AND next_fire_at IS NOT NULL AND next_fire_at <= :now " +
            "ORDER BY next_fire_at, runtime_number LIMIT :limit",
    )
    fun dueRuntimes(now: Long, limit: Int): List<RuntimeScheduleEntity>

    @Query("SELECT COUNT(*) FROM runtime_schedule_item WHERE id IN (:ids)")
    fun runtimeItemCount(ids: List<String>): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertRuntimeItems(items: List<RuntimeScheduleItemEntity>)

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateRuntimeItem(e: RuntimeScheduleItemEntity): Int

    @Query("SELECT * FROM runtime_schedule_item WHERE runtime_id = :runtimeId ORDER BY position, id")
    fun runtimeItems(runtimeId: String): List<RuntimeScheduleItemEntity>

    @Query("SELECT * FROM runtime_schedule_item WHERE id = :id")
    fun runtimeItem(id: String): RuntimeScheduleItemEntity?

    @Query(
        "SELECT DISTINCT i.library_master_id FROM runtime_schedule_item i JOIN runtime_schedule r ON r.id = i.runtime_id " +
            "WHERE r.status IN ('active', 'paused')",
    )
    fun liveLibraryMasterIds(): List<Long>

    // ── occurrences and item runs ──

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertOccurrence(e: ScheduleOccurrenceEntity)

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateOccurrence(e: ScheduleOccurrenceEntity): Int

    @Query("SELECT * FROM schedule_occurrence WHERE id = :id")
    fun occurrence(id: String): ScheduleOccurrenceEntity?

    @Query("SELECT * FROM schedule_occurrence WHERE runtime_id = :runtimeId ORDER BY number DESC, scheduled_at DESC LIMIT :limit")
    fun occurrences(runtimeId: String, limit: Int): List<ScheduleOccurrenceEntity>

    @Query("SELECT MAX(number) FROM schedule_occurrence WHERE runtime_id = :runtimeId")
    fun maxOccurrenceNumber(runtimeId: String): Int?

    @Query("SELECT * FROM schedule_occurrence WHERE runtime_id = :runtimeId AND scheduled_at = :scheduledAt")
    fun occurrenceAt(runtimeId: String, scheduledAt: Long): ScheduleOccurrenceEntity?

    @Query(
        "SELECT scheduled_at FROM schedule_occurrence WHERE runtime_id = :runtimeId AND scheduled_at BETWEEN :from AND :to " +
            "ORDER BY scheduled_at DESC LIMIT :limit",
    )
    fun occurrenceTimes(runtimeId: String, from: Long, to: Long, limit: Int): List<Long>

    @Query("SELECT * FROM schedule_occurrence WHERE history_recorded_at IS NULL ORDER BY fired_at IS NULL, fired_at, id")
    fun occurrencesWithoutHistory(): List<ScheduleOccurrenceEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertItemRun(e: ScheduleItemRunEntity)

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateItemRun(e: ScheduleItemRunEntity): Int

    @Query("SELECT * FROM schedule_item_run WHERE id = :id")
    fun itemRun(id: String): ScheduleItemRunEntity?

    @Query("SELECT id FROM schedule_item_run WHERE occurrence_id = :occurrenceId AND item_id = :itemId")
    fun itemRunIdAt(occurrenceId: String, itemId: String): String?

    @Query("SELECT * FROM schedule_item_run WHERE status IN (:statuses) ORDER BY created_at, seq LIMIT :limit")
    fun itemRunsWithStatus(statuses: List<String>, limit: Int): List<ScheduleItemRunEntity>

    @Query("SELECT * FROM schedule_item_run WHERE occurrence_id = :occurrenceId ORDER BY created_at, seq")
    fun itemRunsOfOccurrence(occurrenceId: String): List<ScheduleItemRunEntity>

    @Query(
        "SELECT r.* FROM schedule_item_run r JOIN schedule_occurrence o ON o.id = r.occurrence_id " +
            "WHERE o.runtime_id = :runtimeId ORDER BY r.created_at, r.seq",
    )
    fun itemRunsOfRuntime(runtimeId: String): List<ScheduleItemRunEntity>

    @Query(
        "SELECT r.* FROM schedule_item_run r JOIN schedule_occurrence o ON o.id = r.occurrence_id " +
            "WHERE o.runtime_id = :runtimeId AND r.status IN (:statuses) ORDER BY r.created_at, r.seq",
    )
    fun itemRunsOfRuntimeWithStatus(runtimeId: String, statuses: List<String>): List<ScheduleItemRunEntity>

    // ── events and history ──

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertEvent(e: ScheduleEventEntity)

    @Query("SELECT * FROM runtime_schedule_event WHERE runtime_id = :runtimeId ORDER BY at DESC, seq DESC LIMIT :limit")
    fun events(runtimeId: String, limit: Int): List<ScheduleEventEntity>

    @Query("SELECT * FROM runtime_schedule_event WHERE runtime_id = :runtimeId AND action = :action ORDER BY at DESC, seq DESC LIMIT 1")
    fun lastEventOf(runtimeId: String, action: String): ScheduleEventEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertScheduleHistory(e: ScheduleHistoryEntity)

    @Query("SELECT * FROM schedule_history ORDER BY finished_at DESC, seq LIMIT :limit")
    fun scheduleHistory(limit: Int): List<ScheduleHistoryEntity>

    @Query("SELECT * FROM schedule_history WHERE id = :id")
    fun scheduleHistory(id: String): ScheduleHistoryEntity?

    @Query("SELECT id, label, schedule_name AS scheduleName, finished_at AS finishedAt FROM schedule_history WHERE finished_at < :finishedBefore")
    fun scheduleHistoryBefore(finishedBefore: Long): List<ScheduleHistoryBrief>

    @Query("DELETE FROM schedule_history WHERE id = :id")
    fun deleteScheduleHistory(id: String): Int
}
