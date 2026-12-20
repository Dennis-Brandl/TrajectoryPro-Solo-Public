package com.trajectorypro.solo.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.trajectorypro.solo.engine.core.HistoryQuery
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.search.matches
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.running.statusWord
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief
import com.trajectorypro.solo.scheduling.views.ScheduleHistorySummary
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The newest runs the list shows (design call P12). */
const val HISTORY_CAP = 500

/** The Result chips; [finalState] is what the engine filters on (null = any). */
enum class ResultFilter(val tag: String, val label: String, val finalState: String?) {
    ALL("all", "All results", null),
    COMPLETED("completed", "Completed", "completed"),
    FAILED("errored", "Failed", "errored"),
    STOPPED("stopped", "Stopped", "stopped"),
    ABORTED("aborted", "Aborted", "aborted"),
}

/** The category chips: everything, runs of lineages in no category, or one category. */
sealed interface CategoryChoice {
    data object All : CategoryChoice
    data object Uncategorized : CategoryChoice
    data class Only(val id: Long) : CategoryChoice
}

/** One list row, already formatted: a workflow run or a schedule pass (design 2026-11-08 §12c). */
sealed interface HistoryEntry {
    /** The list key, unique across both kinds. */
    val key: String
}

/** A workflow run. [scheduleLabel]: `RS-12 / occurrence 7` for a scheduled run (S9), else null. */
data class HistoryRowView(val id: String, val title: String, val result: String, val meta: String, val scheduleLabel: String? = null) : HistoryEntry {
    override val key: String get() = "h:$id"
}

/** A completed schedule pass (MissionXO's HistoryList pass row): [problems] colours [result]; [passTitle] is `RS-3 pass 2`. */
data class PassRowView(
    val id: String, val title: String, val result: String, val meta: String, val problems: Boolean, val passTitle: String,
) : HistoryEntry {
    override val key: String get() = "p:$id"
}

/** How a delete ended. [PARTLY_REMOVED]: the runs went, then the passes failed (two stores, two writes). */
enum class DeleteOutcome { DONE, NOTHING_REMOVED, PARTLY_REMOVED }

data class DayGroup(val label: String, val rows: List<HistoryEntry>)

sealed interface HistoryLoad {
    data object Loading : HistoryLoad
    data object Failed : HistoryLoad
    /** [capped]: the engine had more than [HISTORY_CAP] runs for the result filter. */
    data class Loaded(val groups: List<DayGroup>, val capped: Boolean) : HistoryLoad
}

/** What the engine returned for the current result filter. */
private sealed interface Fetched {
    data object Pending : Fetched
    data object Failed : Fetched
    /**
     * [filter] is the result filter these summaries were fetched for; [passes] are the schedule passes kept beside
     * them (none under a Result filter, §12c).
     */
    data class Ok(
        val filter: ResultFilter,
        val summaries: List<HistorySummary>,
        val capped: Boolean,
        val passes: List<ScheduleHistorySummary> = emptyList(),
    ) : Fetched
}

/** "3 completed", "2 completed, 1 with problems, 2 not started" (Commander's ScheduleHistoryRecord `passOutcome`). */
fun passOutcome(counts: Map<String, Int>): String {
    val parts = mutableListOf("${counts["completed"] ?: 0} completed")
    val problems = counts["problems"] ?: 0
    val notStarted = counts["notStarted"] ?: 0
    if (problems > 0) parts += "$problems with problems"
    if (notStarted > 0) parts += "$notStarted not started"
    return parts.joinToString(", ")
}

/** "RS-3 pass 2" (`passTitle`; Run Once is not in Solo, S10). */
fun passTitle(label: String, occurrenceNumber: Int): String = "$label pass $occurrenceNumber"

/**
 * The newest [HISTORY_CAP] of [runs] and [passes] together, newest finished first (§12c: one list). [runsCapped]: the
 * engine had more runs than it returned. Returns the kept runs, the kept passes and whether anything was cut.
 */
