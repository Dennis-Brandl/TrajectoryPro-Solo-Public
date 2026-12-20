package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.history.HistoryRecordScreen
import com.trajectorypro.solo.history.HistoryRecordViewModel
import com.trajectorypro.solo.history.HistoryScreen
import com.trajectorypro.solo.history.HistoryViewModel
import com.trajectorypro.solo.history.ScheduleHistoryRecordScreen
import com.trajectorypro.solo.history.ScheduleHistoryRecordViewModel
import com.trajectorypro.solo.history.HISTORY_CAP
import com.trajectorypro.solo.history.durationText
import com.trajectorypro.solo.history.passView
import com.trajectorypro.solo.history.mergeNewest
import com.trajectorypro.solo.history.zoneLine
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.scheduling.store.ScheduleHistoryRow
import com.trajectorypro.solo.scheduling.views.ScheduleHistorySummary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val UTC: ZoneId = ZoneId.of("UTC")
private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
private val NOW = at("2026-11-17T12:00:00Z")

private fun summary(
    id: String,
    name: String,
    finalState: String = "completed",
    oid: String = "oid-$id",
    finishedAt: Long = at("2026-11-17T11:30:00Z"),
    startedAt: Long? = finishedAt - 65 * 60_000L,
) = HistorySummary(id, "inst-$id", "RW-$id", oid, name, "1.0.0", "Effective", finalState, startedAt, finishedAt, null)

private fun lineage(oid: String, vararg cats: Category) = LineageView(
    oid,
    MasterSummary(1, EntryKey(oid, "1.0.0", "Effective"), "L $oid", null, null, emptyList(), emptyList(), 1L, null),
    0, cats.toList(),
)

private fun stepRun(
    id: String, oid: String, name: String, start: String, end: String, run: Int = 1, result: String = "completed",
    inputs: JsonObject? = null, outputs: JsonObject? = null, entered: JsonObject? = null,
) = StepRunRow(
    id, "inst-r", "RW-7", "row-$oid", oid, name, "USER_INTERACTION", run, at(start), at(end), result,
    inputParameters = inputs, outputParameters = outputs, performedByKind = "user", formValues = entered,
)

private fun signature(id: String, stepOid: String, at: Long, method: String, meaning: String? = "Approved", decision: String? = "yes") = SignatureRow(
    id, "inst-r", 7, "RW-7", "row-$stepOid", stepOid, "Sign", "Ann", "Ann", null, null, "user",
    meaning, decision, "signed", null, at, null, method, differentUserEnforced = false, roleEnforced = false,
)

private val SPEC: JsonObject = Json.parseToJsonElement(
    """{"oid":"m","steps":[
      {"oid":"s-sign","local_id":"Sign","form_document":{"sections":[{"rows":[{"blocks":[
        {"type":"esignature","fieldName":"sig","meaning":"Approved","requireDifferentUser":true}]}]}]}},
      {"oid":"s-plain","local_id":"Plain","form_document":{"sections":[{"rows":[{"blocks":[
        {"type":"esignature","fieldName":"sig"}]}]}]}}
    ]}""",
).jsonObject

private fun record(controlEvents: List<ControlEventRow> = emptyList()) = HistoryRecord(
    row = HistoryRow(
        instanceId = "inst-r", finalState = "stopped", id = "r", runtimeLabel = "RW-7", masterName = "Crème Brûlée",
        masterOid = "m", masterVersion = "2.0.0", masterState = "Effective",
        startedAt = at("2026-11-17T11:00:00Z"), finishedAt = at("2026-11-17T11:20:30Z"),
        startingParams = JsonObject(mapOf("eggs" to JsonPrimitive("4"), "sugar" to JsonPrimitive("100g"))),
        outputs = JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("yield"), "value" to JsonPrimitive("6"))))),
    ),
    stepRuns = listOf(
        stepRun("a", "s-mix", "Mix", "2026-11-17T11:00:00Z", "2026-11-17T11:05:00Z", run = 1,
            inputs = JsonObject(mapOf("speed" to JsonPrimitive("2"))), outputs = JsonObject(mapOf("ok" to JsonPrimitive("yes")))),
        stepRun("b", "s-mix", "Mix", "2026-11-17T11:05:00Z", "2026-11-17T11:08:00Z", run = 2,
            entered = JsonObject(mapOf("Any Text" to JsonPrimitive("three"), "Colors" to JsonPrimitive("Red, Blue")))),
        stepRun("c", "s-sign", "Sign", "2026-11-17T11:09:00Z", "2026-11-17T11:10:00Z"),
        stepRun("d", "s-plain", "Plain", "2026-11-17T11:11:00Z", "2026-11-17T11:12:00Z"),
    ),
    signatures = listOf(
        signature("g1", "s-sign", at("2026-11-17T11:10:00Z"), "biometric"),
        signature("g2", "s-plain", at("2026-11-17T11:12:00Z"), "device_credential", meaning = null, decision = null),
    ),
    controlEvents = controlEvents,
)

