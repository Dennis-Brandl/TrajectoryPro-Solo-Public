package com.trajectorypro.solo.engine.store

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** workflow_instance (E.2.1) minus work-center/user columns. Timestamps are UTC epoch ms. */
data class InstanceRow(
    val id: String,
    val runtimeLabel: String,
    val masterOid: String,
    val masterName: String,
    val masterVersion: String,
    val masterState: String,
    val status: String,
    val triggeredBy: String,
    val specJson: JsonObject,
    val startingParams: JsonObject?,
    val propertyStore: JsonObject,
    val engineState: JsonObject,
    val queuedAt: Long?,
    val startedAt: Long?,
    val endedAt: Long?,            // completed_at
    val updatedAt: Long,
    val scheduleItemRunId: String?,
    val scheduleLabel: String?,
    val finalState: String? = null,
    val createdAt: Long = 0,
    val runtimeNumber: Int = 0,
    val cleanupSkip: String? = null,
    val createdByInstanceId: String? = null,
    /**
     * RESERVED (unused in standalone v1). In the reference a creating step (e.g. an action that
     * starts a runtime workflow) records here which step activation created this instance, and
     * E.2.1's unique index makes that creation exactly-once. In Solo v1 sub-workflows are step rows
     * of the SAME instance (no separate workflow_instance) and v1 has no action that creates a run,
     * so the engine never sets these columns; they are kept so the Room schema (Plan 2) and a
     * later action-backed creation path can use them without a migration.
     */
    val createdByStepInstanceId: String? = null,
    /** RESERVED, see [createdByStepInstanceId]. */
    val createdByStepStartedAt: Long? = null,
    val createdByLabel: String? = null,
)

/** step_instance (E.2.2). [contextPath] is the solo-side nesting path of the owning (child) spec. */
data class StepRow(
    val id: String,
    val instanceId: String,
    val stepOid: String,
    val contextPath: String,
    val state: String,
    val startedAt: Long?,
    val wakeAt: Long?,
    val stepParams: JsonObject,
    val nodeOid: String = "",
    val stepType: String = "",
    val error: String? = null,
    val completedAt: Long? = null,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val actionInstanceId: String? = null,
    val actionServerUri: String? = null,
    val actionInvokedOid: String? = null,
    /**
     * Store-assigned insertion sequence: set on the FIRST upsert of a row id (strictly increasing
     * per store), preserved when the same id is upserted again. The engine's READY tie-break after
     * [createdAt] (Task 7; the reference breaks ties on a random uuid). Callers pass 0.
     */
    val seq: Long = 0,
)

/** trace_entry (E.2.4). [id] is assigned by the store on append. */
data class TraceRow(
    val id: Long = 0,
    val instanceId: String,
    val stepOid: String?,
    val state: String,
    val orderIndex: Int,
    val error: String? = null,
    val afterAction: Int? = null,
    val atMs: Long,
)

/** runtime_history (E.2.5). */
data class HistoryRow(
    val instanceId: String,
    val finalState: String,
    val startingParams: JsonObject? = null,
    val outputs: JsonArray? = null,
    val id: String = "",
    val runtimeNumber: Int = 0,
    val runtimeLabel: String = "",
    val masterName: String = "",
    val masterOid: String = "",
    val masterVersion: String = "",
    val masterState: String = "",
    val startedAt: Long? = null,
    val finishedAt: Long,
    val trace: JsonArray = JsonArray(emptyList()),
    val properties: JsonObject? = null,
    val stepParams: JsonObject? = null,
    val stepNames: JsonObject? = null,
    val createdByInstanceId: String? = null,
    val createdByLabel: String? = null,
    val scheduleLabel: String? = null,
    val createdAt: Long = 0,
)

/**
 * A [HistoryRow] without its JSON columns (`trace`, `properties`, `starting_params`, `outputs`, ...): the History
 * list's row ([StoreTx.historySummaries], [StoreTx.historyByInstance]). [id] is [HistoryRow.id], the history row's own id.
 */
