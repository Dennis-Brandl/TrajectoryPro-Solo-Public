package com.trajectorypro.solo

import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.controls.ResumeChoice
import com.trajectorypro.solo.scheduling.controls.ResumePreview
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.enable.EnablePreview
import com.trajectorypro.solo.scheduling.masters.MasterScheduleView
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.store.MasterChangeRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleDetail
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleView
import com.trajectorypro.solo.scheduling.views.ScheduleHistorySummary
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.JsonObject

/**
 * An in-memory [ScheduleGateway] for UI tests, in the style of [FakeRunGateway]. Tests set the state the screens
 * read and the outcomes the writes return, then check the recorded calls. Nothing changes state on its own: a test
 * that wants a write to show sets the new state and calls [emitChange].
 */
class FakeScheduleGateway(@Volatile var zone: ZoneId = ZoneId.of("UTC")) : ScheduleGateway {
    // ── state the reads return ──
    val changesFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val changes = changesFlow

    @Volatile var masters: List<MasterScheduleView> = emptyList()
    /** The editor's workflow picker. */
    @Volatile var options: List<CatalogWorkflow> = emptyList()
    /** Stored versions by lineage; a lineage not set here answers its [options] row. */
    val versions = ConcurrentHashMap<String, List<CatalogWorkflow>>()
    @Volatile var runtimes: List<RuntimeScheduleView> = emptyList()
    /** The tab badge; null = count [runtimes] that need attention (as the real read does). */
    @Volatile var attentionCount: Int? = null
    /** By Master id. */
    val previews = ConcurrentHashMap<String, EnablePreview>()
    /** By Runtime id; one not set here answers "nothing missed, nothing held". */
    val resumePreviews = ConcurrentHashMap<String, ResumePreview>()
    val details = ConcurrentHashMap<String, RuntimeScheduleDetail>()
    /** History's schedule passes, newest finished first, and their records by id. */
    @Volatile var history: List<ScheduleHistorySummary> = emptyList()
    /** Thrown by [scheduleHistory] alone when set (one unreadable pass row). */
    @Volatile var historyFailure: Exception? = null
    /** Each [scheduleHistory] call's limit. */
    val historyLimits = java.util.concurrent.CopyOnWriteArrayList<Int>()
    val historyDetails = ConcurrentHashMap<String, ScheduleHistoryRow>()

    // ── outcomes ──
    /** Thrown by every read and write when set (a load failure). */
    @Volatile var failure: Exception? = null
    /** The next call of the write named by the key (`"enable"`, `"pause"`, ...) throws it, once. */
    val failNextWrite = ConcurrentHashMap<String, Exception>()
    /** What [enable] returns for a Master id. */
    @Volatile var enableResult: (String) -> RuntimeScheduleRow = { id -> runtimeRow("rs-$id", "RS-${enables.size}", id) }

    // ── recorded calls ──
    data class Resume(val id: String, val choice: ResumeChoice)
    data class Cancel(val id: String, val reason: String)
    data class Disable(val runtimeId: String, val itemId: String, val disabled: Boolean)
    data class Acknowledge(val runtimeId: String, val itemRunIds: List<String>?)
    data class Save(val id: String?, val def: ScheduleDefinition, val reason: String?)

    val enables = CopyOnWriteArrayList<String>()
    /** Each Enable sent with `replace`: the Master id and the change reason. */
    val replaces = CopyOnWriteArrayList<Pair<String, String?>>()
    val previewCalls = CopyOnWriteArrayList<String>()
    val pauses = CopyOnWriteArrayList<String>()
    val resumes = CopyOnWriteArrayList<Resume>()
    val cancels = CopyOnWriteArrayList<Cancel>()
    val removes = CopyOnWriteArrayList<String>()
    val deletedMasters = CopyOnWriteArrayList<String>()
    val disables = CopyOnWriteArrayList<Disable>()
    val acknowledges = CopyOnWriteArrayList<Acknowledge>()
    val saves = CopyOnWriteArrayList<Save>()

    /** Runs after every recorded write, with the write's name: a test sets the state the write leads to here. */
    @Volatile var afterWrite: ((String) -> Unit)? = null

    fun emitChange() { changesFlow.tryEmit(Unit) }

    private fun check() { failure?.let { throw it } }
    private fun failWrite(name: String) { failNextWrite.remove(name)?.let { throw it } }
    private fun wrote(name: String) { afterWrite?.invoke(name) }

