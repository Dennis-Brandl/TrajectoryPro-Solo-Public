package com.trajectorypro.solo.schedule

import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import com.trajectorypro.solo.scheduling.controls.acknowledgeRuntimeItems
import com.trajectorypro.solo.scheduling.controls.cancelRuntimeSchedule
import com.trajectorypro.solo.scheduling.controls.getResumePreview
import com.trajectorypro.solo.scheduling.controls.pauseRuntimeSchedule
import com.trajectorypro.solo.scheduling.controls.removeRuntimeSchedule
import com.trajectorypro.solo.scheduling.controls.resumeRuntimeSchedule
import com.trajectorypro.solo.scheduling.controls.setRuntimeItemDisabled
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.enable.EnablePreview
import com.trajectorypro.solo.scheduling.enable.enableMasterSchedule
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.masters.createMasterSchedule
import com.trajectorypro.solo.scheduling.masters.deleteMasterSchedule
import com.trajectorypro.solo.scheduling.masters.getMasterSchedule
import com.trajectorypro.solo.scheduling.masters.listMasterScheduleChanges
import com.trajectorypro.solo.scheduling.masters.listMasterSchedules
import com.trajectorypro.solo.scheduling.masters.replaceMasterSchedule
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.ports.ScheduleCatalog
import com.trajectorypro.solo.scheduling.store.MasterChangeRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleDetail
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleView
import com.trajectorypro.solo.scheduling.views.ScheduleHistorySummary
import com.trajectorypro.solo.scheduling.views.getRuntimeSchedule
import com.trajectorypro.solo.scheduling.views.listRuntimeSchedules
import com.trajectorypro.solo.scheduling.views.scheduleHistorySummaries
import com.trajectorypro.solo.scheduling.views.deleteScheduleHistories
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import com.trajectorypro.solo.scheduling.enable.previewEnable as previewEnableTx
import com.trajectorypro.solo.scheduling.views.needsAttentionCount as needsAttentionCountTx
import com.trajectorypro.solo.scheduling.views.scheduleHistoryDetail as scheduleHistoryDetailTx

/** What the schedule screens call. [RuntimeScheduleGateway] implements it; UI tests use a fake. Problems throw `ScheduleError`. */
interface ScheduleGateway {
    /** = RunGateway.changes: emits after every engine or schedule write and every wake. */
    val changes: Flow<Unit>
    suspend fun masters(): List<MasterScheduleView>
    suspend fun master(id: String): MasterScheduleView?
    suspend fun masterChanges(id: String): List<MasterChangeRow>
    /** Creates ([id] null; [reason] null records "Initial version") or replaces (a [reason] is required). */
    suspend fun saveMaster(id: String?, def: ScheduleDefinition, reason: String?): MasterScheduleView
    suspend fun deleteMaster(id: String)
    /** The editor's picker: one workflow per library lineage. */
    suspend fun workflowOptions(): List<CatalogWorkflow>
    /** Every stored version of the lineage [oid], for pinning one in the editor. */
    suspend fun workflowVersions(oid: String): List<CatalogWorkflow>
    suspend fun previewEnable(id: String): EnablePreview
    /** Enable; with [replace], a copy that is on is cancelled in the same step ([reason]: the change reason, if any). */
    suspend fun enable(id: String, replace: Boolean = false, reason: String? = null): RuntimeScheduleRow
    suspend fun runtimes(): List<RuntimeScheduleView>
    suspend fun runtime(id: String): RuntimeScheduleDetail?
    suspend fun resumePreview(id: String): ResumePreview
    suspend fun pause(id: String)
    suspend fun resume(id: String, choice: ResumeChoice)
    suspend fun cancel(id: String, reason: String)
    suspend fun remove(id: String)
    suspend fun setItemDisabled(runtimeId: String, itemId: String, disabled: Boolean)
    suspend fun acknowledge(runtimeId: String, itemRunIds: List<String>?)
    suspend fun needsAttentionCount(): Int
    /** The newest [limit] passes, newest finished first. */
    suspend fun scheduleHistory(limit: Int): List<ScheduleHistorySummary>
    suspend fun scheduleHistoryDetail(id: String): ScheduleHistoryRow?
    /** Every pass that finished before [finishedBefore] (epoch ms), as History's search needs it. */
    suspend fun scheduleHistoryBefore(finishedBefore: Long): List<ScheduleHistoryBrief>
    /** Delete these passes from History; unknown ids are ignored. Returns how many were deleted. */
    suspend fun deleteScheduleHistory(ids: Collection<String>): Int
    /** The phone's zone the scheduler computes in (S2). */
    fun zone(): ZoneId
}

/**
 * [ScheduleGateway] over the app's [EngineRuntime]: every write (Master edits, Enable, controls) is one
 * schedule unit on the engine thread ([EngineRuntime.scheduleWrite], single writer); reads run on IO
 * ([EngineRuntime.scheduleRead]). [catalog] resolves library workflows (S1). [actor] is who the
 * person is (S3): the Settings signer name, or "You" when blank.
 */
