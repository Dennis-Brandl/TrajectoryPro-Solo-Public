package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.spec.ChildWorkflowExport
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import java.time.ZoneId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Engine-wide collaborators handed to every unit of work (reference `EngineDeps`). */
internal class EngineDeps(
    val clock: EngineClock,
    val scripts: ScriptRunner,
    val actions: ActionGateway,
    val zone: ZoneId,
    /** Conformance only (reference `deps.harnessInitialProperties`); null in production. */
    val harnessInitialProperties: Map<String, String>?,
    /** Per-unit flag (each unit builds its own deps): set when the unit stores a `wake_at`; the engine fires `onWake` after that unit's transaction returns. */
    val wakeStored: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
) {
    fun now(): Long = clock.nowMs()
}

/** Instance status vocabulary (C.1.1) and the classes the engine tests. */
object InstanceStatus {
    const val PENDING = "pending"
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val COMPLETED = "completed"
    const val ABORTED = "aborted"
    const val ERRORED = "errored"
    const val STOPPED = "stopped"

    /** operator-cleanup.ts `RUNNING_LIKE_STATUSES`. */
    val RUNNING_LIKE = setOf(RUNNING, "stopping_cleanup", "aborting_cleanup")
    val TERMINAL = setOf(COMPLETED, ABORTED, ERRORED, STOPPED)

    /** Every status the engine writes on an instance row (C.1.1, control.ts transitional states included). */
    val ALL = setOf(PENDING, QUEUED, RUNNING, "pausing", "paused", "resuming", "stopping", "aborting") + RUNNING_LIKE + TERMINAL

    /** Not terminal: the instance still holds its library entry. Derived, so a status added to [ALL] is live by default. */
    val LIVE = ALL - TERMINAL
    fun isRunningLike(status: String) = status in RUNNING_LIKE
}

/** step_instance row states (C.2.1). */
object StepState {
    const val READY = "READY"
    const val EXECUTING = "EXECUTING"
    const val WAITING_USER = "WAITING_USER"
    const val WAITING_ACTION = "WAITING_ACTION"
    const val WAITING_GATE = "WAITING_GATE"
    const val WAITING_PROPERTIES = "WAITING_PROPERTIES"
    const val WAITING_SCRIPT = "WAITING_SCRIPT"
    const val PAUSED = "PAUSED"
    const val COMPLETED = "COMPLETED"
    const val ERRORED = "ERRORED"
    const val ABORTED = "ABORTED"
    const val CANCELLED = "CANCELLED"

    /** transition.ts `TERMINAL_STEP_STATES`. */
    val TERMINAL = setOf(COMPLETED, ERRORED, ABORTED, CANCELLED)
    fun isTerminal(s: String) = s in TERMINAL
}

/** Who performed the step completing in this transaction (context.ts `stepRunActor`). */
internal data class StepRunActor(val stepOid: String, val loginName: String?)

/** The form values submitted for the step completing in this transaction (Solo: shown in History). */
internal data class StepRunForm(val stepOid: String, val values: Map<String, kotlinx.serialization.json.JsonElement>)

/** types.ts `ChildWorkflowExport` viewed as a workflow spec (the TS type extends it). */
internal fun ChildWorkflowExport.asSpec(): MasterWorkflowSpecification = MasterWorkflowSpecification(
    localId = localId, oid = oid, description = description, version = version, lastModifiedDate = lastModifiedDate,
    schemaVersion = schemaVersion, state = state, displayStyle = displayStyle, steps = steps, connections = connections,
    trySpecifications = trySpecifications, startingParameterSpecifications = startingParameterSpecifications,
    outputParameterSpecifications = outputParameterSpecifications, valuePropertySpecifications = valuePropertySpecifications,
    resourceCommandSpecifications = resourceCommandSpecifications, resourcePropertySpecifications = resourcePropertySpecifications,
    environmentSpecifications = environmentSpecifications, children = children, viewport = viewport,
).also { it.raw = raw }

internal fun MasterWorkflowSpecification.childSpecs(): List<MasterWorkflowSpecification> =
    children?.map { it.asSpec() } ?: emptyList()

/** context.ts `findSpecByOid`: this spec or any nested child, at any depth. */
internal fun findSpecByOid(spec: MasterWorkflowSpecification, oid: String): MasterWorkflowSpecification? {
    if (spec.oid == oid) return spec
    for (child in spec.childSpecs()) findSpecByOid(child, oid)?.let { return it }
    return null
}

