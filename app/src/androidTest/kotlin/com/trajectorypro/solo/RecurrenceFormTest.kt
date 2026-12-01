package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.schedule.ui.NumField
import com.trajectorypro.solo.schedule.ui.RecurrenceForm
import com.trajectorypro.solo.schedule.ui.TextInput
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

/**
 * Port of MissionCommander `RecurrenceForm.test.tsx`, test by test (camel-case names: the androidTest DEX refuses
 * spaces). Every example of reference design §4.2 is built by filling the form's own fields, then loaded back
 * unchanged. Solo: no Manual pattern (S10), so its test is not ported; the preview is computed on the phone with
 * `nextOccurrence` in the phone's zone (S2) rather than asked of a server.
 */
@RunWith(AndroidJUnit4::class)
class RecurrenceFormTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val utc: ZoneId = ZoneId.of("UTC")
    private val now = Instant.parse("2026-11-08T12:00:00Z").toEpochMilli()
    private val today = LocalDate.of(2026, 11, 8)
    private val start = json("""{"type":"once","at":""}""")
    @Volatile private var current: JsonObject = start

    private fun harness(initial: JsonObject) {
        current = initial
        compose.setContent {
            var value by remember { mutableStateOf(initial) }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                RecurrenceForm(value, onChange = { value = it; current = it }, zone = utc, now = now, today = today)
            }
        }
    }

    private fun out(): JsonElement { compose.waitForIdle(); return current }
    private fun node(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun click(t: String) { compose.onNodeWithTag(t).performScrollTo().performClick() }
    private fun set(t: String, text: String) { compose.onNodeWithTag(t).performScrollTo().performTextReplacement(text) }
    private fun choose(t: String, value: String) { click(t); compose.onNodeWithTag("$t:option:$value").performClick() }
    private fun addTime(t: String) { set("times-new", t); click("times-add") }
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private class Example(val json: JsonObject, val fill: () -> Unit, val shows: () -> Unit)

    private val every4Hours = Example(
        json("""{"type":"interval","every":4,"unit":"hours","startAt":"2026-11-09T06:00"}"""),
        fill = {
            click("pattern:interval"); set("interval-every", "4"); click("interval-unit:hours")
            set("interval-start-date", "2026-11-09"); set("interval-start-time", "06:00")
        },
        shows = { compose.onNodeWithTag("pattern:interval").assertIsSelected(); compose.onNodeWithTag("interval-every").assertTextContains("4") },
    )
    private val weekdayShifts = Example(
        json("""{"type":"daily","weekdaysOnly":true,"times":["06:00","14:00","22:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""),
        fill = {
            click("pattern:daily"); click("daily-weekdays")
            for (t in listOf("22:00", "14:00")) addTime(t)
            set("range-start", "2026-11-09")
        },
        shows = { compose.onNodeWithTag("daily-weekdays").assertIsSelected(); node("time:1").assertTextContains("14:00") },
    )
    private val otherWeekMonThu = Example(
        json("""{"type":"weekly","every":2,"days":["mon","thu"],"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""),
        fill = {
            click("pattern:weekly"); set("weekly-every", "2")
            click("weekday:mon"); click("weekday:thu")
            set("range-start", "2026-11-09")
        },
        shows = { compose.onNodeWithTag("weekday:thu").assertIsSelected(); compose.onNodeWithTag("weekday:tue").assertIsNotSelected() },
    )
    private val lastFridaySixTimes = Example(
        json("""{"type":"monthly","every":1,"ordinal":"last","weekday":"fri","times":["18:00"],"range":{"startDate":"2026-11-01","endAfter":6}}"""),
        fill = {
            click("pattern:monthly"); click("rule-onThe")
            choose("rule-ordinal", "last"); choose("rule-weekday", "fri")
            click("time-remove:0"); addTime("18:00")
            set("range-start", "2026-11-01"); click("range-endAfter"); set("range-count", "6")
        },
        shows = {
            compose.onNodeWithTag("rule-onThe").assertIsSelected()
            compose.onNodeWithTag("rule-weekday").assertTextContains("Friday", substring = true)
            compose.onNodeWithTag("range-count").assertTextContains("6")
        },
    )
    private val the31st = Example(
        json("""{"type":"monthly","every":1,"dayOfMonth":31,"times":["08:00"],"range":{"startDate":"2027-01-01","noEnd":true}}"""),
        fill = {
            click("pattern:monthly"); set("rule-dayOfMonth", "31")
            click("time-remove:0"); addTime("08:00")
            set("range-start", "2027-01-01")
        },
        shows = { compose.onNodeWithTag("rule-onDay").assertIsSelected(); compose.onNodeWithTag("rule-dayOfMonth").assertTextContains("31") },
    )
    private val firstMondayInNovember = Example(
        json("""{"type":"yearly","every":1,"month":11,"ordinal":"first","weekday":"mon","times":["07:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""),
        fill = {
            click("pattern:yearly"); choose("rule-month", "11"); click("rule-onThe")
            choose("rule-ordinal", "first"); choose("rule-weekday", "mon")
            click("time-remove:0"); addTime("07:00")
            set("range-start", "2026-11-01")
        },
        shows = { compose.onNodeWithTag("rule-month").assertTextContains("November", substring = true); compose.onNodeWithTag("rule-ordinal").assertTextContains("first", substring = true) },
    )
    private val onceTuesday = Example(
        json("""{"type":"once","at":"2026-11-10T09:30"}"""),
        fill = { set("once-date", "2026-11-10"); set("once-time", "09:30") },
        shows = { compose.onNodeWithTag("once-date").assertTextContains("2026-11-10"); compose.onNodeWithTag("once-time").assertTextContains("09:30") },
    )

    private fun builds(ex: Example) { harness(start); ex.fill(); assertEquals(ex.json, out()) }
    private fun loads(ex: Example) { harness(ex.json); ex.shows(); assertEquals(ex.json, out()) }

    @Test fun buildsEvery4HoursFromItsFields() = builds(every4Hours)
    @Test fun loadsEvery4HoursBackUnchanged() = loads(every4Hours)
    @Test fun buildsEveryWeekdayAtThreeShiftStartsFromItsFields() = builds(weekdayShifts)
    @Test fun loadsEveryWeekdayAtThreeShiftStartsBackUnchanged() = loads(weekdayShifts)
    @Test fun buildsEveryOtherWeekMondayAndThursdayFromItsFields() = builds(otherWeekMonThu)
    @Test fun loadsEveryOtherWeekMondayAndThursdayBackUnchanged() = loads(otherWeekMonThu)
    @Test fun buildsLastFridayOfEveryMonthSixTimesFromItsFields() = builds(lastFridaySixTimes)
    @Test fun loadsLastFridayOfEveryMonthSixTimesBackUnchanged() = loads(lastFridaySixTimes)
    @Test fun buildsThe31stOfEveryMonthFromItsFields() = builds(the31st)
    @Test fun loadsThe31stOfEveryMonthBackUnchanged() = loads(the31st)
    @Test fun buildsFirstMondayInNovemberYearlyFromItsFields() = builds(firstMondayInNovember)
    @Test fun loadsFirstMondayInNovemberYearlyBackUnchanged() = loads(firstMondayInNovember)
    @Test fun buildsOnceTuesdayAt0930FromItsFields() = builds(onceTuesday)
    @Test fun loadsOnceTuesdayAt0930BackUnchanged() = loads(onceTuesday)

    @Test fun removeDropsATimeAndAddKeepsTheListSortedWithoutRepeats() {
        harness(json("""{"type":"daily","every":1,"times":["14:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        addTime("06:00")
        addTime("06:00")
        assertEquals(Json.parseToJsonElement("""["06:00","14:00"]"""), out().jsonObject["times"])
        click("time-remove:1")
        assertEquals(Json.parseToJsonElement("""["06:00"]"""), out().jsonObject["times"])
    }

    // ── Solo (R16): times typed on a phone keyboard ──

    @Test fun aTimeTypedWithoutAColonIsNormalised() {
        harness(json("""{"type":"daily","every":1,"times":["14:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        addTime("1400") // a repeat of 14:00 once normalised: no second chip
        addTime("630")
        addTime("6:45")
        addTime("2215")
        assertEquals(Json.parseToJsonElement("""["06:30","06:45","14:00","22:15"]"""), out().jsonObject["times"])
        compose.onNodeWithTag("times-new").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        assertFalse(exists("times-error"))
    }

    @Test fun anInvalidTimeStaysWithAMessage() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        addTime("25:00")
        node("times-error").assertTextEquals("Use HH:mm, for example 06:00.")
        compose.onNodeWithTag("times-new").assertTextContains("25:00")
        assertEquals(Json.parseToJsonElement("""["06:00"]"""), out().jsonObject["times"])
        assertFalse(exists("time:1"))
    }

    // ── final review minor: an emptied number field does not silently keep its old value ──

    @Test fun anEmptiedNumberFieldShowsTheStoredValueAgainWhenItLosesFocus() {
        var stored = 4
        compose.setContent {
            var value by remember { mutableStateOf(4) }
            Column {
                NumField(value, { value = it; stored = it }, "Every", "num", min = 1, max = 99)
                TextInput("", {}, "Other", "other")
            }
        }
        compose.onNodeWithTag("num").performClick()
        compose.onNodeWithTag("num").performTextReplacement("")
        compose.onNodeWithTag("num").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithTag("other").performClick() // focus leaves the emptied field
        compose.onNodeWithTag("num").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("4")))
        assertEquals(4, stored)
        // Out of range is put back too; a valid entry stays and is reported.
        compose.onNodeWithTag("num").performClick()
        compose.onNodeWithTag("num").performTextReplacement("0")
        compose.onNodeWithTag("other").performClick()
        compose.onNodeWithTag("num").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("4")))
        compose.onNodeWithTag("num").performClick()
        compose.onNodeWithTag("num").performTextReplacement("7")
        compose.onNodeWithTag("other").performClick()
        compose.onNodeWithTag("num").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("7")))
        compose.runOnIdle { assertEquals(7, stored) }
    }

    @Test fun tappingATimeChipDoesNotRemoveIt() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        compose.onNodeWithTag("time:0", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(Json.parseToJsonElement("""["06:00"]"""), out().jsonObject["times"])
        node("time-remove:0").assertContentDescriptionEquals("Remove 06:00")
    }

    @Test fun anIntervalRangeIsOptionalEndByADateAddsItNoEndRemovesIt() {
        harness(json("""{"type":"interval","every":1,"unit":"hours","startAt":"2026-11-09T06:00"}"""))
        compose.onNodeWithTag("range-noEnd").assertIsSelected()
        click("range-endBy"); set("range-endDate", "2026-12-01")
        assertEquals(json("""{"endBy":"2026-12-01"}"""), out().jsonObject["range"])
        click("range-noEnd")
        assertFalse("range" in out().jsonObject)
    }

    // ── Plan 8: the date and time pickers ──

    @Test fun thePickersOpenOnTheTypedDateAndTimeAndWriteThemBack() {
        harness(json("""{"type":"once","at":"2026-11-10T09:30"}"""))
        click("once-date-pick")
        compose.waitUntil(5_000) { exists("date-picker") }
        compose.onNodeWithTag("date-picker-ok").performClick()
        click("once-time-pick")
        compose.waitUntil(5_000) { exists("time-picker") }
        compose.onNodeWithTag("time-picker-ok").performClick()
        assertEquals(json("""{"type":"once","at":"2026-11-10T09:30"}"""), out())
    }

    @Test fun anEmptyDateAndTimePickToTodayAndSixInTheMorning() {
        harness(start)
        click("once-date-pick")
        compose.waitUntil(5_000) { exists("date-picker") }
        compose.onNodeWithTag("date-picker-ok").performClick()
        click("once-time-pick")
        compose.waitUntil(5_000) { exists("time-picker") }
        compose.onNodeWithTag("time-picker-ok").performClick()
        assertEquals(json("""{"type":"once","at":"2026-11-08T06:00"}"""), out())
    }

    @Test fun cancellingAPickerChangesNothing() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        click("range-start-pick")
        compose.waitUntil(5_000) { exists("date-picker") }
        compose.onNodeWithTag("date-picker-cancel").performClick()
        compose.waitUntil(5_000) { !exists("date-picker") }
        assertEquals(json("""{"startDate":"2026-11-09","noEnd":true}"""), out().jsonObject["range"])
    }

    @Test fun theNewTimePickerAddsItsTimeSorted() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        set("times-new", "130")
        click("times-new-pick")
        compose.waitUntil(5_000) { exists("time-picker") }
        compose.onNodeWithTag("time-picker-ok").performClick()
        assertEquals(Json.parseToJsonElement("""["01:30","06:00"]"""), out().jsonObject["times"])

    }

    @Test fun theEndByPickerIsOffUntilEndByIsChosen() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        compose.onNodeWithTag("range-endDate-pick").assertIsNotEnabled()
        click("range-endBy")
        click("range-endDate-pick")
        compose.waitUntil(5_000) { exists("date-picker") }
        compose.onNodeWithTag("date-picker-ok").performClick()
        // It opens on the range's start date when End by is empty.
        assertEquals(json("""{"startDate":"2026-11-09","endBy":"2026-11-09"}"""), out().jsonObject["range"])
    }

    @Test fun showsTheNextFiveFireTimesAndListsThem() {
        harness(json("""{"type":"daily","every":1,"times":["06:00"],"range":{"startDate":"2026-11-09","noEnd":true}}"""))
        compose.onNodeWithTag("preview").performScrollTo()
        assertEquals(5, (0 until 10).count { exists("preview-start:$it") })
        node("preview-start:0").assertTextEquals("Mon Nov 9, 06:00")
        node("preview-start:4").assertTextEquals("Fri Nov 13, 06:00")
        node("preview-zone").assertTextEquals("In the phone's time zone (UTC).")
    }
}
