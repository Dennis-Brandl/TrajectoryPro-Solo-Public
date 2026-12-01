package com.trajectorypro.solo.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.RuntimeCounters
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.engine.store.TraceRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// One entity per engine row class (store/Rows.kt), one column per field. No foreign keys: history,
// step runs, signatures and control events outlive their instance (and may be written without one);
// RoomEngineStore.deleteInstance removes an instance's steps and trace itself.

@Entity(
    tableName = "workflow_instance",
    indices = [
        Index(value = ["runtime_label"], unique = true),
        Index(value = ["status"]),
        Index(value = ["status", "ended_at"]),
    ],
)
data class InstanceEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String,
    @ColumnInfo(name = "master_oid") val masterOid: String,
    @ColumnInfo(name = "master_name") val masterName: String,
    @ColumnInfo(name = "master_version") val masterVersion: String,
    @ColumnInfo(name = "master_state") val masterState: String,
    val status: String,
    @ColumnInfo(name = "triggered_by") val triggeredBy: String,
    @ColumnInfo(name = "spec_json") val specJson: JsonObject,
    @ColumnInfo(name = "starting_params") val startingParams: JsonObject?,
    @ColumnInfo(name = "property_store") val propertyStore: JsonObject,
    @ColumnInfo(name = "engine_state") val engineState: JsonObject,
    @ColumnInfo(name = "queued_at") val queuedAt: Long?,
    @ColumnInfo(name = "started_at") val startedAt: Long?,
    @ColumnInfo(name = "ended_at") val endedAt: Long?,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "schedule_item_run_id") val scheduleItemRunId: String?,
    @ColumnInfo(name = "schedule_label") val scheduleLabel: String?,
    @ColumnInfo(name = "final_state") val finalState: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "runtime_number") val runtimeNumber: Int,
    @ColumnInfo(name = "cleanup_skip") val cleanupSkip: String?,
    @ColumnInfo(name = "created_by_instance_id") val createdByInstanceId: String?,
    @ColumnInfo(name = "created_by_step_instance_id") val createdByStepInstanceId: String?,
    @ColumnInfo(name = "created_by_step_started_at") val createdByStepStartedAt: Long?,
    @ColumnInfo(name = "created_by_label") val createdByLabel: String?,
) {
    fun toRow() = InstanceRow(
        id, runtimeLabel, masterOid, masterName, masterVersion, masterState, status, triggeredBy, specJson, startingParams,
        propertyStore, engineState, queuedAt, startedAt, endedAt, updatedAt, scheduleItemRunId, scheduleLabel, finalState,
        createdAt, runtimeNumber, cleanupSkip, createdByInstanceId, createdByStepInstanceId, createdByStepStartedAt, createdByLabel,
    )

    companion object {
        fun of(r: InstanceRow) = InstanceEntity(
            r.id, r.runtimeLabel, r.masterOid, r.masterName, r.masterVersion, r.masterState, r.status, r.triggeredBy, r.specJson,
            r.startingParams, r.propertyStore, r.engineState, r.queuedAt, r.startedAt, r.endedAt, r.updatedAt, r.scheduleItemRunId,
            r.scheduleLabel, r.finalState, r.createdAt, r.runtimeNumber, r.cleanupSkip, r.createdByInstanceId,
            r.createdByStepInstanceId, r.createdByStepStartedAt, r.createdByLabel,
        )
    }
}