fun mergeNewest(
    runs: List<HistorySummary>,
    passes: List<ScheduleHistorySummary>,
    runsCapped: Boolean,
): Triple<List<HistorySummary>, List<ScheduleHistorySummary>, Boolean> {
    if (runs.size + passes.size <= HISTORY_CAP) return Triple(runs, passes, runsCapped)
    val cut = (runs.map { it.finishedAt } + passes.map { it.finishedAt }).sortedDescending()[HISTORY_CAP - 1]
    // Everything finished after the cut stays; ties at the cut fill the rest, runs first.
    val keptRuns = runs.filter { it.finishedAt > cut }.toMutableList()
    val keptPasses = passes.filter { it.finishedAt > cut }.toMutableList()
    var room = HISTORY_CAP - keptRuns.size - keptPasses.size
    for (r in runs.filter { it.finishedAt == cut }) if (room-- > 0) keptRuns += r
    for (p in passes.filter { it.finishedAt == cut }) if (room-- > 0) keptPasses += p
    return Triple(keptRuns, keptPasses, true)
}

/**
 * The lineage oids a category choice keeps (design call P12: the category filter is applied by the app as a set of
 * lineage oids). A run whose lineage is no longer in the library is Uncategorized.
 */
fun keepsOid(choice: CategoryChoice, oid: String, lineages: List<LineageView>): Boolean = when (choice) {
    CategoryChoice.All -> true
    CategoryChoice.Uncategorized -> lineages.none { it.oid == oid && it.categories.isNotEmpty() }
    is CategoryChoice.Only -> lineages.any { it.oid == oid && it.categories.any { c -> c.id == choice.id } }
}

/** A chip on a category that was deleted meanwhile falls back to All. */
fun effectiveChoice(c: CategoryChoice, categories: List<Category>): CategoryChoice =
    if (c is CategoryChoice.Only && categories.none { it.id == c.id }) CategoryChoice.All else c

/** Whether the list shows the run [s] under this search text and category chip. */
fun keepsRun(s: HistorySummary, query: String, choice: CategoryChoice, lineages: List<LineageView>): Boolean =
    keepsOid(choice, s.masterOid, lineages) && matches(query, listOf(s.masterName, s.runtimeLabel))

/**
 * Whether the list shows the pass [p]: found by its schedule name or label, and only under the All category chip
 * (a pass belongs to no category: it can start workflows of several).
 */
fun keepsPass(p: ScheduleHistorySummary, query: String, choice: CategoryChoice): Boolean = keepsPass(p.scheduleName, p.label, query, choice)

fun keepsPass(scheduleName: String, label: String, query: String, choice: CategoryChoice): Boolean =
    choice == CategoryChoice.All && matches(query, listOf(scheduleName, label))

/** What "Delete older records" would delete: history ids of runs and ids of schedule passes. */
data class OlderRecords(val historyIds: List<String>, val passIds: List<String>) {
    val count: Int get() = historyIds.size + passIds.size
}

/**
 * Of [summaries] and [passes], the rows the list's search ([query], [choice]) shows that finished before the start
 * of [before] in [zone]. Records that finished on [before] itself stay.
 */
fun olderRecords(
    summaries: List<HistorySummary>,
    passes: List<ScheduleHistoryBrief>,
    query: String,
    choice: CategoryChoice,
    lineages: List<LineageView>,
    before: LocalDate,
    zone: ZoneId,
): OlderRecords {
    val cut = before.atStartOfDay(zone).toInstant().toEpochMilli()
    return OlderRecords(
        summaries.filter { it.finishedAt < cut && keepsRun(it, query, choice, lineages) }.map { it.id },
        passes.filter { it.finishedAt < cut && keepsPass(it.scheduleName, it.label, query, choice) }.map { it.id },
    )
}

/**
 * The list as shown: search and category applied, runs and schedule [passes] newest finished first, grouped by local
 * day of finishing. A pass is found by its schedule name or label; it belongs to no category, so only the All
 * category chip shows passes (a pass can start workflows of several categories).
 */