data class HistorySummary(
    val id: String,
    val instanceId: String,
    val runtimeLabel: String,
    val masterOid: String,
    val masterName: String,
    val masterVersion: String,
    val masterState: String,
    val finalState: String,
    val startedAt: Long?,
    val finishedAt: Long,
    val scheduleLabel: String?,
) {
    companion object {
        fun of(r: HistoryRow) = HistorySummary(
            id = r.id, instanceId = r.instanceId, runtimeLabel = r.runtimeLabel, masterOid = r.masterOid, masterName = r.masterName,
            masterVersion = r.masterVersion, masterState = r.masterState, finalState = r.finalState, startedAt = r.startedAt,
            finishedAt = r.finishedAt, scheduleLabel = r.scheduleLabel,
        )
    }
}

/** step_run (E.2.6). Insert-only; no uniqueness. */
data class StepRunRow(
    val id: String,
    val instanceId: String,
    val runtimeLabel: String,
    val stepInstanceId: String?,
    val stepOid: String,
    val stepName: String,
    val stepType: String,
    val runNumber: Int,
    val startedAt: Long?,
    val finishedAt: Long,
    val result: String,
    val error: String? = null,
    val inputParameters: JsonObject? = null,
    val outputParameters: JsonObject? = null,
    val performedByLoginName: String? = null,
    val performedByKind: String,
    val nodePath: JsonArray = JsonArray(emptyList()),
    /**
     * Solo addition: what the operator entered on the step's form, `{label: text}` in form order, whether or not a
     * field is bound to an output parameter; a password shows as dots. Null when the step took no form values.
     */
    val formValues: JsonObject? = null,
)

/**
 * step_signature (E.2.7) minus work-center / user-id columns. Solo additions (design §7.6): [method]
 * (`biometric` / `device_credential` / `device_lock`, signed rows) and the two "not checked" flags — Solo never
 * enforces the block's `requireDifferentUser` or `roleName`, so a signed row stores the authored
 * [roleName] with [differentUserEnforced] = false and [roleEnforced] = false.
 */
data class SignatureRow(
    val id: String,
    val instanceId: String,
    val runtimeNumber: Int,
    val runtimeLabel: String,
    val stepInstanceId: String?,
    val stepOid: String,
    val stepName: String,
    val signerLoginName: String,
    val signerDisplayName: String? = null,
    val roleId: String? = null,
    val roleName: String? = null,
    val operatorLoginName: String,
    val meaning: String? = null,
    val decision: String? = null,
    val outcome: String,           // signed | failed
    val failureCode: String? = null,
    val signedAt: Long,
    val supersededAt: Long? = null,
    val method: String? = null,
    val differentUserEnforced: Boolean = false,
    val roleEnforced: Boolean = false,
)

/** runtime_control_event (E.2.8). [id] assigned by the store. */
data class ControlEventRow(
    val id: Long = 0,
    val instanceId: String,
    val verb: String,              // stop | abort
    val effect: String,            // request | escalate | skip_cleanup
    val fromStatus: String,
    val toStatus: String,
    val actorKind: String,         // user | remote | system
    val actorLoginName: String? = null,
    val actorDisplayName: String? = null,
    val actorLabel: String? = null,
    val actorInstanceId: String? = null,
    val stepOid: String? = null,
    val stepName: String? = null,
    val atMs: Long,
    /** Solo addition: the operator's free-text reason for a Stop / Abort (not in the reference schema). */
    val reason: String? = null,
)

// ── Environment-tier resource registry (D.4.3-D.4.5, E.2.9 collapsed to one device-wide document) ──
//
// Standalone Solo has no work center: the registry is ONE document shared by every run on the
// device (design §5.2). A resource's identity is (environment oid, name), written as the registry
// KEY `<envOid>:<name>` — the same `<source oid>:<name>` shape a workflow-tier key has. The reference
// keys its rows by bare name within a work center; every place it says "name" for an
// environment resource, Solo uses this key. Rows mirror E.2.9's three tables; ids are
// monotonically increasing per document (the FIFO order of waiters, "oldest" for holders).
// Lists are kept in id order. Everything is plain data so Room can store the document as JSON.

/** `wc_resource`: one environment resource's live counters. */
@kotlinx.serialization.Serializable
data class EnvResourceRow(
    /** `<envOid>:<name>`. */
    val key: String,
    val envOid: String,
    val name: String,
    val resourceType: String,
    /** NULL also means "1" for shared/countable pools; readers apply `?: 1`. */
    val useLimit: Int? = null,
    val poolNames: List<String> = emptyList(),
    val availableNames: List<String> = emptyList(),
    val inUse: Int = 0,
    val description: String? = null,
    /**
     * When the count, shares or names were last changed on this device; null while they are still the imported
     * values. A same-type re-import keeps them either way (reference `78c5cb9b`); a type change resets them and this.
     */
    val capacitySetAt: Long? = null,
)

