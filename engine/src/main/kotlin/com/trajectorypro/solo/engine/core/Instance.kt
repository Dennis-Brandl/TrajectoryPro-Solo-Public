package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.validation.Validator
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of core/instance.ts (instance start, C.1.4) and of the create half of mission-control-db
// `createRuntimeWorkflow` (C.1.2 "(insert) -> pending | queued", E.5 identity).

private val EMPTY = JsonObject(emptyMap())

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Insert a new instance row: `queued` (create-and-start) or `pending` (create only). */
internal fun insertNewInstance(
    tx: StoreTx, deps: EngineDeps, spec: JsonObject, startingParams: Map<String, String>, start: Boolean, triggeredBy: String,
    scheduleItemRunId: String? = null, scheduleLabel: String? = null,
): String {
    val now = deps.now()
    val identity = RuntimeIds.allocate(tx, now, deps.zone)
    val oid = spec.str("oid") ?: ""
    val row = InstanceRow(
        id = UUID.randomUUID().toString(),
        runtimeLabel = identity.runtimeLabel,
        masterOid = oid,
        masterName = spec.str("local_id") ?: oid,
        masterVersion = spec.str("version") ?: "1.0.0",
        masterState = spec.str("state") ?: "Approved",
        status = if (start) InstanceStatus.QUEUED else InstanceStatus.PENDING,
        triggeredBy = triggeredBy,
        specJson = spec,
        startingParams = if (startingParams.isEmpty()) null else JsonObject(startingParams.mapValues { JsonPrimitive(it.value) }),
        propertyStore = EMPTY,
        engineState = EMPTY,
        queuedAt = if (start) now else null,
        startedAt = null,
        endedAt = null,
        updatedAt = now,
        scheduleItemRunId = scheduleItemRunId,
        scheduleLabel = scheduleLabel,
        createdAt = now,
        runtimeNumber = identity.runtimeNumber,
    )
    return tx.insertInstance(row)
}

/**
 * The acquire half of `acquireQueuedRuntimeWorkflows` (C.1.2 `queued -> running`, stamping
 * `started_at`) followed by instance.ts `startInstanceFromQueued` (C.1.4), in ONE transaction.
 */
internal fun acquireAndStart(tx: StoreTx, deps: EngineDeps, queued: InstanceRow) {
    val now = deps.now()
    val acquired = queued.copy(status = InstanceStatus.RUNNING, startedAt = now, updatedAt = now)
    tx.updateInstance(acquired)
    startInstanceFromQueued(tx, deps, acquired)
}

/**
 * instance.ts `startInstanceFromQueued`. The context opens with EMPTY engine_state/property_store
 * (whatever the queued row carried — e.g. `startAttempts` — is discarded; the first persist
 * overwrites the column).
 */
internal fun startInstanceFromQueued(tx: StoreTx, deps: EngineDeps, acquired: InstanceRow) {
    val ctx = WorkflowContext.open(tx, acquired.copy(engineState = EMPTY, propertyStore = EMPTY), deps)

    val validation = Validator.validate(acquired.specJson)
    if (!validation.valid) {
        ctx.recordTrace(null, TraceState.ERRORED, null, validation.errorMessage ?: validation.errorCode ?: "invalid workflow specification")
        ctx.persist()
        settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED)
        return
    }
    for (w in validation.warnings) ctx.recordTrace(null, TraceState.WARNING, null, w.message)

    val spec = ctx.spec
    ctx.props.initializeFromWorkflow(spec)
    deps.harnessInitialProperties?.let { ctx.props.initializeFromSetup(it) }
    ctx.props.initializeStartingParameters(
        spec.startingParameterSpecifications,
        acquired.startingParams?.mapValues { JsValues.stringOf(it.value) },
    )

    // Workflow-tier resource manager init + registration (instance.ts:83-106). The harness
    // `setup.resources` registration is not ported: no conformance fixture carries it.
    initWorkflowResources(ctx)

    val startStep = spec.steps.firstOrNull { it.canonical() == StepType.START.wire }
    if (startStep == null) {
        ctx.recordTrace(null, TraceState.ERRORED, null, "No START step found despite passing validation")
        ctx.persist()
        settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED)
        return
    }

    // START auto-completes immediately and never gets a step_instance row.
    ctx.recordTrace(startStep.oid, TraceState.COMPLETED)

    // Narrow catch around the cascade only (instance.ts C2-for-instance-start): a step that can
    // never activate settles the instance errored here instead of rolling back to `queued`.
    val settled = try {
        drainCascade(ctx, listOf(startStep.oid))
    } catch (e: Exception) {
        try {
            val message = e.message ?: e.toString()
            ctx.recordTrace(null, TraceState.ERRORED, null, message)
            ctx.recordFailedActiveRuns(message)
            forceNonTerminalRowsErrored(ctx, message, clearWake = false)
            ctx.persist()
            settleTerminal(ctx, InstanceStatus.ERRORED, InstanceStatus.ERRORED)
            return
        } catch (recoveryErr: Exception) {
            throw StartRecoveryFailedError(recoveryErr)
        }
    }
    if (settled) return

    settleIfComplete(ctx, ctx.spec.oid)
    ctx.persist()
}

/** The give-up paths' bulk UPDATE: every non-terminal row -> ERRORED with [message]. */
internal fun forceNonTerminalRowsErrored(ctx: WorkflowContext, message: String, clearWake: Boolean) {
    val now = ctx.now()
    for (r in ctx.root.rows()) {
        if (StepState.isTerminal(r.state)) continue
        ctx.tx.upsertStep(r.copy(
            state = StepState.ERRORED, error = message, completedAt = now, updatedAt = now,
            wakeAt = if (clearWake) null else r.wakeAt,
        ))
    }
}