class RuntimeScheduleGateway(
    private val runtime: EngineRuntime,
    private val catalog: ScheduleCatalog,
    private val actor: suspend () -> ScheduleActor,
) : ScheduleGateway {
    override val changes: Flow<Unit> get() = runtime.changes

    override suspend fun masters(): List<MasterScheduleView> = runtime.scheduleRead { listMasterSchedules() }
    override suspend fun master(id: String): MasterScheduleView? = runtime.scheduleRead { getMasterSchedule(id) }
    override suspend fun masterChanges(id: String): List<MasterChangeRow> = runtime.scheduleRead { listMasterScheduleChanges(id) }

    override suspend fun saveMaster(id: String?, def: ScheduleDefinition, reason: String?): MasterScheduleView {
        val a = actor()
        return runtime.scheduleWrite { now ->
            if (id == null) createMasterSchedule(def, a, reason, now)
            else replaceMasterSchedule(id, def, a, reason ?: "", now) // a blank reason is refused (CONFIRMATION_REQUIRED)
        }
    }

    override suspend fun deleteMaster(id: String) {
        val a = actor()
        runtime.scheduleWrite { now -> deleteMasterSchedule(id, a, now) }
    }

    override suspend fun workflowOptions(): List<CatalogWorkflow> = withContext(Dispatchers.IO) { catalog.options() }
    override suspend fun workflowVersions(oid: String): List<CatalogWorkflow> = withContext(Dispatchers.IO) { catalog.versions(oid) }

    override suspend fun previewEnable(id: String): EnablePreview =
        runtime.scheduleRead { now -> previewEnableTx(id, catalog, runtime.zone(), now) }

    override suspend fun enable(id: String, replace: Boolean, reason: String?): RuntimeScheduleRow {
        val a = actor()
        return runtime.scheduleWrite { now -> enableMasterSchedule(id, catalog, runtime.zone(), a, now, replace, reason) }
    }

    override suspend fun runtimes(): List<RuntimeScheduleView> = runtime.scheduleRead { listRuntimeSchedules() }
    override suspend fun runtime(id: String): RuntimeScheduleDetail? = runtime.scheduleRead { getRuntimeSchedule(id, catalog) }
    override suspend fun resumePreview(id: String): ResumePreview = runtime.scheduleRead { now -> getResumePreview(id, runtime.zone(), now) }

    override suspend fun pause(id: String) = control { a, now -> pauseRuntimeSchedule(id, a, now) }

    override suspend fun resume(id: String, choice: ResumeChoice) = control { a, now ->
        resumeRuntimeSchedule(id, choice, runtime.zone(), a, now)
        Unit
    }

    override suspend fun cancel(id: String, reason: String) = control { a, now -> cancelRuntimeSchedule(id, reason, a, now) }
    override suspend fun remove(id: String) = control { a, now -> removeRuntimeSchedule(id, a, now) }

    override suspend fun setItemDisabled(runtimeId: String, itemId: String, disabled: Boolean) =
        control { a, now -> setRuntimeItemDisabled(runtimeId, itemId, disabled, a, now) }

    override suspend fun acknowledge(runtimeId: String, itemRunIds: List<String>?) = control { a, now ->
        acknowledgeRuntimeItems(runtimeId, itemRunIds, a, now)
        Unit
    }

    override suspend fun needsAttentionCount(): Int = runtime.scheduleRead { needsAttentionCountTx() }
    override suspend fun scheduleHistory(limit: Int): List<ScheduleHistorySummary> = runtime.scheduleRead { scheduleHistorySummaries(limit) }
    override suspend fun scheduleHistoryDetail(id: String): ScheduleHistoryRow? = runtime.scheduleRead { scheduleHistoryDetailTx(id) }

    override suspend fun scheduleHistoryBefore(finishedBefore: Long): List<ScheduleHistoryBrief> =
        runtime.scheduleRead { scheduleHistoryBefore(finishedBefore) }

    override suspend fun deleteScheduleHistory(ids: Collection<String>): Int = runtime.scheduleWrite { deleteScheduleHistories(ids) }

    override fun zone(): ZoneId = runtime.zone()

    private suspend fun control(block: ScheduleTx.(ScheduleActor, Long) -> Unit) {
        val a = actor()
        runtime.scheduleWrite { now -> block(a, now) }
    }

    companion object {
        /** S3: the actor name when the Settings signer name is blank. */
        const val DEFAULT_ACTOR_NAME = "You"

        fun actorNamed(signerName: String): ScheduleActor = ScheduleActor.User(signerName.trim().ifEmpty { DEFAULT_ACTOR_NAME })
    }
}

/**
 * The Plan 6 library delete guard: the label of the first (lowest `RS-n`) active or paused Runtime
 * Schedule with an item on library master [masterId], or null when none uses it.
 */
fun ScheduleTx.liveScheduleUsing(masterId: Long): String? =
    runtimes().filter { it.status in RuntimeScheduleStatus.LIVE }
        .sortedBy { it.runtimeNumber }
        .firstOrNull { r -> runtimeItems(r.id).any { it.libraryMasterId == masterId } }
        ?.label