/** `wc_resource_waiter`: one queued (or granted-but-unconsumed) claim. [id] is the FIFO order. */
@kotlinx.serialization.Serializable
data class EnvWaiterRow(
    val id: Long,
    val key: String,
    val instanceId: String,
    val stepOid: String,
    /** acquire | send | receive | sync */
    val kind: String,
    val amount: Int? = null,
    val payload: String? = null,
    val granted: Boolean = false,
    val grantedName: String? = null,
    val grantedPayload: String? = null,
    val enqueuedAt: Long = 0,
)

/** `wc_resource_holder`: one hold an instance took (holds outlive the run, D.4.4). */
@kotlinx.serialization.Serializable
data class EnvHolderRow(
    val id: Long,
    val key: String,
    val instanceId: String,
    val stepOid: String,
    val amount: Int = 1,
    val heldName: String? = null,
    val acquiredAt: Long = 0,
)

/** The most recently imported definition of one environment (latest import wins, design §5.2). */
@kotlinx.serialization.Serializable
data class EnvDefinition(
    val envOid: String,
    val localId: String = "",
    val version: String = "",
    val importedAt: Long = 0,
    /** The environment's `resource_property_specifications`, as imported. */
    val resources: List<JsonObject> = emptyList(),
    /** The environment's `value_property_specifications`, as imported (the loaded values, for reference). */
    val valueProperties: List<JsonObject> = emptyList(),
    /** The environment's `action_property_specifications`, as imported. */
    val actionProperties: List<JsonObject> = emptyList(),
    /** False for a definition stored before properties were kept: its workflow has to be loaded again to show them. */
    val propertiesLoaded: Boolean = false,
)

/**
 * One live value of an environment value property (reference `wc_value_property`, keyed per environment on Solo:
 * a run sees only the values of the environments its workflow includes). [changedBy] is [VALUE_BY_DEVICE] or
 * [VALUE_BY_WORKFLOW]; null with a null [changedAt] while the value is still the loaded one.
 */
@kotlinx.serialization.Serializable
data class EnvValueRow(
    val envOid: String,
    val propertyName: String,
    val entryName: String,
    val value: String,
    val changedAt: Long? = null,
    val changedBy: String? = null,
)

const val VALUE_BY_DEVICE = "device"
const val VALUE_BY_WORKFLOW = "workflow"

/** The [EnvResourceRegistry.workflowEnvs] key of one stored workflow version. */
fun workflowEnvKey(masterOid: String, version: String, state: String): String = "$masterOid|$version|$state"

/** One operator registry verb (D.4.5), confirmed and logged. */
@kotlinx.serialization.Serializable
data class EnvRegistryLogEntry(
    val at: Long,
    val verb: String,
    val key: String,
    val actor: String? = null,
    val summary: String,
    val affectedInstanceIds: List<String> = emptyList(),
)

/** The environment-tier registry: definitions by environment oid, live rows by registry key. */
@kotlinx.serialization.Serializable
data class EnvResourceRegistry(
    val definitions: Map<String, EnvDefinition> = emptyMap(),
    val resources: Map<String, EnvResourceRow> = emptyMap(),
    val waiters: List<EnvWaiterRow> = emptyList(),
    val holders: List<EnvHolderRow> = emptyList(),
    val nextWaiterId: Long = 1,
    val nextHolderId: Long = 1,
    val log: List<EnvRegistryLogEntry> = emptyList(),
    /** Live value-property entries, in load order. */
    val values: List<EnvValueRow> = emptyList(),
    /** [workflowEnvKey] -> the oids of every environment loaded with that workflow version (inline or package file), in order. */
    val workflowEnvs: Map<String, List<String>> = emptyMap(),
)

/**
 * E.5 runtime-ID counters. The reference keeps them on `work_center`
 * (`next_runtime_number`, `runtime_seq_bucket`, `runtime_seq_next`); standalone Solo has no work
 * center, so the store holds ONE device-wide set (Task 7 ruling).
 */
data class RuntimeCounters(
    val nextRuntimeNumber: Int = 1,
    val seqBucket: String = "",
    val seqNext: Int = 1,
)