    override suspend fun masters(): List<MasterScheduleView> { check(); return masters }
    override suspend fun master(id: String): MasterScheduleView? { check(); return masters.firstOrNull { it.id == id } }
    override suspend fun masterChanges(id: String): List<MasterChangeRow> { check(); return emptyList() }
    override suspend fun saveMaster(id: String?, def: ScheduleDefinition, reason: String?): MasterScheduleView {
        check(); failWrite("saveMaster"); saves += Save(id, def, reason)
        val revision = (masters.firstOrNull { it.id == id }?.revision ?: 0) + 1
        return MasterScheduleView(id ?: "m-new", def, revision, 0L, 0L).also { wrote("saveMaster") }
    }
    override suspend fun deleteMaster(id: String) { check(); failWrite("deleteMaster"); deletedMasters += id }
    override suspend fun workflowOptions(): List<CatalogWorkflow> { check(); return options }
    override suspend fun workflowVersions(oid: String): List<CatalogWorkflow> { check(); return versions[oid] ?: options.filter { it.oid == oid } }
    override suspend fun previewEnable(id: String): EnablePreview {
        check(); previewCalls += id
        return previews[id] ?: EnablePreview(emptyList(), zone, emptyList(), emptyList())
    }
    override suspend fun enable(id: String, replace: Boolean, reason: String?): RuntimeScheduleRow {
        check(); failWrite("enable"); enables += id
        if (replace) replaces += id to reason
        return enableResult(id)
    }
    override suspend fun runtimes(): List<RuntimeScheduleView> { check(); return runtimes }
    override suspend fun runtime(id: String): RuntimeScheduleDetail? { check(); return details[id] }
    override suspend fun resumePreview(id: String): ResumePreview {
        check(); return resumePreviews[id] ?: ResumePreview(0, false, null, null, true, emptyList())
    }
    override suspend fun pause(id: String) { check(); failWrite("pause"); pauses += id; wrote("pause") }
    override suspend fun resume(id: String, choice: ResumeChoice) { check(); failWrite("resume"); resumes += Resume(id, choice); wrote("resume") }
    override suspend fun cancel(id: String, reason: String) { check(); failWrite("cancel"); cancels += Cancel(id, reason); wrote("cancel") }
    override suspend fun remove(id: String) { check(); failWrite("remove"); removes += id; wrote("remove") }
    override suspend fun setItemDisabled(runtimeId: String, itemId: String, disabled: Boolean) {
        check(); failWrite("setItemDisabled"); disables += Disable(runtimeId, itemId, disabled); wrote("setItemDisabled")
    }
    override suspend fun acknowledge(runtimeId: String, itemRunIds: List<String>?) {
        check(); failWrite("acknowledge"); acknowledges += Acknowledge(runtimeId, itemRunIds); wrote("acknowledge")
    }
    override suspend fun needsAttentionCount(): Int { check(); return attentionCount ?: runtimes.count { it.needsAttention.any } }
    override suspend fun scheduleHistory(limit: Int): List<ScheduleHistorySummary> {
        check()
        historyLimits += limit
        historyFailure?.let { throw it }
        return history.take(limit)
    }
    override suspend fun scheduleHistoryDetail(id: String): ScheduleHistoryRow? { check(); return historyDetails[id] }
    override suspend fun scheduleHistoryBefore(finishedBefore: Long): List<com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief> {
        check()
        historyFailure?.let { throw it }
        return history.filter { it.finishedAt < finishedBefore }
            .map { com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief(it.id, it.label, it.scheduleName, it.finishedAt) }
    }

    /** Each [deleteScheduleHistory] call's ids; the passes leave [history] and a change is emitted. */
    val deletedHistory = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
    override suspend fun deleteScheduleHistory(ids: Collection<String>): Int {
        check(); failWrite("deleteScheduleHistory")
        deletedHistory += ids.toList()
        val before = history.size
        history = history.filter { it.id !in ids }
        emitChange()
        return before - history.size
    }
    override fun zone(): ZoneId = zone

    companion object {
        fun runtimeRow(id: String, label: String, masterId: String?) = RuntimeScheduleRow(
            id = id, masterScheduleId = masterId, runtimeNumber = 1, label = label, name = "Schedule", recurrence = JsonObject(emptyMap()),
            timeZone = "UTC", masterRevision = 1, status = "active", nextFireAt = null, missedFrom = null, missedTo = null,
            catchupMode = null, catchupCursor = null, catchupTo = null, enabledAt = 0L, pausedAt = null, endedAt = null, removedAt = null,
        )
    }
}