/** context.ts `findStepInSpec`: the OWNING spec and the step definition. */
internal fun findStepInSpec(spec: MasterWorkflowSpecification, stepOid: String): Pair<MasterWorkflowSpecification, MasterWorkflowStep>? {
    spec.steps.firstOrNull { it.oid == stepOid }?.let { return spec to it }
    for (child in spec.childSpecs()) findStepInSpec(child, stepOid)?.let { return it }
    return null
}

/** context.ts `collectStepNames`: oid -> local_id for every step of the tree. */
internal fun collectStepNames(spec: MasterWorkflowSpecification, into: LinkedHashMap<String, String> = LinkedHashMap()): LinkedHashMap<String, String> {
    for (s in spec.steps) into[s.oid] = s.localId
    for (child in spec.childSpecs()) collectStepNames(child, into)
    return into
}

/** Spec-oid path from the root down to [nodeOid], joined by `/` ([StepRow.contextPath]). */
internal fun contextPathOf(root: MasterWorkflowSpecification, nodeOid: String): String {
    fun walk(s: MasterWorkflowSpecification, acc: List<String>): List<String>? {
        val here = acc + s.oid
        if (s.oid == nodeOid) return here
        for (c in s.childSpecs()) walk(c, here)?.let { return it }
        return null
    }
    return (walk(root, emptyList()) ?: listOf(nodeOid)).joinToString("/")
}

internal fun JsonObject.with(key: String, value: JsonElement): JsonObject = JsonObject(LinkedHashMap(this).apply { put(key, value) })
internal fun JsonObject.without(key: String): JsonObject = if (key in this) JsonObject(this - key) else this
internal fun String?.json(): JsonElement = this?.let { JsonPrimitive(it) } ?: JsonNull

/**
 * Port of context.ts `WorkflowContext`: the live working set of ONE instance for ONE unit of
 * work (one store transaction). Built fresh by [openContext] from the instance row, flushed back
 * by [persist], never held across transactions.
 *
 * The root owns [state] (EngineState), the id and the transaction; a child "view" (Task 13,
 * WORKFLOW PROXY) shares those by reference and differs in [spec] (its own steps/connections) and
 * [props] (its own PropertyStore, stored in `engine_state.childProperties`). Views are memoized per
 * spec oid ([contextForNode]) so every caller sees one PropertyStore instance per child.
 *
 * Every store write goes through [tx]. Mutating the immutable [EngineState] is `state = state.copy(..)`
 * via [updateState]; views read and write the root's copy.
 */
