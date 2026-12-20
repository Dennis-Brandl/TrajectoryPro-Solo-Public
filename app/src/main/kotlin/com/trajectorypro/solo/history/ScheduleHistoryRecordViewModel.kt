package com.trajectorypro.solo.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.schedule.ui.RunLink
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.views.countsOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// One completed schedule pass (Commander's ScheduleHistoryRecord.tsx / ScheduleHistoryDialog.tsx and MissionXO's
// SchedulePassDetail.tsx): what was scheduled and when, then each workflow it started with its label, times, how it
// ended and its starting values. Chained workflows sit under the run that started them. Solo deletes a
// pass from the History list (swipe), has no work center and one zone (the phone's), so the reference's Delete button
// and "Work center" line are not here.

const val PASS_FALLBACK_TITLE = "Schedule pass"
const val PASS_DESCRIPTION = "Every workflow this schedule started in one pass, with its starting values."

private val ENDING = mapOf("completed" to "Completed", "aborted" to "Aborted", "stopped" to "Stopped", "errored" to "Errored")
private val NOT_RUN = mapOf(
    "not_triggered" to "Not triggered", "skipped_disabled" to "Skipped (disabled)", "cancelled" to "Cancelled",
    "skipped_on_resume" to "Skipped on Resume", "failed_to_start" to "Failed to start", "lost" to "Lost",
)

/** A workflow's result word (`workflowResult`): its ending when it ran, else why it did not. */
fun workflowResult(status: String, finalState: String?): String =
    if (status == "finished") ENDING[finalState.orEmpty()] ?: finalState ?: "Finished" else NOT_RUN[status] ?: status

private val IN_ZONE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE MMM d, HH:mm", Locale.US)

/** schedule-format.ts `formatInZone`: "Tue Nov 17, 09:00" in [zone]. */
fun formatInZone(ms: Long, zone: ZoneId): String = IN_ZONE.format(Instant.ofEpochMilli(ms).atZone(zone))

/** One workflow of the pass. [depth]: 0 on the start list, one more per chain level. [values]: name to shown value. */
data class PassWorkflowView(
    val depth: Int,
    val chained: Boolean,
    val name: String,
    val result: String,
    val label: String?,
    /** Where the label leads: the run screen while live, else its History record; null when neither exists. */
    val link: RunLink?,
    val started: String?,
    val finished: String?,
    val detail: String?,
    val values: List<Pair<String, String>>,
)

/** [header]: label to value (Schedule, Scheduled, Ran, Result). */
data class PassView(val title: String, val header: List<Pair<String, String>>, val zoneLine: String, val workflows: List<PassWorkflowView>)

sealed interface PassLoad {
    data object Loading : PassLoad
    data object Failed : PassLoad
    data class Loaded(val view: PassView) : PassLoad
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

private fun isoMs(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

/** The screen's text for [row]; [links] by workflow instance id. Times are shown in [zone] (S2: the phone's zone). */
fun passView(row: ScheduleHistoryRow, zone: ZoneId, links: Map<String, RunLink?> = emptyMap()): PassView {
    val at = { ms: Long? -> ms?.let { formatInZone(it, zone) } ?: "—" }
    val origin = when (row.origin) {
        "on_time" -> ""
        "late" -> " (started late)"
        else -> " (started on Resume)"
    }
    val rows = row.workflows.filterIsInstance<JsonObject>()
    val parentOf = rows.associate { (it.text("runId") ?: "") to it.text("parentRunId") }
    fun depthOf(w: JsonObject): Int {
        var depth = 0
        var p = w.text("parentRunId")
        while (p != null && depth < 16) { depth++; p = parentOf[p] }
        return depth
    }
    val workflows = rows.map { w ->
        val status = w.text("status").orEmpty()
        val instanceId = w.text("workflowInstanceId")
        val chained = w.text("parentRunId") != null
        val version = w.text("version")
        val values = (w["startingValues"] as? JsonObject)?.entries?.map { (k, v) ->
            // R18: a JSON-null value is "" (shown as "—"), never the text "null".
            k to (if (v is JsonNull) "" else (v as? JsonPrimitive)?.content ?: v.toString()).ifEmpty { "—" }
        }.orEmpty()
        PassWorkflowView(
            depth = depthOf(w),
            chained = chained,
            name = (if (chained) "↳ " else "") + w.text("name").orEmpty() + (version?.let { " v$it" } ?: ""),
            result = workflowResult(status, w.text("finalState")),
            label = w.text("runtimeLabel"),
            link = instanceId?.let { links[it] },
            started = isoMs(w.text("startedAt"))?.let { "Started ${formatInZone(it, zone)}" },
            finished = isoMs(w.text("finishedAt"))?.takeIf { status == "finished" }?.let { "Finished ${formatInZone(it, zone)}" },
            detail = w.text("detail"),
            values = values,
        )
    }
    return PassView(
        title = passTitle(row.label, row.occurrenceNumber),
        header = listOf(
            "Schedule" to row.scheduleName,
            "Scheduled" to at(row.scheduledAt) + origin,
            "Ran" to "${at(row.firedAt)} to ${at(row.finishedAt)} (${durationText(row.firedAt, row.finishedAt)})",
            "Result" to passOutcome(countsOf(row.workflows)),
        ),
        zoneLine = "Times are in ${zone.id}.",
        workflows = workflows,
    )
}

/**
 * The pass record (`history-pass/{passId}`), read once: a pass is written when it is complete and never changes.
 * [runLink] resolves each run label (as the Runtime detail's), [zone] the zone times are shown in.
 */
class ScheduleHistoryRecordViewModel(
    private val schedules: ScheduleGateway,
    private val passId: String,
    private val runLink: suspend (instanceId: String) -> RunLink?,
    private val zone: () -> ZoneId,
) : ViewModel() {
    private val _load = MutableStateFlow<PassLoad>(PassLoad.Loading)
    val load: StateFlow<PassLoad> = _load

    init {
        viewModelScope.launch {
            _load.value = try {
                val row = schedules.scheduleHistoryDetail(passId)
                if (row == null) PassLoad.Failed else {
                    val ids = row.workflows.filterIsInstance<JsonObject>().mapNotNull { it.text("workflowInstanceId") }.distinct()
                    val links = ids.associateWith { id ->
                        try { runLink(id) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                            Log.e(TAG, "run link failed", e); null // the label stays plain text
                        }
                    }
                    PassLoad.Loaded(passView(row, zone(), links))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "pass read failed", e)
                PassLoad.Failed
            }
        }
    }

    class Factory(
        private val schedules: ScheduleGateway,
        private val passId: String,
        private val runLink: suspend (instanceId: String) -> RunLink?,
        private val zone: () -> ZoneId = schedules::zone,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            ScheduleHistoryRecordViewModel(schedules, passId, runLink, zone) as T
    }

    private companion object { const val TAG = "SchedulePass" }
}