fun historyGroups(
    summaries: List<HistorySummary>,
    query: String,
    choice: CategoryChoice,
    lineages: List<LineageView>,
    now: Long,
    zone: ZoneId,
    passes: List<ScheduleHistorySummary> = emptyList(),
): List<DayGroup> {
    val today = localDate(now, zone)
    val runRows = summaries
        .filter { keepsRun(it, query, choice, lineages) }
        .map { s ->
            s.finishedAt to HistoryRowView(
                s.id, "${s.masterName} v${s.masterVersion}", statusWord(s.finalState),
                "${s.runtimeLabel} · finished ${hhmm(s.finishedAt, zone)} · ${durationText(s.startedAt, s.finishedAt)}",
                s.scheduleLabel,
            )
        }
    val passRows = passes
        .filter { keepsPass(it, query, choice) }
        .map { p ->
            val problems = (p.counts["problems"] ?: 0) > 0
            val title = passTitle(p.label, p.occurrenceNumber)
            p.finishedAt to PassRowView(
                p.id, "Schedule ${p.scheduleName}", if (problems) "Problems" else "Done",
                "$title · ${passOutcome(p.counts)} · finished ${hhmm(p.finishedAt, zone)} · ${durationText(p.startedAt, p.finishedAt)}",
                problems, title,
            )
        }
    return (runRows + passRows)
        .sortedByDescending { it.first }
        .groupBy { localDate(it.first, zone) }
        .map { (day, rows) -> DayGroup(dayLabel(day, today), rows.map { it.second }) }
}

/**
 * The History tab. The engine is asked for the newest [HISTORY_CAP] runs of the result filter (one more, to know
 * whether there are more), re-read on every `changes` emission; the folded search and the category filter run here
 * on those summaries (design call P12). [clock] (epoch ms) and [zone] decide the day groups and times (tests fake them).
 * With [schedules], the completed schedule passes are listed among the runs (design 2026-11-08 §12c), newest
 * finished first, the newest [HISTORY_CAP] of both together; a Result filter shows workflow runs only.
 */