private fun stopEvent(reason: String?, verb: String = "stop", effect: String = "request", atIso: String = "2026-11-17T11:15:00Z", id: Long = 1) =
    ControlEventRow(id, "inst-r", verb, effect, "running", "stopping", "user", atMs = at(atIso), reason = reason)

private fun pass(id: String, finishedAt: Long, problems: Int = 0) = ScheduleHistorySummary(
    id, "RS-3", "Morning bake", 2, at("2026-11-17T09:55:00Z"), finishedAt,
    linkedMapOf("ran" to 2, "completed" to 2 - problems, "problems" to problems, "notStarted" to 0),
    startedAt = finishedAt - 5 * 60_000L,
)

private fun wf(
    runId: String, name: String, status: String, finalState: String?, label: String?, start: String?, end: String?,
    values: Map<String, String>?, detail: String? = null, parent: String? = null,
) = JsonObject(mapOf(
    "runId" to JsonPrimitive(runId), "parentRunId" to (parent?.let(::JsonPrimitive) ?: JsonNull),
    "name" to JsonPrimitive(name), "version" to JsonPrimitive("1.2.0"), "status" to JsonPrimitive(status),
    "finalState" to (finalState?.let(::JsonPrimitive) ?: JsonNull), "runtimeLabel" to (label?.let(::JsonPrimitive) ?: JsonNull),
    "workflowInstanceId" to (label?.let { JsonPrimitive("inst-$it") } ?: JsonNull),
    "startedAt" to (start?.let(::JsonPrimitive) ?: JsonNull), "finishedAt" to (end?.let(::JsonPrimitive) ?: JsonNull),
    "startingValues" to (values?.let { v -> JsonObject(v.mapValues { JsonPrimitive(it.value) }) } ?: JsonNull),
    "detail" to (detail?.let(::JsonPrimitive) ?: JsonNull),
))

private val PASS_ROW = ScheduleHistoryRow(
    id = "p1", runtimeId = "rs-3", occurrenceId = "o-2", label = "RS-3", scheduleName = "Morning bake", occurrenceNumber = 2,
    scheduledAt = at("2026-11-17T09:00:00Z"), firedAt = at("2026-11-17T09:10:00Z"), finishedAt = at("2026-11-17T09:15:30Z"),
    origin = "late",
    workflows = JsonArray(listOf(
        wf("ir-1", "Mix dough", "finished", "completed", "RW-11", "2026-11-17T09:10:00.000Z", "2026-11-17T09:14:00.000Z",
            mapOf("BatchId" to "B-7", "Note" to "")),
        wf("ir-2", "Label jars", "failed_to_start", null, null, null, "2026-11-17T09:14:00.000Z", null,
            detail = "BatchId has no value from RW-11", parent = "ir-1"),
    )),
)

