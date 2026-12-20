package com.trajectorypro.solo.history

import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryBrief
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** "Delete older records": which rows match the current search and finished before the chosen day. */
class OlderRecordsTest {
    private val zone = ZoneId.of("America/Chicago")
    private val day = LocalDate.of(2026, 11, 1)
    private fun local(text: String): Long = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    private fun run(id: String, name: String, finishedAt: Long, oid: String = "oid-$id") =
        HistorySummary(id, "inst-$id", "RW-$id", oid, name, "1.0.0", "Effective", "completed", finishedAt - 1000, finishedAt, null)

    private fun pass(id: String, name: String, finishedAt: Long) =
        ScheduleHistoryBrief(id, "RS-$id", name, finishedAt)

    private fun lineage(oid: String, vararg cats: Category) = LineageView(
        oid,
        MasterSummary(1, EntryKey(oid, "1.0.0", "Effective"), "L $oid", null, null, emptyList(), emptyList(), 1L, null),
        0, cats.toList(),
    )

    private val old = local("2026-10-15T09:00:00")

    @Test fun theDayStartsAtLocalMidnight() {
        // Both instants are 1 Nov in UTC; only the first is before 1 Nov in Chicago.
        val runs = listOf(run("in", "A", local("2026-10-31T23:59:59")), run("out", "A", local("2026-11-01T00:00:00")))
        val passes = listOf(pass("pin", "S", local("2026-10-31T23:59:59")), pass("pout", "S", local("2026-11-01T00:00:00")))
        val got = olderRecords(runs, passes, "", CategoryChoice.All, emptyList(), day, zone)
        assertEquals(OlderRecords(listOf("in"), listOf("pin")), got)
        assertEquals(2, got.count)
    }

    @Test fun onlyTheSearchTextMatches() {
        val runs = listOf(run("1", "Alpha", old), run("2", "Beta", old))
        val passes = listOf(pass("p1", "Alpha nightly", old), pass("p2", "Weekly", old))
        assertEquals(
            OlderRecords(listOf("1"), listOf("p1")),
            olderRecords(runs, passes, "alpha", CategoryChoice.All, emptyList(), day, zone),
        )
    }

    @Test fun aCategoryKeepsItsLineagesAndNoPasses() {
        val cat = Category(7, "Kitchen")
        val runs = listOf(run("1", "Alpha", old, oid = "a"), run("2", "Beta", old, oid = "b"))
        val lineages = listOf(lineage("a", cat), lineage("b"))
        val passes = listOf(pass("p1", "Alpha nightly", old))
        assertEquals(OlderRecords(listOf("1"), emptyList()), olderRecords(runs, passes, "", CategoryChoice.Only(7), lineages, day, zone))
        assertEquals(OlderRecords(listOf("2"), emptyList()), olderRecords(runs, passes, "", CategoryChoice.Uncategorized, lineages, day, zone))
    }

    @Test fun aChipOnADeletedCategoryMeansAll() {
        assertEquals(CategoryChoice.All, effectiveChoice(CategoryChoice.Only(9), emptyList()))
        assertEquals(CategoryChoice.Only(7), effectiveChoice(CategoryChoice.Only(7), listOf(Category(7, "Kitchen"))))
        assertEquals(CategoryChoice.Uncategorized, effectiveChoice(CategoryChoice.Uncategorized, emptyList()))
    }

    @Test fun nothingOlderIsEmpty() {
        assertEquals(0, olderRecords(listOf(run("1", "Alpha", local("2026-11-02T10:00:00"))), emptyList(), "", CategoryChoice.All, emptyList(), day, zone).count)
    }
}