class HistoryViewModel(
    private val runs: RunGateway,
    private val library: LibraryGateway,
    private val schedules: ScheduleGateway?,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) : ViewModel() {
    val query = MutableStateFlow("")
    val result = MutableStateFlow(ResultFilter.ALL)
    val category = MutableStateFlow<CategoryChoice>(CategoryChoice.All)

    private val _categories = MutableStateFlow<List<Category>>(emptyList())
    val categories: StateFlow<List<Category>> = _categories

    private val fetched = MutableStateFlow<Fetched>(Fetched.Pending)
    private val lineages = MutableStateFlow<List<LineageView>>(emptyList())

    /** What was fetched, as it stands for the selected filter: another filter's list is still loading. */
    private val current = combine(fetched, result) { f, r -> if (f is Fetched.Ok && f.filter != r) Fetched.Pending else f }

    val load: StateFlow<HistoryLoad> = combine(current, query, category, lineages, _categories) { f, q, c, l, cats ->
        when (f) {
            Fetched.Pending -> HistoryLoad.Loading
            Fetched.Failed -> HistoryLoad.Failed
            is Fetched.Ok -> {
                HistoryLoad.Loaded(historyGroups(f.summaries, q, effectiveChoice(c, cats), l, clock(), zone(), f.passes), f.capped)
            }
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, HistoryLoad.Loading)

    init {
        viewModelScope.launch {
            try {
                combine(result, runs.changes.onStart { emit(Unit) }) { r, _ -> r }.collectLatest { fetch(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "change feed failed", e)
                if (fetched.value == Fetched.Pending) fetched.value = Fetched.Failed
            }
        }
        viewModelScope.launch {
            try {
                library.lineages.collect { l ->
                    lineages.value = l
                    try {
                        _categories.value = library.categories()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "categories failed", e) // keep the last chips; the next lineage change retries
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "lineages failed", e) // the list still works, without category mapping
            }
        }
    }

    /** Today in the phone's zone ("Delete older records" starts from it). */
    fun today(): LocalDate = localDate(clock(), zone())

    /** Delete one listed row. The list re-reads on the gateway's change. */
    suspend fun delete(entry: HistoryEntry): DeleteOutcome = try {
        when (entry) {
            is HistoryRowView -> runs.deleteHistory(listOf(entry.id))
            is PassRowView -> checkNotNull(schedules) { "no schedule gateway" }.deleteScheduleHistory(listOf(entry.id))
        }
        DeleteOutcome.DONE
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "delete failed", e)
        DeleteOutcome.NOTHING_REMOVED
    }

    /**
     * Every stored record the current search shows (text, Result chip, category chip) that finished before the start
     * of [before]: not only the newest [HISTORY_CAP] the list holds. A Result filter shows workflow runs only, so it
     * matches no passes. A failed read throws.
     */
    private suspend fun older(before: LocalDate): OlderRecords {
        val filter = result.value
        val all = runs.history(HistoryQuery(finalStates = filter.finalState?.let(::setOf), limit = Int.MAX_VALUE))
        // Passes without their workflows JSON, and only the old ones: there can be very many.
        val cut = before.atStartOfDay(zone()).toInstant().toEpochMilli()
        val passes = if (filter == ResultFilter.ALL) schedules?.scheduleHistoryBefore(cut).orEmpty() else emptyList()
        return olderRecords(all, passes, query.value, effectiveChoice(category.value, _categories.value), lineages.value, before, zone())
    }

    /** How many records "Delete older records" would delete for [before]; null when they could not be read. */
    suspend fun countOlder(before: LocalDate): Int? = try {
        older(before).count
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "count of older records failed", e)
        null
    }

    /** Delete what [countOlder] counted (matched again now, so a row added or removed meanwhile is right). */
    suspend fun deleteOlder(before: LocalDate): DeleteOutcome {
        var removed = false
        return try {
            val match = older(before)
            if (match.historyIds.isNotEmpty()) removed = runs.deleteHistory(match.historyIds) > 0
            if (match.passIds.isNotEmpty()) schedules?.deleteScheduleHistory(match.passIds)
            DeleteOutcome.DONE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "delete of older records failed", e)
            if (removed) DeleteOutcome.PARTLY_REMOVED else DeleteOutcome.NOTHING_REMOVED
        }
    }

    private suspend fun fetch(filter: ResultFilter) {
        try {
            val got = runs.history(HistoryQuery(finalStates = filter.finalState?.let(::setOf), limit = HISTORY_CAP + 1))
            // A Result filter is a workflow ending, so it shows workflow rows only (§12c).
            val passes = if (filter == ResultFilter.ALL) passes() else emptyList()
            val (keptRuns, keptPasses, capped) = mergeNewest(got.take(HISTORY_CAP), passes, got.size > HISTORY_CAP)
            fetched.value = Fetched.Ok(filter, keptRuns, capped, keptPasses)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "history failed", e)
            // A refresh failure keeps this filter's list; another filter's list is never shown under this chip.
            if ((fetched.value as? Fetched.Ok)?.filter != filter) fetched.value = Fetched.Failed
        }
    }

    /**
     * The newest [HISTORY_CAP] + 1 passes (enough for [mergeNewest]: at most [HISTORY_CAP] are kept, and one more
     * tells it the list is capped). A failed read is logged and shows no passes: the runs still show.
     */
    private suspend fun passes(): List<ScheduleHistorySummary> = try {
        schedules?.scheduleHistory(HISTORY_CAP + 1).orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "schedule history failed; showing runs only", e)
        emptyList()
    }

    class Factory(
        private val runs: RunGateway,
        private val library: LibraryGateway,
        private val schedules: ScheduleGateway? = null,
        private val clock: () -> Long = System::currentTimeMillis,
        private val zone: () -> ZoneId = ZoneId::systemDefault,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            HistoryViewModel(runs, library, schedules, clock, zone) as T
    }

    private companion object { const val TAG = "History" }
}