@RunWith(AndroidJUnit4::class)
class HistoryScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private val schedules = FakeScheduleGateway()
    private var opened: String? = null
    private var openedPass: String? = null

    private fun show(library: FakeLibrary = FakeLibrary(emptyList())) {
        compose.setContent {
            val vm: HistoryViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                factory = HistoryViewModel.Factory(runs, library, schedules, clock = { NOW }, zone = { UTC }),
            )
            HistoryScreen(vm, onOpen = { opened = it }, onOpenPass = { openedPass = it })
        }
    }

    private fun showPass(id: String) {
        compose.setContent {
            val vm: ScheduleHistoryRecordViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                factory = ScheduleHistoryRecordViewModel.Factory(schedules, id, runLink = { null }, zone = { UTC }),
            )
            ScheduleHistoryRecordScreen(vm, onBack = {}, onOpenRun = {}, onOpenHistory = {})
        }
    }

    private fun showRecord(id: String = "r") {
        compose.setContent {
            val vm: HistoryRecordViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                factory = HistoryRecordViewModel.Factory(runs, FakeLibrary(emptyList()), id, zone = { UTC }),
            )
            HistoryRecordScreen(vm, onBack = {})
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(t: String) = compose.waitUntil(5_000) { has(t) }
    private fun waitGone(t: String) = compose.waitUntil(5_000) { !has(t) }
    /** Scroll the record's lazy list to [t] (items below the fold are not composed). */
    private fun scrollTo(t: String) = compose.onNodeWithTag("record-list").performScrollToNode(hasTestTag(t))

    @Test fun rowsShowTitleResultAndMeta() {
        runs.history = listOf(summary("1", "Crème Brûlée"), summary("2", "Never ran", "aborted", startedAt = null))
        show()
        waitFor("history:1")
        tag("htitle:1").assertTextEquals("Crème Brûlée v1.0.0")
        tag("hresult:1").assertTextEquals("Completed")
        tag("hmeta:1").assertTextEquals("RW-1 · finished 11:30 · 1h 05m")
        tag("hresult:2").assertTextEquals("Aborted")
        tag("hmeta:2").assertTextEquals("RW-2 · finished 11:30 · —")
        tag("history:1").performClick()
        compose.runOnIdle { assertEquals("1", opened) }
    }

    @Test fun durationFormats() {
        assertEquals("—", durationText(null, 1_000))
        assertEquals("42s", durationText(0, 42_000))
        assertEquals("3m 07s", durationText(0, 187_000))
        assertEquals("2h 05m", durationText(0, (2 * 60 + 5) * 60_000L + 59_000))
    }

    @Test fun searchIsFoldedOverNameAndLabel() {
        runs.history = listOf(summary("1", "Crème Brûlée"), summary("2", "Pizza"))
        show()
        waitFor("history:2")
        tag("history-search").performTextInput("creme")
        waitGone("history:2")
        tag("history:1").assertIsDisplayed()
    }

    @Test fun failedChipShowsOnlyErroredRuns() {
        runs.history = listOf(summary("1", "A"), summary("2", "B", "errored"), summary("3", "C", "stopped"))
        show()
        waitFor("history:3")
        compose.onNodeWithTag("result:errored").assertTextEquals("Failed")
        tag("result:errored").performClick()
        waitGone("history:1")
        tag("history:2").assertIsDisplayed()
        assertTrue(!has("history:3"))
        assertEquals(setOf("errored"), runs.historyQueries.last().finalStates)
    }

    @Test fun aFailedFetchAfterSwitchingTheFilterDoesNotShowTheOldRows() {
        runs.history = listOf(summary("1", "A"), summary("2", "B", "errored"))
        show()
        waitFor("history:1")
        runs.failure = IllegalStateException("read failed")
        tag("result:errored").performClick()
        waitFor("history-error")
        tag("history-error").assertTextEquals("Could not load this screen.")
        assertTrue("another filter's rows stay hidden", !has("history:1") && !has("history:2"))
    }

    @Test fun categoryChipFiltersByLineageOid() {
        val desserts = Category(5, "Desserts")
        runs.history = listOf(summary("1", "Cake", oid = "oid-a"), summary("2", "Bread", oid = "oid-b"), summary("3", "Gone", oid = "oid-c"))
        show(FakeLibrary(listOf(lineage("oid-a", desserts), lineage("oid-b")), listOf(desserts)))
        waitFor("category:5")
        waitFor("history:3")
        tag("category:5").performClick()
        waitGone("history:2")
        tag("history:1").assertIsDisplayed()
        assertTrue(!has("history:3"))
        tag("category:uncategorized").performClick()
        waitFor("history:2")
        waitGone("history:1")
        tag("history:3").assertIsDisplayed()
        tag("category:all").performClick()
        waitFor("history:1")
    }

    @Test fun groupsByLocalDay() {
        runs.history = listOf(
            summary("1", "A", finishedAt = at("2026-11-17T09:00:00Z")),
            summary("2", "B", finishedAt = at("2026-11-16T22:00:00Z")),
            summary("3", "C", finishedAt = at("2026-11-10T08:00:00Z")),
        )
        show()
        waitFor("history:3")
        tag("day:0").assertTextEquals("Today")
        tag("day:1").assertTextEquals("Yesterday")
        val medium = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(UTC).format(Instant.parse("2026-11-10T08:00:00Z"))
        tag("day:2").assertTextEquals(medium)
        val top = { t: String -> tag(t).fetchSemanticsNode().boundsInRoot.top }
        assertTrue("day order", top("day:0") < top("history:1") && top("history:1") < top("day:1") && top("day:1") < top("history:2"))
        assertTrue("day order", top("history:2") < top("day:2") && top("day:2") < top("history:3"))
    }

    @Test fun emptyAndCappedLines() {
        show()
        waitFor("history-empty")
        tag("history-empty").assertTextEquals("No finished runs yet.")
        runs.history = (1..501).map { summary("$it", "W$it", finishedAt = NOW - it * 1000L) }
        runs.emitChange()
        waitFor("history-cap")
        tag("history-cap").assertTextEquals("Showing the newest 500 runs.")
    }

    @Test fun zoneLineShowsTheOffset() {
        assertEquals("Times are Europe/Berlin (UTC+01:00)", zoneLine(ZoneId.of("Europe/Berlin"), at("2026-11-17T12:00:00Z")))
        assertEquals("Times are America/St_Johns (UTC-03:30)", zoneLine(ZoneId.of("America/St_Johns"), at("2026-11-17T12:00:00Z")))
        assertEquals("Times are UTC (UTC+00:00)", zoneLine(UTC, at("2026-11-17T12:00:00Z")))
    }

    @Test fun recordShowsHeaderParamsLogAndOutputs() {
        runs.historyRecords["r"] = record()
        showRecord()
        waitFor("value:Final state")
        tag("record-title").assertTextEquals("RW-7 · Crème Brûlée v2.0.0")
        tag("value:Final state").assertTextEquals("Stopped")
        tag("value:Duration").assertTextEquals("20m 30s")
        tag("record-zone").assertTextEquals("Times are UTC (UTC+00:00)")
        tag("record-params").assertTextEquals("eggs = 4 · sugar = 100g")
        scrollTo("log-name:a")
        tag("log-name:a").assertTextEquals("Mix (1 of 2)")
        tag("log-name:b").assertTextEquals("Mix (2 of 2)")
        tag("log-name:c").assertTextEquals("Sign")
        tag("log-time:a").assertTextEquals("11:00:00–11:05:00")
        tag("log-result:a").assertTextEquals("Completed")
        tag("log-in:a").assertTextEquals("In: speed = 2")
        tag("log-out:a").assertTextEquals("Out: ok = yes")
        tag("log-entered:b").assertTextEquals("Entered: Any Text = three · Colors = Red, Blue")
        compose.onAllNodes(hasTestTag("log-entered:a"), useUnmergedTree = true).assertCountEquals(0)
        scrollTo("record-outputs")
        tag("record-outputs").assertTextEquals("yield = 6")
    }

    @Test fun aTraceCutByTheSizeGuardSaysEntriesWereLeftOut() {
        val base = record()
        val marker = JsonObject(mapOf(
            "step_oid" to JsonPrimitive(""), "state" to JsonPrimitive("WARNING"), "order" to JsonPrimitive(200),
            "timestamp" to JsonPrimitive(at("2026-11-17T11:08:30Z")),
            "error" to JsonPrimitive("1234 trace entries left out to keep this record readable"),
        ))
        runs.historyRecords["r"] = base.copy(row = base.row.copy(trace = JsonArray(listOf(marker))))
        showRecord()
        waitFor("record-list")
        scrollTo("log-name:trace-gap-0")
        tag("log-name:trace-gap-0").assertTextEquals("1234 trace entries left out to keep this record readable")
        tag("log-time:trace-gap-0").assertTextEquals("11:08:30")
    }

    @Test fun aFailedStepRunReadsErrored() {
        val base = record()
        runs.historyRecords["r"] = base.copy(stepRuns = base.stepRuns.map { if (it.id == "d") it.copy(result = "failed") else it })
        showRecord()
        waitFor("record-list")
        scrollTo("log-result:d")
        tag("log-result:d").assertTextEquals("Errored")
    }

    @Test fun recordShowsTheStopReason() {
        runs.historyRecords["r"] = record(listOf(stopEvent("out of milk"), stopEvent(null, "abort", "escalate", "2026-11-17T11:16:00Z", id = 2)))
        showRecord()
        waitFor("record-list")
        compose.onNodeWithTag("record-list").performScrollToNode(hasText("Stop requested — reason: out of milk"))
        compose.onNodeWithText("Stop requested — reason: out of milk", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("record-list").performScrollToNode(hasText("Abort requested (escalated)"))
    }

    @Test fun signatureLineSaysRulesNotCheckedWhenTheStepAuthoredThem() {
        runs.historyRecords["r"] = record()
        runs.specs["inst-r"] = SPEC
        showRecord()
        waitFor("record-list")
        scrollTo("sig:g1")
        tag("sig:g1").assertTextEquals("Signed by Ann · \"Approved\" · Yes · 11:10:00 · fingerprint or face · rules not checked")
        scrollTo("sig:g2")
        tag("sig:g2").assertTextEquals("Signed by Ann · 11:12:00 · screen lock")
    }

    @Test fun aDeviceLockSignatureSaysFingerprintFaceOrScreenLock() {
        val base = record()
        runs.historyRecords["r"] = base.copy(
            signatures = listOf(signature("g1", "s-plain", at("2026-11-17T11:12:00Z"), "device_lock", meaning = null, decision = null)),
        )
        runs.specs["inst-r"] = SPEC
        showRecord()
        waitFor("record-list")
        scrollTo("sig:g1")
        tag("sig:g1").assertTextEquals("Signed by Ann · 11:12:00 · fingerprint, face or screen lock")
    }

    @Test fun recordLoadFailure() {
        showRecord("missing")
        waitFor("record-error")
        tag("record-error").assertTextEquals("Could not load the record")
    }

    // ── schedule passes (design 2026-11-08 §12c) ──

    @Test fun aFinishedPassIsListedAmongRunsByFinishTime() {
        runs.history = listOf(
            summary("1", "Newest", finishedAt = at("2026-11-17T11:30:00Z")),
            summary("2", "Oldest", finishedAt = at("2026-11-17T09:00:00Z")),
        )
        schedules.history = listOf(pass("p1", at("2026-11-17T10:00:00Z"), problems = 1))
        show()
        waitFor("history-pass:p1")
        tag("ptitle:p1").assertTextEquals("Schedule Morning bake")
        tag("presult:p1").assertTextEquals("Problems")
        tag("pmeta:p1").assertTextEquals("RS-3 pass 2 · 1 completed, 1 with problems · finished 10:00 · 5m 00s")
        val top = { t: String -> tag(t).fetchSemanticsNode().boundsInRoot.top }
        assertTrue("newest finished first", top("history:1") < top("history-pass:p1") && top("history-pass:p1") < top("history:2"))
        tag("history-pass:p1").performClick()
        compose.runOnIdle { assertEquals("p1", openedPass) }
        assertEquals(null, opened)
    }

    @Test fun aStateFilterHidesPasses() {
        runs.history = listOf(summary("1", "A"), summary("2", "B", "errored"))
        schedules.history = listOf(pass("p1", at("2026-11-17T10:00:00Z")))
        show()
        waitFor("history-pass:p1")
        tag("presult:p1").assertTextEquals("Done")
        tag("result:errored").performClick()
        waitGone("history-pass:p1")
        tag("history:2").assertIsDisplayed()
        tag("result:all").performClick()
        waitFor("history-pass:p1")
        // A search finds a pass by its schedule name or label.
        tag("history-search").performTextInput("morning")
        waitGone("history:1")
        tag("history-pass:p1").assertIsDisplayed()
    }

    @Test fun aPassShowsEachWorkflowWithItsValuesAndEnding() {
        schedules.historyDetails["p1"] = PASS_ROW
        showPass("p1")
        waitFor("pass-workflow:0")
        tag("pass-title").assertTextEquals("RS-3 pass 2")
        tag("pass-value:Schedule").assertTextEquals("Morning bake")
        tag("pass-value:Scheduled").assertTextEquals("Tue Nov 17, 09:00 (started late)")
        tag("pass-value:Ran").assertTextEquals("Tue Nov 17, 09:10 to Tue Nov 17, 09:15 (5m 30s)")
        tag("pass-value:Result").assertTextEquals("1 completed, 1 with problems")
        tag("pass-zone").assertTextEquals("Times are in UTC.")
        tag("pass-wf-name:0").assertTextEquals("Mix dough v1.2.0")
        tag("pass-wf-result:0").assertTextEquals("Completed")
        tag("pass-wf-label:0").assertTextEquals("RW-11")
        tag("pass-wf-started:0").assertTextEquals("Started Tue Nov 17, 09:10")
        tag("pass-wf-finished:0").assertTextEquals("Finished Tue Nov 17, 09:14")
        tag("pass-wf-value:0:BatchId").assertTextEquals("B-7")
        tag("pass-wf-value:0:Note").assertTextEquals("—")
        compose.onNodeWithTag("pass-list").performScrollToNode(hasTestTag("pass-workflow:1"))
        tag("pass-wf-name:1").assertTextEquals("↳ Label jars v1.2.0")
        tag("pass-wf-result:1").assertTextEquals("Failed to start")
        tag("pass-wf-detail:1").assertTextEquals("BatchId has no value from RW-11")
        assertTrue("a run that never started has no label or finish", !has("pass-wf-finished:1") && !has("pass-wf-label:1"))
        assertTrue("no starting values", !has("pass-wf-value:1:BatchId"))
    }

    @Test fun theNewest500CountRunsAndPassesTogether() {
        val runsList = (1..499).map { summary("$it", "W$it", finishedAt = NOW - it * 60_000L) }
        val passes = listOf(pass("new", NOW), pass("old", NOW - 1_000 * 60_000L))
        val (keptRuns, keptPasses, capped) = mergeNewest(runsList, passes, runsCapped = false)
        assertEquals(499, keptRuns.size)
        assertEquals(listOf("new"), keptPasses.map { it.id })
        assertTrue("501 rows together are capped", capped)
        val (r2, p2, c2) = mergeNewest(runsList.take(10), passes, runsCapped = false)
        assertEquals(10 to 2, r2.size to p2.size)
        assertTrue(!c2)
    }

    @Test fun anUnreadablePassStillShowsTheRuns() {
        runs.history = listOf(summary("1", "A"), summary("2", "B"))
        schedules.historyFailure = IllegalStateException("bad schedule_history row")
        show()
        waitFor("history:2")
        tag("history:1").assertIsDisplayed()
        assertTrue("a failed pass read does not fail the list", !has("history-error"))
        // A later change still refetches: the runs follow it.
        runs.history = listOf(summary("1", "A"), summary("2", "B"), summary("3", "C"))
        runs.emitChange()
        waitFor("history:3")
    }

    @Test fun thePassReadIsBounded() {
        show()
        waitFor("history-empty")
        compose.runOnIdle { assertEquals(HISTORY_CAP + 1, schedules.historyLimits.last()) }
    }

    @Test fun aNullStartingValueIsEmptyNotTheTextNull() {
        val w = JsonObject(wf("ir-1", "Mix", "finished", "completed", "RW-1", null, null, mapOf("A" to "x")) +
            ("startingValues" to JsonObject(mapOf("A" to JsonNull, "B" to JsonPrimitive("null")))))
        val view = passView(PASS_ROW.copy(workflows = JsonArray(listOf(w))), UTC)
        assertEquals(listOf("A" to "—", "B" to "null"), view.workflows.single().values)
    }

    @Test fun aMissingPassSaysSo() {
        showPass("gone")
        waitFor("pass-error")
        tag("pass-error").assertTextEquals("Could not load the record")
    }

    // ── delete (design 2026-12-19) ──

    private fun swipeLeft(t: String) = tag(t).performTouchInput { swipeLeft() }

    @Test fun swipeLeftAsksAndCancelKeepsTheRow() {
        runs.history = listOf(summary("1", "A"), summary("2", "B"))
        show()
        waitFor("history:1")
        swipeLeft("history:1")
        waitFor("delete-dialog")
        compose.onNodeWithText("Delete this record? This cannot be undone.").assertIsDisplayed()
        tag("delete-cancel").performClick()
        waitGone("delete-dialog")
        tag("history:1").assertIsDisplayed()
        assertTrue("nothing deleted", runs.deletedHistory.isEmpty())
        assertEquals("the swipe did not open the record", null, opened)
    }

    @Test fun swipeLeftThenDeleteRemovesTheRun() {
        runs.history = listOf(summary("1", "A"), summary("2", "B"))
        show()
        waitFor("history:1")
        swipeLeft("history:1")
        waitFor("delete-dialog")
        tag("delete-confirm").performClick()
        waitGone("history:1")
        tag("history:2").assertIsDisplayed()
        assertEquals(listOf(listOf("1")), runs.deletedHistory.toList())
        assertTrue(schedules.deletedHistory.isEmpty())
        assertTrue(!has("delete-dialog") && !has("delete-error"))
    }

    @Test fun aPassIsDeletedBySwipe() {
        runs.history = listOf(summary("1", "A"))
        schedules.history = listOf(pass("p1", at("2026-11-17T10:00:00Z")))
        show()
        waitFor("history-pass:p1")
        swipeLeft("history-pass:p1")
        waitFor("delete-dialog")
        tag("delete-confirm").performClick()
        compose.waitUntil(5_000) { schedules.deletedHistory.isNotEmpty() }
        runs.emitChange() // the app has one change feed for both gateways (ScheduleGateway.changes = RunGateway.changes); the fakes have two
        waitGone("history-pass:p1")
        tag("history:1").assertIsDisplayed()
        assertEquals(listOf(listOf("p1")), schedules.deletedHistory.toList())
        assertTrue(runs.deletedHistory.isEmpty())
    }

    @Test fun aFailedDeleteSaysSoAndKeepsTheRow() {
        runs.history = listOf(summary("1", "A"))
        runs.failNextWrite["deleteHistory"] = IllegalStateException("disk")
        show()
        waitFor("history:1")
        swipeLeft("history:1")
        waitFor("delete-dialog")
        tag("delete-confirm").performClick()
        waitFor("delete-error")
        tag("delete-error").assertTextEquals("Could not delete. Nothing was removed.")
        tag("delete-error-ok").performClick()
        waitGone("delete-error")
        tag("history:1").assertIsDisplayed()
    }

    @Test fun deleteOlderCountsAndDeletesOnlyTheSearch() {
        val old = at("2026-10-01T08:00:00Z")
        runs.history = listOf(summary("new", "Alpha new"), summary("a", "Alpha", finishedAt = old), summary("b", "Beta", finishedAt = old))
        schedules.history = listOf(pass("p1", old)) // "Morning bake": not in the search
        show()
        waitFor("history:a")
        tag("history-search").performTextInput("alpha")
        waitGone("history:b")
        tag("delete-older").performClick()
        waitFor("older-dialog")
        tag("older-date").assertTextEquals("18 Oct 2026") // 30 days before 17 Nov 2026
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Delete 1 record finished before 18 Oct 2026? This cannot be undone."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        tag("older-count").assertTextEquals("Delete 1 record finished before 18 Oct 2026? This cannot be undone.")
        tag("older-confirm").assertIsEnabled().performClick()
        waitGone("older-dialog")
        waitGone("history:a")
        tag("history:new").assertIsDisplayed()
        assertEquals(listOf(listOf("a")), runs.deletedHistory.toList())
        assertTrue("the pass is outside the search", schedules.deletedHistory.all { it.isEmpty() })
        assertEquals(listOf("new", "b"), runs.history.map { it.id })
    }

    @Test fun deleteOlderCountsPassesAndRunsPlural() {
        val old = at("2026-10-01T08:00:00Z")
        runs.history = listOf(summary("a", "Alpha", finishedAt = old), summary("b", "Beta", finishedAt = old))
        schedules.history = listOf(pass("p1", old))
        show()
        waitFor("history:a")
        tag("delete-older").performClick()
        waitFor("older-dialog")
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Delete 3 records finished before 18 Oct 2026? This cannot be undone."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        tag("older-confirm").performClick()
        waitGone("older-dialog")
        assertEquals(listOf(listOf("a", "b")), runs.deletedHistory.toList())
        assertEquals(listOf(listOf("p1")), schedules.deletedHistory.toList())
    }

    @Test fun deleteOlderWithNothingDisablesDelete() {
        runs.history = listOf(summary("1", "A"))
        show()
        waitFor("history:1")
        tag("delete-older").performClick()
        waitFor("older-dialog")
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("No records finished before 18 Oct 2026 match the current search."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        tag("older-confirm").assertIsNotEnabled()
        tag("older-cancel").performClick()
        waitGone("older-dialog")
        assertTrue(runs.deletedHistory.isEmpty())
    }

    @Test fun aFailedReadForDeleteOlderSaysSo() {
        runs.history = listOf(summary("a", "Alpha", finishedAt = at("2026-10-01T08:00:00Z")))
        show()
        waitFor("history:a")
        tag("delete-older").performClick()
        waitFor("older-dialog")
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Delete 1 record finished before 18 Oct 2026? This cannot be undone."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        runs.failure = IllegalStateException("read failed")
        tag("older-confirm").performClick()
        waitFor("delete-error")
        tag("delete-error").assertTextEquals("Could not delete. Nothing was removed.")
        assertTrue(runs.deletedHistory.isEmpty())
    }

    @Test fun deleteOlderReachesPastTheNewest500() {
        val newer = (1..HISTORY_CAP + 1).map { summary("n$it", "N") }
        runs.history = newer + summary("old", "Old", finishedAt = at("2026-10-01T08:00:00Z"))
        schedules.history = listOf(pass("p1", at("2026-10-01T08:00:00Z")))
        show()
        waitFor("history:n1")
        tag("delete-older").performClick()
        waitFor("older-dialog")
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Delete 2 records finished before 18 Oct 2026? This cannot be undone."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        tag("older-confirm").performClick()
        waitGone("older-dialog")
        assertEquals(listOf(listOf("old")), runs.deletedHistory.toList())
        assertTrue("passes are never all read with their JSON", schedules.historyLimits.none { it > HISTORY_CAP + 1 })
    }

    @Test fun aScreenReaderDeletesWithTheRowsDeleteAction() {
        runs.history = listOf(summary("1", "A"))
        schedules.history = listOf(pass("p1", at("2026-11-17T10:00:00Z")))
        show()
        waitFor("history:1")
        for (rowTag in listOf("history:1", "history-pass:p1")) {
            // The merged node is what a screen reader focuses.
            val actions = compose.onNodeWithTag(rowTag).fetchSemanticsNode().config
                .getOrElse(androidx.compose.ui.semantics.SemanticsActions.CustomActions) { emptyList() }
            assertEquals("$rowTag has a Delete action", listOf("Delete"), actions.map { it.label })
            compose.runOnUiThread { actions.single().action() }
            waitFor("delete-dialog")
            tag("delete-cancel").performClick()
            waitGone("delete-dialog")
        }
    }

    @Test fun theDialogIsUsableAgainWhenTheScreenIsRestoredDuringADelete() {
        runs.history = listOf(summary("1", "A"))
        runs.deleteGate = kotlinx.coroutines.CompletableDeferred()
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restore.setContent {
            val vm: HistoryViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                factory = HistoryViewModel.Factory(runs, FakeLibrary(emptyList()), schedules, clock = { NOW }, zone = { UTC }),
            )
            HistoryScreen(vm, onOpen = { opened = it }, onOpenPass = { openedPass = it })
        }
        waitFor("history:1")
        swipeLeft("history:1")
        waitFor("delete-dialog")
        tag("delete-confirm").performClick()
        compose.waitForIdle()
        restore.emulateSavedInstanceStateRestore() // a rotation while the write waits for the engine
        waitFor("delete-dialog")
        tag("delete-cancel").assertIsEnabled().performClick()
        waitGone("delete-dialog")
        runs.deleteGate?.complete(Unit)
    }
}