@Entity(
    tableName = "step_instance",
    indices = [
        Index(value = ["instance_id", "step_oid"], unique = true),
        Index(value = ["wake_at"]),
        Index(value = ["instance_id"]),
    ],
)
data class StepEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "step_oid") val stepOid: String,
    @ColumnInfo(name = "context_path") val contextPath: String,
    val state: String,
    @ColumnInfo(name = "started_at") val startedAt: Long?,
    @ColumnInfo(name = "wake_at") val wakeAt: Long?,
    @ColumnInfo(name = "step_params") val stepParams: JsonObject,
    @ColumnInfo(name = "node_oid") val nodeOid: String,
    @ColumnInfo(name = "step_type") val stepType: String,
    val error: String?,
    @ColumnInfo(name = "completed_at") val completedAt: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "action_instance_id") val actionInstanceId: String?,
    @ColumnInfo(name = "action_server_uri") val actionServerUri: String?,
    @ColumnInfo(name = "action_invoked_oid") val actionInvokedOid: String?,
    val seq: Long,
) {
    fun toRow() = StepRow(
        id, instanceId, stepOid, contextPath, state, startedAt, wakeAt, stepParams, nodeOid, stepType, error, completedAt,
        createdAt, updatedAt, actionInstanceId, actionServerUri, actionInvokedOid, seq,
    )

    companion object {
        fun of(r: StepRow) = StepEntity(
            r.id, r.instanceId, r.stepOid, r.contextPath, r.state, r.startedAt, r.wakeAt, r.stepParams, r.nodeOid, r.stepType,
            r.error, r.completedAt, r.createdAt, r.updatedAt, r.actionInstanceId, r.actionServerUri, r.actionInvokedOid, r.seq,
        )
    }
}

@Entity(tableName = "trace_entry", indices = [Index(value = ["instance_id", "order_index", "id"])])
data class TraceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "step_oid") val stepOid: String?,
    val state: String,
    @ColumnInfo(name = "order_index") val orderIndex: Int,
    val error: String?,
    @ColumnInfo(name = "after_action") val afterAction: Int?,
    @ColumnInfo(name = "at_ms") val atMs: Long,
) {
    fun toRow() = TraceRow(id, instanceId, stepOid, state, orderIndex, error, afterAction, atMs)

    companion object {
        /** id 0: SQLite assigns the next id. */
        fun of(r: TraceRow) = TraceEntity(0, r.instanceId, r.stepOid, r.state, r.orderIndex, r.error, r.afterAction, r.atMs)
    }
}

/**
 * Indexes (schema v3, Plan 5): `finished_at` and `(final_state, finished_at)` serve the History list
 * ([StoreDao.historySummaries], newest first, optionally by result); `history_id` serves [StoreDao.historyById].
 */
@Entity(
    tableName = "runtime_history",
    indices = [
        Index(value = ["runtime_label"]), Index(value = ["finished_at"]), Index(value = ["final_state", "finished_at"]),
        Index(value = ["history_id"]),
    ],
)
data class HistoryEntity(
    @PrimaryKey @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "final_state") val finalState: String,
    @ColumnInfo(name = "starting_params") val startingParams: JsonObject?,
    val outputs: JsonArray?,
    /** [HistoryRow.id] (the reference's own history-row id; not this table's key). */
    @ColumnInfo(name = "history_id") val id: String,
    @ColumnInfo(name = "runtime_number") val runtimeNumber: Int,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String,
    @ColumnInfo(name = "master_name") val masterName: String,
    @ColumnInfo(name = "master_oid") val masterOid: String,
    @ColumnInfo(name = "master_version") val masterVersion: String,
    @ColumnInfo(name = "master_state") val masterState: String,
    @ColumnInfo(name = "started_at") val startedAt: Long?,
    @ColumnInfo(name = "finished_at") val finishedAt: Long,
    val trace: JsonArray,
    val properties: JsonObject?,
    @ColumnInfo(name = "step_params") val stepParams: JsonObject?,
    @ColumnInfo(name = "step_names") val stepNames: JsonObject?,
    @ColumnInfo(name = "created_by_instance_id") val createdByInstanceId: String?,
    @ColumnInfo(name = "created_by_label") val createdByLabel: String?,
    @ColumnInfo(name = "schedule_label") val scheduleLabel: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    fun toRow() = HistoryRow(
        instanceId, finalState, startingParams, outputs, id, runtimeNumber, runtimeLabel, masterName, masterOid, masterVersion,
        masterState, startedAt, finishedAt, trace, properties, stepParams, stepNames, createdByInstanceId, createdByLabel,
        scheduleLabel, createdAt,
    )

    companion object {
        fun of(r: HistoryRow) = HistoryEntity(
            r.instanceId, r.finalState, r.startingParams, r.outputs, r.id, r.runtimeNumber, r.runtimeLabel, r.masterName, r.masterOid,
            r.masterVersion, r.masterState, r.startedAt, r.finishedAt, r.trace, r.properties, r.stepParams, r.stepNames,
            r.createdByInstanceId, r.createdByLabel, r.scheduleLabel, r.createdAt,
        )
    }
}