internal class WorkflowContext private constructor(
    val tx: StoreTx,
    val deps: EngineDeps,
    val id: String,
    val spec: MasterWorkflowSpecification,
    val isRoot: Boolean,
    private val rootRef: WorkflowContext?,
    val props: PropertyStore,
    initialState: EngineState,
    /** Resource managers of this unit of work; a view shares its root's by reference. */
    val res: ResourceRuntime,
) {
    init { props.bindDeclaredNames(spec) }

    val root: WorkflowContext get() = rootRef ?: this

    private var ownState: EngineState = initialState
    var state: EngineState
        get() = if (isRoot) ownState else root.state
        set(v) { if (isRoot) ownState = v else root.state = v }

    inline fun updateState(f: EngineState.() -> EngineState) { state = state.f() }

    private val viewCache: LinkedHashMap<String, WorkflowContext> = rootRef?.viewCache ?: LinkedHashMap()

    /** transition.ts drainCascade's per-context FIFO (reference `completionQueue`). */
    val cascadeQueue: ArrayDeque<String> = ArrayDeque()
    var cascadeDraining = false
    /** Transaction-wide activation count; read and written on [root] only. */
    var cascadeActivationCount = 0
    /** Set when this context's subtree was torn down mid-transition (never on the root). */
    var dead = false
    /** Read and written on [root] only. */
    var stepRunActor: StepRunActor? = null
    /** Read and written on [root] only. */
    var stepRunForm: StepRunForm? = null

    /** `engine_state.orderCounters` key: the spec oid, or `__unknown__` when the spec has none. */
    val counterKey: String
        get() = when (val o = spec.raw["oid"]) {
            null, is JsonNull -> if (spec.raw.isEmpty() && spec.oid.isNotEmpty()) spec.oid else "__unknown__"
            is JsonPrimitive -> o.content
            else -> o.toString()
        }

    fun now(): Long = deps.now()

    /** context.ts `contextForNode`: the root for its own oid, else a memoized child view. */
    fun contextForNode(nodeOid: String): WorkflowContext {
        if (nodeOid == root.spec.oid) return root
        root.viewCache[nodeOid]?.let { return it }
        val childSpec = findSpecByOid(root.spec, nodeOid)
            ?: error("engine v1: no spec found for node \"$nodeOid\" in instance $id")
        val childProps = PropertyStore.fromJson(root.state.childProperties[nodeOid] as? JsonObject)
        val view = WorkflowContext(tx, deps, id, childSpec, false, root, childProps, EngineState(), root.res)
        childProps.attachShared(root.res.sharedValues?.tier) // context.ts: a view shares the root's tier by reference
        root.viewCache[nodeOid] = view
        return view
    }

    /** context.ts `dropCachedView`. */
    fun dropCachedView(nodeOid: String) {
        root.viewCache.remove(nodeOid)?.dead = true
    }

    /** context.ts `findStep`: the step anywhere in the tree with the context that owns it. */
    fun findStep(stepOid: String): Pair<WorkflowContext, MasterWorkflowStep>? {
        val (owning, def) = findStepInSpec(root.spec, stepOid) ?: return null
        return contextForNode(owning.oid) to def
    }

    fun stepDef(stepOid: String): MasterWorkflowStep? = spec.steps.firstOrNull { it.oid == stepOid }

    /** context.ts `syncChildProps`. */
    fun syncChildProps() {
        if (isRoot) return
        root.updateState { copy(childProperties = childProperties.with(spec.oid, props.toJson())) }
    }

    // ── step rows (lookups are by (instance, step_oid) alone — C.2.1) ──

    fun rows(): List<StepRow> = tx.steps(id)
    fun row(stepOid: String): StepRow? = tx.steps(id).firstOrNull { it.stepOid == stepOid }

    /** Re-read the row by id and write `f(row)` back (no-op when it is gone). */
    fun updateRow(rowId: String, f: StepRow.() -> StepRow) {
        val cur = tx.steps(id).firstOrNull { it.id == rowId } ?: return
        tx.upsertStep(cur.f())
    }

    fun instanceRow(): InstanceRow = tx.instance(id) ?: error("no workflow_instance $id")

    /**
     * context.ts `persist`: write engine_state + property_store + updated_at back. Never touches
     * status/final_state/completed_at ([settleTerminal] owns those). Root only. Writes the
     * environment tier back to the registry first ([writeBackEnvTier]) and serializes the
     * workflow-tier manager into `engine_state.resources` (never the environment manager).
     */
    fun persist() {
        check(isRoot) { "WorkflowContext.persist() must only be called on the root context — call syncChildProps() on a child view instead" }
        for (v in viewCache.values) v.syncChildProps()
        flushSharedValues(this)
        writeBackEnvTier(this)
        updateState { copy(resources = res.resources?.toJson()) }
        val row = instanceRow()
        tx.updateInstance(row.copy(engineState = state.toJson(), propertyStore = props.toJson(), updatedAt = now()))
    }

    companion object {
        /**
         * context.ts `openContext`. A spec the model cannot decode still yields a context (with an
         * empty spec carrying the raw oid) so the start path can record the validator's ERRORED
         * trace exactly as the reference does for an invalid spec.
         */
        fun open(tx: StoreTx, row: InstanceRow, deps: EngineDeps): WorkflowContext {
            val spec = try {
                SpecJson.parseElement(row.specJson)
            } catch (e: Exception) {
                MasterWorkflowSpecification(oid = (row.specJson["oid"] as? JsonPrimitive)?.content ?: "").also { it.raw = row.specJson }
            }
            val ctx = WorkflowContext(
                tx, deps, row.id, spec, true, null, PropertyStore.fromJson(row.propertyStore),
                EngineState.fromJson(row.engineState), ResourceRuntime(),
            )
            ctx.res.resources = ctx.state.resources?.let { InMemoryResourceManager.fromJson(it) }
            ctx.res.envScope = collectEnvironmentScope(spec)
            hydrateEnvTier(ctx)
            hydrateSharedValues(ctx, row)
            return ctx
        }
    }
}
