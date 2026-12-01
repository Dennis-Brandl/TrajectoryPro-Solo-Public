package com.trajectorypro.solo.schedule.ui

import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import java.time.LocalDate
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private fun row(version: String, state: String, params: List<String> = emptyList(), needsV2: Boolean = false, id: Long = 1) =
    CatalogWorkflow(id, "mix", "Mix Batch", version, state, JsonObject(emptyMap()), needsV2, params.map { CatalogParam(it, "", false) }, emptyList())

/** Plan 8: pinning a stored version in the Master editor, and the date and time pickers' wire text. */
class EditorPinsAndPickersTest {
    // Stored order (import order), not version order.
    private val rows = listOf(
        row("1.0.0", "Superseded", listOf("A")),
        row("2.0.0", "Effective", listOf("A", "B")),
        row("1.10.0", "Draft", listOf("A", "C")),
        row("3.0.0", "Draft", listOf("Z"), needsV2 = true),
    )
    private val options = listOf(rows[1])

    @Test
    fun theVersionMenuListsEveryStoredVersionNewestFirstAndBlocksTheOnesEnableRefuses() {
        val c = versionChoices(rows, rows[1], null)
        assertEquals(listOf("", "3.0.0", "2.0.0", "1.10.0", "1.0.0"), c.map { it.value })
        assertEquals("2.0.0 (Effective)", c[2].label)
        assertEquals(listOf(true, false, true, true, false), c.map { it.enabled })
    }

    @Test
    fun aVersionStoredTwiceIsListedOnceWithItsLastStoredState() {
        val c = versionChoices(listOf(row("1.0.0", "Draft", id = 1), row("1.0.0", "Effective", id = 2)), null, null)
        assertEquals(listOf("", "1.0.0"), c.map { it.value })
        assertEquals("1.0.0 (Effective)", c[1].label)
    }

    @Test
    fun beforeTheVersionsLoadTheLineageRowStandsInAndAPinStaysListed() {
        assertEquals(listOf("", "2.0.0", "1.0.0"), versionChoices(null, rows[1], "1.0.0").map { it.value })
        assertEquals("1.0.0", versionChoices(null, rows[1], "1.0.0").last().label)
        assertEquals("9.9 (not found)", versionChoices(rows, rows[1], "9.9").last().label)
    }

    @Test
    fun aPinnedVersionShowsItsOwnParametersOnceLoaded() {
        val versions = mapOf("mix" to rows)
        assertEquals(listOf("A", "C"), representative(options, "mix", "1.10.0", versions)!!.startingParams.map { it.id })
        assertEquals(listOf("A", "B"), representative(options, "mix", "1.10.0")!!.startingParams.map { it.id })
        assertEquals(listOf("A", "B"), representative(options, "mix", null, versions)!!.startingParams.map { it.id })
        assertEquals(listOf("A", "B"), representative(options, "mix", "9.9", versions)!!.startingParams.map { it.id })
        assertNull(representative(options, "nope", "1.0.0", versions))
    }

    @Test
    fun warningsNameAPinnedVersionThatIsGoneOrRetired() {
        val versions = mapOf("mix" to rows)
        fun pinned(v: String) = newItem().copy(workflowOid = "mix", workflowName = "Mix Batch", version = v, params = linkedMapOf())
        assertEquals(
            listOf("Version 9.9 of \"Mix Batch\" was not found. Enable will refuse it until it is added again."),
            warningsFor(listOf(pinned("9.9")), options, versions).map { it.text },
        )
        assertEquals(
            listOf("Version 1.0.0 of \"Mix Batch\" is Superseded. Enable will refuse it."),
            warningsFor(listOf(pinned("1.0.0")), options, versions).map { it.text },
        )
        assertEquals(emptyList<String>(), warningsFor(listOf(pinned("1.10.0")), options, versions).map { it.text })
        // Before the versions load, nothing is called missing.
        assertEquals(emptyList<String>(), warningsFor(listOf(pinned("9.9")), options).map { it.text })
    }

    @Test
    fun thePickersWriteTheFieldsWireText() {
        val d = LocalDate.of(2026, 3, 9)
        assertEquals("2026-03-09", pickedDate(pickerMillis(d)))
        assertEquals("2026-12-31", pickedDate(pickerMillis(LocalDate.of(2026, 12, 31)) + 23 * 3_600_000L))
        assertEquals("06:05", pickedTime(6, 5))
        assertEquals("23:59", pickedTime(23, 59))
        assertEquals(d, parseTypedDate(" 2026-03-09 "))
        assertNull(parseTypedDate("2026-3-9"))
        assertNull(parseTypedDate(""))
    }
}