@Entity(tableName = "step_run", indices = [Index(value = ["instance_id"])])
data class StepRunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String,
    @ColumnInfo(name = "step_instance_id") val stepInstanceId: String?,
    @ColumnInfo(name = "step_oid") val stepOid: String,
    @ColumnInfo(name = "step_name") val stepName: String,
    @ColumnInfo(name = "step_type") val stepType: String,
    @ColumnInfo(name = "run_number") val runNumber: Int,
    @ColumnInfo(name = "started_at") val startedAt: Long?,
    @ColumnInfo(name = "finished_at") val finishedAt: Long,
    val result: String,
    val error: String?,
    @ColumnInfo(name = "input_parameters") val inputParameters: JsonObject?,
    @ColumnInfo(name = "output_parameters") val outputParameters: JsonObject?,
    @ColumnInfo(name = "performed_by_login_name") val performedByLoginName: String?,
    @ColumnInfo(name = "performed_by_kind") val performedByKind: String,
    @ColumnInfo(name = "node_path") val nodePath: JsonArray,
    /** Version 5: what the operator entered on the step's form ([StepRunRow.formValues]). */
    @ColumnInfo(name = "form_values") val formValues: JsonObject? = null,
) {
    fun toRow() = StepRunRow(
        id, instanceId, runtimeLabel, stepInstanceId, stepOid, stepName, stepType, runNumber, startedAt, finishedAt, result, error,
        inputParameters, outputParameters, performedByLoginName, performedByKind, nodePath, formValues,
    )

    companion object {
        fun of(r: StepRunRow) = StepRunEntity(
            r.id, r.instanceId, r.runtimeLabel, r.stepInstanceId, r.stepOid, r.stepName, r.stepType, r.runNumber, r.startedAt,
            r.finishedAt, r.result, r.error, r.inputParameters, r.outputParameters, r.performedByLoginName, r.performedByKind, r.nodePath,
            r.formValues,
        )
    }
}

@Entity(tableName = "step_signature", indices = [Index(value = ["instance_id"])])
data class SignatureEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "runtime_number") val runtimeNumber: Int,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String,
    @ColumnInfo(name = "step_instance_id") val stepInstanceId: String?,
    @ColumnInfo(name = "step_oid") val stepOid: String,
    @ColumnInfo(name = "step_name") val stepName: String,
    @ColumnInfo(name = "signer_login_name") val signerLoginName: String,
    @ColumnInfo(name = "signer_display_name") val signerDisplayName: String?,
    @ColumnInfo(name = "role_id") val roleId: String?,
    @ColumnInfo(name = "role_name") val roleName: String?,
    @ColumnInfo(name = "operator_login_name") val operatorLoginName: String,
    val meaning: String?,
    val decision: String?,
    val outcome: String,
    @ColumnInfo(name = "failure_code") val failureCode: String?,
    @ColumnInfo(name = "signed_at") val signedAt: Long,
    @ColumnInfo(name = "superseded_at") val supersededAt: Long?,
    val method: String?,
    @ColumnInfo(name = "different_user_enforced") val differentUserEnforced: Boolean,
    @ColumnInfo(name = "role_enforced") val roleEnforced: Boolean,
) {
    fun toRow() = SignatureRow(
        id, instanceId, runtimeNumber, runtimeLabel, stepInstanceId, stepOid, stepName, signerLoginName, signerDisplayName, roleId,
        roleName, operatorLoginName, meaning, decision, outcome, failureCode, signedAt, supersededAt, method,
        differentUserEnforced, roleEnforced,
    )

    companion object {
        fun of(r: SignatureRow) = SignatureEntity(
            r.id, r.instanceId, r.runtimeNumber, r.runtimeLabel, r.stepInstanceId, r.stepOid, r.stepName, r.signerLoginName,
            r.signerDisplayName, r.roleId, r.roleName, r.operatorLoginName, r.meaning, r.decision, r.outcome, r.failureCode,
            r.signedAt, r.supersededAt, r.method, r.differentUserEnforced, r.roleEnforced,
        )
    }
}

