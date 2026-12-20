package com.trajectorypro.solo.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/** The [HistorySummaryView] columns (never the JSON ones). */
internal const val HISTORY_SUMMARY_COLUMNS =
    "history_id, instance_id, runtime_label, master_oid, master_name, master_version, master_state, final_state, " +
        "started_at, finished_at, schedule_label"

/** Blocking queries behind [RoomEngineStore]. Callers run them off the main thread. */
@Dao
interface StoreDao {
    // ── workflow_instance ──

    /** ABORT: a duplicate id or runtime_label throws (SQLiteConstraintException). */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertInstance(e: InstanceEntity)

    @Update
    fun updateInstance(e: InstanceEntity): Int

    @Query("SELECT * FROM workflow_instance WHERE id = :id")
    fun instance(id: String): InstanceEntity?

    @Query("SELECT * FROM workflow_instance WHERE status IN (:statuses)")
    fun instancesByStatus(statuses: Set<String>): List<InstanceEntity>

    @Query(
        "SELECT * FROM workflow_instance WHERE status IN (:statuses) AND ended_at IS NOT NULL AND ended_at < :endedBefore " +
            "ORDER BY ended_at, id LIMIT :limit",
    )
    fun finishedInstances(statuses: Set<String>, endedBefore: Long, limit: Int): List<InstanceEntity>

    /** E.2.1 exactly-once child creation (RESERVED columns): `IS` compares two NULL start stamps as equal. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM workflow_instance WHERE created_by_step_instance_id = :stepInstanceId " +
            "AND created_by_step_started_at IS :startedAt)",
    )
    fun childCreatedBy(stepInstanceId: String, startedAt: Long?): Boolean

    @Query("DELETE FROM workflow_instance WHERE id = :id")
    fun deleteInstance(id: String)

    @Query(
        "SELECT EXISTS(SELECT 1 FROM workflow_instance WHERE runtime_label = :label) " +
            "OR EXISTS(SELECT 1 FROM runtime_history WHERE runtime_label = :label)",
    )
    fun runtimeLabelExists(label: String): Boolean

    // ── step_instance ──

    @Query("SELECT * FROM step_instance WHERE instance_id = :instanceId")
    fun steps(instanceId: String): List<StepEntity>

    @Query("SELECT seq FROM step_instance WHERE id = :id")
    fun stepSeq(id: String): Long?

    /** E.2.2: drop another row holding (instanceId, stepOid) before [upsertStep] writes [keepId]. */
    @Query("DELETE FROM step_instance WHERE instance_id = :instanceId AND step_oid = :stepOid AND id != :keepId")
    fun deleteStepDuplicates(instanceId: String, stepOid: String, keepId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertStep(e: StepEntity)

    @Query("DELETE FROM step_instance WHERE id = :id")
    fun deleteStep(id: String)

    @Query("DELETE FROM step_instance WHERE instance_id = :instanceId")
    fun deleteSteps(instanceId: String)

    @Query("SELECT instance_id, id FROM step_instance WHERE wake_at IS NOT NULL AND wake_at <= :nowMs ORDER BY wake_at, seq")
    fun dueWakeups(nowMs: Long): List<DueWake>

    // ── trace_entry ──

    @Insert
    fun appendTrace(e: TraceEntity): Long

    @Query("SELECT * FROM trace_entry WHERE instance_id = :instanceId ORDER BY order_index, id")
    fun trace(instanceId: String): List<TraceEntity>

    @Query("DELETE FROM trace_entry WHERE instance_id = :instanceId")
    fun deleteTrace(instanceId: String)

    // ── runtime_history ──

    /** ON CONFLICT (instance) DO NOTHING. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertHistory(e: HistoryEntity)

    @Query("SELECT * FROM runtime_history WHERE instance_id = :instanceId")
    fun history(instanceId: String): HistoryEntity?

    /**
     * The History list: summary columns only. A filter applies only when its flag is set (`anyStates` /
     * `anyMasters` = 0), so a null set on [StoreTx.historySummaries] means "any" and an empty one matches nothing.
     */
    @Query(
        "SELECT $HISTORY_SUMMARY_COLUMNS FROM runtime_history " +
            "WHERE (:anyStates OR final_state IN (:states)) AND (:anyMasters OR master_oid IN (:masters)) " +
            "ORDER BY finished_at DESC, history_id LIMIT :limit",
    )
    fun historySummaries(anyStates: Boolean, states: Set<String>, anyMasters: Boolean, masters: Set<String>, limit: Int): List<HistorySummaryView>

    @Query("SELECT * FROM runtime_history WHERE history_id = :id LIMIT 1")
    fun historyById(id: String): HistoryEntity?

    @Query("SELECT $HISTORY_SUMMARY_COLUMNS FROM runtime_history WHERE instance_id = :instanceId")
    fun historyByInstance(instanceId: String): HistorySummaryView?

    @Query("SELECT instance_id FROM runtime_history WHERE history_id = :id LIMIT 1")
    fun historyInstanceId(id: String): String?

    @Query("DELETE FROM runtime_history WHERE instance_id = :instanceId")
    fun deleteHistory(instanceId: String)

    // ── step_run / step_signature / runtime_control_event ──

    @Query("DELETE FROM step_run WHERE instance_id = :instanceId")
    fun deleteStepRuns(instanceId: String)

    @Query("DELETE FROM step_signature WHERE instance_id = :instanceId")
    fun deleteSignatures(instanceId: String)

    @Query("DELETE FROM runtime_control_event WHERE instance_id = :instanceId")
    fun deleteControlEvents(instanceId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertStepRun(e: StepRunEntity)

    @Query("SELECT * FROM step_run WHERE instance_id = :instanceId")
    fun stepRuns(instanceId: String): List<StepRunEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertSignature(e: SignatureEntity)

    @Query("SELECT * FROM step_signature WHERE instance_id = :instanceId")
    fun signatures(instanceId: String): List<SignatureEntity>

    @Query(
        "UPDATE step_signature SET superseded_at = :atMs WHERE instance_id = :instanceId AND step_oid = :stepOid " +
            "AND outcome = 'signed' AND superseded_at IS NULL",
    )
    fun supersedeSignatures(instanceId: String, stepOid: String, atMs: Long): Int

    @Insert
    fun appendControlEvent(e: ControlEventEntity): Long

    @Query("SELECT * FROM runtime_control_event WHERE instance_id = :instanceId")
    fun controlEvents(instanceId: String): List<ControlEventEntity>

    // ── one-row tables ──

    @Query("SELECT document FROM env_registry WHERE id = $SINGLETON_ID")
    fun envRegistry(): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveEnvRegistry(e: EnvRegistryEntity)

    @Query("SELECT * FROM runtime_counters WHERE id = $SINGLETON_ID")
    fun runtimeCounters(): RuntimeCountersEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveRuntimeCounters(e: RuntimeCountersEntity)

    @Query("SELECT next_step_seq FROM store_counters WHERE id = $SINGLETON_ID")
    fun nextStepSeq(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveStoreCounters(e: StoreCountersEntity)
}
