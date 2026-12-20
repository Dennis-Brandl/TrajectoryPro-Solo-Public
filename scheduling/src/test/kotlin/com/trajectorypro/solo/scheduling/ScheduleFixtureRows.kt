package com.trajectorypro.solo.scheduling

import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.scheduling.store.InMemoryScheduleStore
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import com.trajectorypro.solo.scheduling.store.RuntimeItemRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow

/** The store and the row reads and writes the schedule fixtures share (the tick suite's and the controls suite's). */
internal abstract class ScheduleFixtureRows {
    val memory = InMemoryScheduleStore()
    abstract val adapter: EngineAdapter

    fun rowOf(id: String): RuntimeScheduleRow = memory.read { runtime(id)!! }
    fun setRuntime(id: String, f: (RuntimeScheduleRow) -> RuntimeScheduleRow) = memory.transaction { updateRuntime(f(runtime(id)!!)) }
    fun itemsOf(id: String): List<RuntimeItemRow> = memory.read { runtimeItems(id) }
    fun itemNamed(id: String, name: String) = itemsOf(id).single { it.masterName == name }
    fun occurrences(id: String): List<OccurrenceRow> = memory.read { occurrences(id, Int.MAX_VALUE) }.sortedBy { it.scheduledAt }
    fun setItemRun(row: ItemRunRow) = memory.transaction { updateItemRun(row) }

    /** The item runs of one occurrence of a Runtime (the first unless told otherwise), by workflow name. */
    fun runs(id: String, occurrenceIndex: Int = 0): Map<String, ItemRunRow> {
        val occ = occurrences(id)[occurrenceIndex]
        val items = itemsOf(id)
        return memory.read { itemRunsOfOccurrence(occ.id) }.associateBy { r -> items.single { it.id == r.itemId }.masterName }
    }

    fun statuses(id: String, occurrenceIndex: Int = 0): Map<String, String> = runs(id, occurrenceIndex).mapValues { it.value.status }

    fun instanceOf(run: ItemRunRow): InstanceRow = adapter.engine.instance(run.workflowInstanceId!!)!!
}