@Entity(tableName = "runtime_control_event", indices = [Index(value = ["instance_id"])])
data class ControlEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    val verb: String,
    val effect: String,
    @ColumnInfo(name = "from_status") val fromStatus: String,
    @ColumnInfo(name = "to_status") val toStatus: String,
    @ColumnInfo(name = "actor_kind") val actorKind: String,
    @ColumnInfo(name = "actor_login_name") val actorLoginName: String?,
    @ColumnInfo(name = "actor_display_name") val actorDisplayName: String?,
    @ColumnInfo(name = "actor_label") val actorLabel: String?,
    @ColumnInfo(name = "actor_instance_id") val actorInstanceId: String?,
    @ColumnInfo(name = "step_oid") val stepOid: String?,
    @ColumnInfo(name = "step_name") val stepName: String?,
    @ColumnInfo(name = "at_ms") val atMs: Long,
    val reason: String?,
) {
    fun toRow() = ControlEventRow(
        id, instanceId, verb, effect, fromStatus, toStatus, actorKind, actorLoginName, actorDisplayName, actorLabel,
        actorInstanceId, stepOid, stepName, atMs, reason,
    )

    companion object {
        /** id 0: SQLite assigns the next id. */
        fun of(r: ControlEventRow) = ControlEventEntity(
            0, r.instanceId, r.verb, r.effect, r.fromStatus, r.toStatus, r.actorKind, r.actorLoginName, r.actorDisplayName,
            r.actorLabel, r.actorInstanceId, r.stepOid, r.stepName, r.atMs, r.reason,
        )
    }
}

/** Primary key of every one-row table. */
const val SINGLETON_ID = 1

/** The environment-tier registry, one JSON document ([com.trajectorypro.solo.engine.store.EnvResourceRegistry]). */
@Entity(tableName = "env_registry")
data class EnvRegistryEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val document: String,
)

/** The device-wide runtime-ID counter set (E.5), one row. */
@Entity(tableName = "runtime_counters")
data class RuntimeCountersEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "next_runtime_number") val nextRuntimeNumber: Int,
    @ColumnInfo(name = "seq_bucket") val seqBucket: String,
    @ColumnInfo(name = "seq_next") val seqNext: Int,
) {
    fun toRow() = RuntimeCounters(nextRuntimeNumber, seqBucket, seqNext)

    companion object {
        fun of(c: RuntimeCounters) = RuntimeCountersEntity(SINGLETON_ID, c.nextRuntimeNumber, c.seqBucket, c.seqNext)
    }
}

/** Store-internal counters, one row: the next [StepRow.seq] to assign. */
@Entity(tableName = "store_counters")
data class StoreCountersEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "next_step_seq") val nextStepSeq: Long,
)

/** [StoreDao.historySummaries] / [StoreDao.historyByInstance] projection: the summary columns only, never the JSON ones. */
data class HistorySummaryView(
    @ColumnInfo(name = "history_id") val id: String,
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "runtime_label") val runtimeLabel: String,
    @ColumnInfo(name = "master_oid") val masterOid: String,
    @ColumnInfo(name = "master_name") val masterName: String,
    @ColumnInfo(name = "master_version") val masterVersion: String,
    @ColumnInfo(name = "master_state") val masterState: String,
    @ColumnInfo(name = "final_state") val finalState: String,
    @ColumnInfo(name = "started_at") val startedAt: Long?,
    @ColumnInfo(name = "finished_at") val finishedAt: Long,
    @ColumnInfo(name = "schedule_label") val scheduleLabel: String?,
) {
    fun toSummary() = HistorySummary(
        id, instanceId, runtimeLabel, masterOid, masterName, masterVersion, masterState, finalState, startedAt, finishedAt, scheduleLabel,
    )
}

/** [StoreDao.dueWakeups] projection. */
data class DueWake(
    @ColumnInfo(name = "instance_id") val instanceId: String,
    @ColumnInfo(name = "id") val id: String,
)
