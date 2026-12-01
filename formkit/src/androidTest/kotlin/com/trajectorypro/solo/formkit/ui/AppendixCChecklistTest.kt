package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.StepButtons
import com.trajectorypro.solo.formkit.buttons.buttonStates
import com.trajectorypro.solo.formkit.buttons.prepareStepDocument
import com.trajectorypro.solo.formkit.color.ContrastGuard
import com.trajectorypro.solo.formkit.layout.tierFor
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.SignatureDraft
import com.trajectorypro.solo.formkit.state.SignatureMode
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.Corpus
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import com.trajectorypro.solo.formkit.testkit.Goldens
import com.trajectorypro.solo.formkit.ui.Docs.withTallContent
import com.trajectorypro.solo.formkit.ui.blocks.ButtonLookKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * FormKit spec Appendix C, items 1-12, as structural checks: tier, row ids per section, blocks per
 * grid line, spans, visibility, labels and enabled states (pixel equality with the web goldens is
 * not expected). Items 13-14 (submit bodies, drafts) belong to Plan 5; see FORMKIT_CONFORMANCE.md.
 */
@RunWith(AndroidJUnit4::class)
class AppendixCChecklistTest {
    @get:Rule
    val rule = createComposeRule()

    private val clock = FakeFormClock()
    private lateinit var state: StepFormState
    private var width by mutableStateOf(380)

    private fun edge(name: String): JsonObject = Corpus.all().first { it.first == "corpus/edge/$name.json" }.second

    private fun newState(doc: JsonObject, mode: SignatureMode = SignatureMode.DeviceLock) =
        StepFormState("step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), clock, mode)

    /** The bare viewport (no button frame). */
    private fun show(doc: JsonObject, w: Int = 380) {
        width = w
        state = newState(doc)
        rule.setContent { Forced(width.dp, 900.dp) { FormDocumentView(state, FormHost()) } }
        rule.waitForIdle()
    }

    // ---- structure readers: all read from the semantics tree ----

    private fun tagPrefix(prefix: String) = SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun SemanticsNode.tag() = config[SemanticsProperties.TestTag]
    private fun SemanticsNode.y() = positionInRoot.y.roundToInt()
    private fun SemanticsNode.x() = positionInRoot.x.roundToInt()

    private fun tier() = rule.onNodeWithTag(FormTags.VIEWPORT).fetchSemanticsNode().config[FormTierKey]

    /** Row ids of a section, top to bottom. */
    private fun rows(section: String): List<String> =
        rule.onAllNodes(tagPrefix("row:") and hasAnyAncestor(hasTestTag(FormTags.section(section))))
            .fetchSemanticsNodes().sortedBy { it.y() }.map { it.tag().removePrefix("row:") }

    /** Block ids of a row, grouped by grid line (blocks on one line share a top), left to right. */
    private fun lines(row: String): List<List<String>> =
        rule.onAllNodes(tagPrefix("block:") and hasAnyAncestor(hasTestTag(FormTags.row(row))))
            .fetchSemanticsNodes().groupBy { it.y() }.toSortedMap().values
            .map { line -> line.sortedBy { it.x() }.map { it.tag().removePrefix("block:") } }

    private fun blockWidth(id: String) = rule.onNodeWithTag(FormTags.block(id)).layoutBounds().let { (it.right - it.left).value }
    private fun blockHeight(id: String) = rule.onNodeWithTag(FormTags.block(id)).layoutBounds().let { (it.bottom - it.top).value }

    private fun present(id: String) = rule.onAllNodesWithTag(FormTags.block(id)).fetchSemanticsNodes().isNotEmpty()

    private fun resize(w: Int) {
        width = w
        rule.waitForIdle()
    }

    // ---- 1 ----

    @Test
    fun item01_tierFromContainerWidth() {
        show(Docs.kitchenSink(), 380)
        val expected = listOf(
            380 to "phone", 768 to "tablet", 1440 to "base",
            599 to "phone", 600 to "tablet", 1023 to "tablet", 1024 to "base",
        )
        for ((w, t) in expected) {
            resize(w)
            assertEquals("tier at $w dp", t, tier())
            assertEquals(t, tierFor(w.toFloat()).key)
        }
    }

    // ---- 2 ----

    @Test
    fun item02_cascadePhoneTabletBase_span() {
        show(Docs.kitchenSink(), 1440)
        // ks-r2: input and textarea span 6 on base, 12 on phone; ks-r3 has no phone span, so it keeps 6.
        for (w in listOf(1440, 768)) {
            resize(w)
            assertEquals("ks-r2 at $w", listOf(listOf("ks-input", "ks-textarea")), lines("ks-r2"))
            assertEquals("ks-r3 at $w", listOf(listOf("ks-checkbox", "ks-radio")), lines("ks-r3"))
        }
        resize(380)
        assertEquals(listOf(listOf("ks-input"), listOf("ks-textarea")), lines("ks-r2"))
        assertEquals(listOf(listOf("ks-checkbox", "ks-radio")), lines("ks-r3"))
        // Phone span 12 = the whole row; base 6 = half of it plus half a gap.
        val rowW = 380f - 32f
        assertEquals(rowW, blockWidth("ks-input"), 1f)
        assertEquals(rowW, blockWidth("ks-textarea"), 1f)
        assertEquals((rowW - 11 * 16f) / 12 * 6 + 5 * 16f, blockWidth("ks-checkbox"), 1.5f)
    }

    @Test
    fun item02_cascadePhoneTabletBase_orderVisibleSizeScale() {
        val doc = Docs.json(
            """{"version":2,"sections":[{"id":"s","role":"content","rows":[
              {"id":"ord","blocks":[
                {"id":"p","type":"text","content":"P","layout":{"span":{"base":6},"order":{"base":2,"phone":1}}},
                {"id":"q","type":"text","content":"Q","layout":{"span":{"base":6},"order":{"base":1,"phone":2}}}]},
              {"id":"sz","blocks":[{"id":"big","type":"text","content":"Size","size":"xl","sizeAt":{"phone":"sm"}}]},
              {"id":"sc","blocks":[{"id":"pic","type":"image","src":"pump.jpg","scalePercent":50,
                "scalePercentAt":{"phone":100},"layout":{"aspectRatio":"1/1"}}]}]}]}""",
        )
        show(doc, 1440)
        // order: base puts q before p; the phone's own order reverses it, tablet follows base.
        for (w in listOf(1440, 768)) {
            resize(w)
            assertEquals("order at $w", listOf(listOf("q", "p")), lines("ord"))
        }
        val baseHeight = blockHeight("big")
        resize(768)
        assertEquals(baseHeight, blockHeight("big"), 0.5f)
        resize(380)
        assertEquals(listOf(listOf("p", "q")), lines("ord"))
        assertTrue("phone size sm is smaller: ${blockHeight("big")} vs $baseHeight", blockHeight("big") < baseHeight - 8f)
        // scale: half the cell on base and tablet, the full cell on phone.
        val phoneBox = rule.onNodeWithTag("control:pic").layoutBounds()
        assertEquals(blockWidth("pic"), (phoneBox.right - phoneBox.left).value, 1f)
        resize(1440)
        val baseBox = rule.onNodeWithTag("control:pic").layoutBounds()
        assertEquals(blockWidth("pic") / 2, (baseBox.right - baseBox.left).value, 1f)
    }

    @Test
    fun item02_cascadePhoneTabletBase_visibleOnCorpusDocument() {
        show(edge("edge-hidden-buttons"), 1440)
        assertTrue(present("b-cont") && present("b-yes") && present("b-no"))
        resize(768) // tablet: continue follows base (shown), yes has tablet false
        assertTrue(present("b-cont"))
        assertFalse(present("b-yes"))
        assertTrue(present("b-no"))
        resize(380) // phone: continue and yes hidden
        assertFalse(present("b-cont"))
        assertFalse(present("b-yes"))
        assertTrue(present("b-no"))
    }

    // ---- 3 ----

    @Test
    fun item03_rowsAtResolution() {
        show(edge("edge-rowsat"), 1440)
        // Desktop: the authored rows; every text block spans the whole row, so one block per line.
        assertEquals(listOf("r1", "r2"), rows("s-content"))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), lines("r1"))
        assertEquals(listOf("r3", "r4"), rows("s-two"))
        for (w in listOf(768, 380)) { // the phone has no arrangement of its own and uses the tablet's
            resize(w)
            // Unknown id `zzz` skipped; the repeated row id lr1 and the empty row dropped; leftovers follow
            // in their own rows (c from r1, e from r2).
            assertEquals("s-content at $w", listOf("lr1", "~tablet", "r1", "r2"), rows("s-content"))
            assertEquals(listOf(listOf("a"), listOf("b")), lines("lr1"))
            assertEquals(listOf(listOf("d")), lines("~tablet"))
            assertEquals(listOf(listOf("c")), lines("r1"))
            assertEquals(listOf(listOf("e")), lines("r2"))
            // s-two: the arrangement reorders g before f; r3 is spent, r4 stays.
            assertEquals(listOf("t1", "r4"), rows("s-two"))
            assertEquals(listOf(listOf("g"), listOf("f")), lines("t1"))
            // A block is never lost.
            for (id in listOf("a", "b", "c", "d", "e", "f", "g", "h")) assertTrue("$id at $w", present(id))
        }
    }

    // ---- 4 ----

    @Test
    fun item04_gridWrappingHiddenOrderAndBlockLimits() {
        val doc = Docs.json(
            """{"version":2,"sections":[{"id":"s","role":"content","rows":[
              {"id":"wrap","blocks":[
                {"id":"w1","type":"text","content":"1","layout":{"span":{"base":8}}},
                {"id":"w2","type":"text","content":"2","layout":{"span":{"base":8}}},
                {"id":"w3","type":"text","content":"3","layout":{"span":{"base":4}}}]},
              {"id":"hid","blocks":[
                {"id":"h1","type":"text","content":"1","layout":{"span":{"base":6}}},
                {"id":"h2","type":"text","content":"2","layout":{"span":{"base":6},"visible":{"base":false,"phone":true}}},
                {"id":"h3","type":"text","content":"3","layout":{"span":{"base":6}}}]},
              {"id":"ord","blocks":[
                {"id":"o3","type":"text","content":"3","layout":{"span":{"base":3},"order":{"base":3}}},
                {"id":"o-","type":"text","content":"-","layout":{"span":{"base":3}}},
                {"id":"o0","type":"text","content":"0","layout":{"span":{"base":3},"order":{"base":0}}},
                {"id":"o1","type":"text","content":"1","layout":{"span":{"base":3},"order":{"base":1}}}]},
              {"id":"lim","blocks":[
                {"id":"in","type":"textInput","fieldName":"f","label":"Capped","layout":{"maxWidth":{"rem":10}}},
                {"id":"tall","type":"textarea","fieldName":"g","label":"Tall","layout":{"minHeight":{"rem":12}}}]},
              {"id":"lim2","blocks":[{"id":"cap-area","type":"textarea","fieldName":"h","label":"Area","layout":{"maxWidth":{"rem":10}}}]},
              {"id":"lim3","blocks":[{"id":"cap-sig","type":"esignature","fieldName":"sig","layout":{"maxWidth":{"rem":10}}}]},
              {"id":"lim4","blocks":[{"id":"cap-timer","type":"timer","label":"T","fieldName":"t","durationSeconds":60,"direction":"countdown","layout":{"maxWidth":{"rem":10}}}]},
              {"id":"lim5","blocks":[{"id":"cap-btn-long","type":"button","label":"A very long button label that cannot fit inside the cap","outputValue":"a","layout":{"maxWidth":{"rem":10}}}]},
              {"id":"lim6","blocks":[{"id":"cap-btn-end","type":"button","label":"Go","outputValue":"b","layout":{"maxWidth":{"rem":10},"align":"end"}}]},
              {"id":"lim7","blocks":[{"id":"cap-check","type":"checkbox","fieldName":"cc","label":"Parts","options":[{"label":"A","value":"a"}],"layout":{"maxWidth":{"rem":10}}}]},
              {"id":"lim8","blocks":[{"id":"cap-radio","type":"radio","fieldName":"cr","label":"Pick","options":[{"label":"A","value":"a"}],"layout":{"maxWidth":{"rem":10}}}]}]}]}""",
        )
        show(doc, 1440)
        // Spans 8 + 8 wrap; 4 then fits behind the second 8; no back-fill into the first line.
        assertEquals(listOf(listOf("w1"), listOf("w2", "w3")), lines("wrap"))
        val rowW = 1440f - 32f
        assertEquals(8 * (rowW - 11 * 16f) / 12 + 7 * 16f, blockWidth("w1"), 1.5f)
        // A hidden block takes no cell at all; the others close the gap.
        assertFalse(present("h2"))
        assertEquals(listOf(listOf("h1", "h3")), lines("hid"))
        // No order and order 0 are both automatic and come before 1-12, in document order.
        assertEquals(listOf(listOf("o-", "o0", "o1", "o3")), lines("ord"))
        // maxWidth and minHeight bound the block's content, not its cell.
        assertEquals(1408f, blockWidth("in"), 1f)
        assertTrue("min height ${blockHeight("tall")}", blockHeight("tall") >= 192f)
        // A capped block's content fills min(cell, maxWidth): 160 dp (10 rem) here, whatever its own content is.
        val capped = listOf("in", "cap-area", "cap-sig", "cap-timer")
        fun contentWidth(id: String) = rule.onNodeWithTag("content:$id").layoutBounds().let { (it.right - it.left).value }
        for (id in capped) assertEquals("$id content at 1440", 160f, contentWidth(id), 0.5f)
        // The control sits inside the frame's 12 dp horizontal padding: the cap minus 2 x 12 dp.
        assertEquals("text input control at 1440", 136f, rule.onNodeWithTag("control:in").layoutBounds().let { (it.right - it.left).value }, 1f)
        // Choice groups obey maxWidth too: their option rows fill min(cell, 10 rem) = 160 dp.
        for (id in listOf("cap-check", "cap-radio")) {
            assertEquals("$id option row at 1440", 160f, rule.onNodeWithTag("option:$id:0").layoutBounds().let { (it.right - it.left).value }, 0.5f)
        }
        // Capped button: no wider than the cap, and align still places it in the cell.
        val longBtn = rule.onNodeWithTag("button:cap-btn-long").layoutBounds()
        assertEquals("long capped button", 160f, (longBtn.right - longBtn.left).value, 0.5f)
        assertEquals(rule.onNodeWithTag(FormTags.block("cap-btn-long")).layoutBounds().left.value, longBtn.left.value, 0.5f)
        val endBtn = rule.onNodeWithTag("button:cap-btn-end").layoutBounds()
        assertTrue("short capped button keeps its own width", (endBtn.right - endBtn.left).value < 160f)
        assertEquals(rule.onNodeWithTag(FormTags.block("cap-btn-end")).layoutBounds().right.value, endBtn.right.value, 0.5f)
        resize(380)
        for (id in capped) assertEquals("$id content at 380", 160f, contentWidth(id), 0.5f)
        resize(150)
        for (id in capped) assertEquals("$id content at 150 = cell", blockWidth(id), contentWidth(id), 0.5f)
        assertTrue("capped button never exceeds the cell", rule.onNodeWithTag("button:cap-btn-long").layoutBounds().let { (it.right - it.left).value } <= blockWidth("cap-btn-long") + 0.5f)
        resize(380)
        assertTrue(present("h2"))
        assertEquals(listOf(listOf("h1", "h2"), listOf("h3")), lines("hid"))
    }

    // ---- 5 ----

    private fun showStep(doc: JsonObject, fixed: Boolean, w: Int = 380, h: Int = 640, kind: StepKind = StepKind.CONTINUE) {
        width = w
        state = StepFormState("step-1", prepareStepDocument(doc, kind, fixed), emptyMap(), clock)
        val style = ButtonBarStyle(null, null, null, null)
        rule.setContent {
            FormTheme(dark = false) {
                Forced(width.dp, h.dp) {
                    StepForm(state, kind, if (fixed) style else null, FormHost(), BarAction(true) {}, BarAction(true) {}, null)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).layoutBounds()

    @Test
    fun item05_footerStickyOnLegacyAndFlowingAboveTheFixedRow() {
        // Legacy: the footer stays put while the content scrolls.
        showStep(Docs.kitchenSink(), fixed = false)
        assertEquals(listOf("ks-r9"), rows("ks-footer"))
        rule.onAllNodesWithTag(FormTags.FOOTER_RULE).assertCountEquals(1)
        val root = bounds(STEP_FORM_TAG)
        val before = bounds(FormTags.section("ks-footer"))
        assertEquals(root.bottom.value, before.bottom.value, 0.5f)
        rule.onNodeWithTag(FormTags.block("ks-esig")).performScrollTo()
        rule.waitForIdle()
        assertEquals(before.top.value, bounds(FormTags.section("ks-footer")).top.value, 0.5f)
        rule.onAllNodesWithTag(StepBarTags.BAR).assertCountEquals(0)
    }

    @Test
    fun item05_fixedRowFooterFlowsAndRowSitsAtTheBottomEvenUnderAShortForm() {
        showStep(edge("edge-strip").withTallContent(), fixed = true)
        // Only the mixed footer survives, without its button; it flows with the content above the row.
        assertEquals(listOf("fr2"), rows("f-mixed"))
        assertEquals(listOf(listOf("ft1")), lines("fr2"))
        rule.onAllNodesWithTag(FormTags.section("f-buttons")).assertCountEquals(0)
        assertTrue(bounds(FormTags.section("f-mixed")).top > bounds(StepBarTags.BAR).top)
        rule.onNodeWithTag(FormTags.block("ft1")).performScrollTo()
        rule.waitForIdle()
        assertTrue(bounds(FormTags.block("ft1")).bottom <= bounds(StepBarTags.BAR).top + 0.5.dp)
        assertEquals(bounds(STEP_FORM_TAG).bottom.value, bounds(StepBarTags.BAR).bottom.value, 0.5f)
    }

    @Test
    fun item05_theRowIsAtTheBottomUnderAShortForm() {
        showStep(Docs.oneRow("""{"id":"t","type":"text","content":"Short"}"""), fixed = true, h = 800)
        assertEquals(800f, bounds(StepBarTags.BAR).bottom.value, 0.5f)
        // Nothing but the row's own surface is below the form text.
        assertTrue(bounds(FormTags.block("t")).bottom < bounds(StepBarTags.BAR).top - 200.dp)
        assertEquals(FormColors.Light.surface, rule.onNodeWithTag(StepBarTags.BAR).fetchSemanticsNode().config[StepBarSurfaceKey])
    }

    // ---- 6 ----

    @Test
    fun item06_numberFilteringErrorAndBlankText() {
        val doc = Docs.oneRow(
            """{"id":"n1","type":"textInput","fieldName":"opt","inputMode":"number","label":"Optional"}""",
            """{"id":"n2","type":"textInput","fieldName":"req","inputMode":"number","label":"Required","required":true}""",
        )
        show(doc, 600)
        fun type(id: String, s: String) = s.forEach { rule.onNodeWithTag("control:$id").performTextInput(it.toString()) }
        fun text(name: String) = (state.values.value[name] as? FieldValue.Text)?.v
        // Letters are refused.
        type("n1", "12a")
        assertEquals("12", text("opt"))
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        // A lonely minus is kept; the error waits until the field loses focus (D10).
        type("n2", "-")
        assertEquals("-", text("req"))
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        rule.onNodeWithTag("control:n1").performClick()
        rule.onNodeWithText("Enter a number").assertExists()
        assertTrue("req" in state.gate.value.missing)
        // Spaces only: no error; missing only because it is required.
        state.setValues(emptyMap())
        rule.waitForIdle()
        type("n1", "  ")
        type("n2", "  ")
        assertEquals("  ", text("opt"))
        rule.onAllNodesWithText("Enter a number").assertCountEquals(0)
        assertEquals(listOf("req"), state.gate.value.missing)
    }

    // ---- 7 ----

    @Test
    fun item07_checkboxValuesInOptionOrder() {
        show(Docs.kitchenSink(), 380)
        rule.onNodeWithTag("option:ks-checkbox:1").performScrollTo().performClick() // bolts first
        rule.onNodeWithTag("option:ks-checkbox:0").performScrollTo().performClick() // then seals
        assertEquals(FieldValue.Choices(listOf("seals", "bolts")), state.values.value["checks"])
        rule.onNodeWithTag("option:ks-checkbox:0").performClick()
        assertEquals(FieldValue.Choices(listOf("bolts")), state.values.value["checks"])
    }

    // ---- 8 ----

    @Test
    fun item08_gate() {
        show(Docs.kitchenSink(), 380)
        // Required input and checkbox are missing; the e-signature does not block under DeviceLock (D4).
        assertEquals(listOf("serial", "checks"), state.gate.value.missing)
        // Spaces only is still missing.
        rule.onNodeWithTag("control:ks-input").performScrollTo().performTextInput("   ")
        assertEquals(listOf("serial", "checks"), state.gate.value.missing)
        rule.onNodeWithTag("control:ks-input").performTextInput("SN1")
        assertEquals(listOf("checks"), state.gate.value.missing)
        rule.onNodeWithTag("option:ks-checkbox:0").performScrollTo().performClick()
        assertTrue(state.gate.value.ok)
        // Host recompute after a host edit that clears the answers.
        state.setValues(emptyMap())
        assertEquals(listOf("serial", "checks"), state.gate.value.missing)
        state.setValues(mapOf("serial" to FieldValue.Text("x"), "checks" to FieldValue.Choices(listOf("seals"))))
        assertTrue(state.gate.value.ok)

        // A blockDone timer is missing until it has actually settled; the e-signature follows the draft.
        val timed = Docs.oneRow(
            """{"id":"t","type":"timer","label":"Soak","fieldName":"soak","durationSeconds":10,"direction":"countup","blockDone":true}""",
            """{"id":"e","type":"esignature","fieldName":"sig"}""",
        )
        val device = newState(timed)
        assertEquals(listOf("soak"), device.gate.value.missing)
        clock.advanceSeconds(11)
        device.tick()
        assertTrue(device.gate.value.ok)
        val credentials = newState(timed, SignatureMode.Draft(null))
        assertEquals(listOf("soak", "sig"), credentials.gate.value.missing)
        clock.advanceSeconds(11)
        credentials.tick()
        assertEquals(listOf("sig"), credentials.gate.value.missing)
        val signed = newState(timed, SignatureMode.Draft(SignatureDraft("op", "pw")))
        clock.advanceSeconds(11)
        signed.tick()
        assertTrue(signed.gate.value.ok)
    }

    // ---- 9 ----

    @Test
    fun item09_timers() {
        rule.mainClock.autoAdvance = false
        width = 380
        state = newState(Docs.kitchenSink())
        rule.setContent { Forced(width.dp, 900.dp) { FormDocumentView(state, FormHost()) } }
        rule.mainClock.advanceTimeByFrame()
        fun pass(seconds: Long) {
            clock.advanceSeconds(seconds)
            rule.mainClock.advanceTimeBy(1000)
        }
        assertEquals("05:00", displayText())
        pass(10)
        assertEquals("04:50", displayText())
        // Survives rotation and a tier change.
        for (w in listOf(1440, 380)) {
            width = w
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeByFrame()
            assertEquals("04:50", displayText())
        }
        // Stop records the clock: the field gets the elapsed seconds.
        clock.advanceSeconds(32)
        rule.onNodeWithTag("timer-stop:ks-timer").performScrollTo().performClick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(FieldValue.Text("42"), state.values.value["cure"])
        assertTrue("cure" in state.settledTimers.value)

        // A count-up timer settles at its duration after a long sleep, not at the (late) tick time.
        val up = newState(Docs.oneRow("""{"id":"u","type":"timer","label":"Up","fieldName":"up","durationSeconds":60,"direction":"countup"}"""))
        clock.advanceSeconds(3600)
        up.tick()
        assertEquals(FieldValue.Text("60"), up.values.value["up"])
        // A new step instance starts again.
        val again = newState(Docs.kitchenSink())
        assertNull(again.timers.value.getValue("ks-timer").settledSeconds)
        assertNull(again.values.value["cure"])
        assertFalse("cure" in again.settledTimers.value)
    }


    private fun displayText() =
        rule.onNodeWithTag("timer:ks-timer").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }

    // ---- 10 ----

    private fun compact(e: JsonElement) = Json.encodeToString(JsonElement.serializer(), e)

    @Test
    fun item10_withStepButtonsEqualsTheReferenceByteForByte() {
        val cases = Goldens.load("with-step-buttons")
        assertTrue("cases ${cases.size}", cases.size >= 200)
        for (c in cases) {
            val input = c.input as JsonObject
            val doc = input.getValue("doc").let { if (it is JsonNull) null else it as JsonObject }
            val kind = StepKind.fromKey((input.getValue("kind") as JsonPrimitive).content)!!
            assertEquals(c.case, compact(c.output), compact(StepButtons.withStepButtons(doc, kind)))
        }
        // And what the legacy step draws is that document: the kitchen sink's button became Continue.
        showStep(Docs.kitchenSink(), fixed = false)
        rule.onNodeWithTag("button:ks-button").assertExists()
        rule.onNodeWithText("Retry scan").assertExists()
        assertEquals(
            listOf(ButtonJob.CONTINUE),
            state.document.sections.flatMap { it.rows }.flatMap { it.blocks }
                .filterIsInstance<com.trajectorypro.solo.formkit.model.ButtonBlock>().mapNotNull { it.job },
        )
    }


    // ---- 11 ----

    private val openDoc get() = Docs.oneRow("""{"id":"t","type":"text","content":"Open gate"}""")

    private fun showBar(
        doc: JsonObject,
        kind: StepKind,
        w: Int,
        signed: Boolean,
        style: ButtonBarStyle,
        dark: Boolean = false,
    ) {
        width = w
        state = StepFormState("step-1", prepareStepDocument(doc, kind, true), emptyMap(), clock)
        val jobs = buttonStates(kind, state.gate.value, null, false, null, null, null)
        rule.setContent {
            FormTheme(dark = dark) {
                Forced(width.dp, 640.dp) {
                    StepForm(
                        state, kind, style, FormHost(jobs = jobs, signed = signed),
                        BarAction(true) {}, BarAction(true) {}, null,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun fill(job: ButtonJob) =
        rule.onNodeWithTag(StepBarTags.job(job)).fetchSemanticsNode().config[ButtonLookKey].fill

    @Test
    fun item11_fixedRowContinueSignedColouredAndBackStopOnce() {
        showBar(openDoc, StepKind.CONTINUE, 768, signed = true, style = ButtonBarStyle(null, "#16a34a", null, null))
        rule.onNodeWithText("Sign & Continue").assertExists()
        assertEquals(Color(0xFF16A34A), fill(ButtonJob.CONTINUE))
        rule.onAllNodesWithText("Back").assertCountEquals(1)
        rule.onAllNodesWithText("Stop").assertCountEquals(1)
        // One width decides: below 600 neither is drawn in the row.
        resize(380)
        rule.onAllNodesWithText("Back").assertCountEquals(0)
        rule.onAllNodesWithText("Stop").assertCountEquals(0)
        assertEquals(FormColors.Light.surface, rule.onNodeWithTag(StepBarTags.BAR).fetchSemanticsNode().config[StepBarSurfaceKey])
    }

    @Test
    fun item11_fixedRowYesNoLabelsAndGuardedColours() {
        showBar(openDoc, StepKind.YESNO, 768, signed = true, style = ButtonBarStyle(null, null, "#ffff00", "#16a34a"))
        rule.onNodeWithText("Sign & Yes").assertExists()
        rule.onNodeWithText("No").assertExists()
        rule.onAllNodesWithText("Sign & No").assertCountEquals(0)
        assertEquals(FormColors.Light.accent, fill(ButtonJob.YES)) // #ffff00 on white is unreadable
        assertEquals(Color(0xFF16A34A), fill(ButtonJob.NO))
    }

    @Test
    fun item11_aClosedGateDisablesTheRowAndDropsTheColour() {
        showBar(Docs.kitchenSink(), StepKind.CONTINUE, 768, signed = false, style = ButtonBarStyle(null, "#16a34a", null, null))
        rule.onNodeWithText("Continue").assertExists()
        rule.onNodeWithTag(StepBarTags.job(ButtonJob.CONTINUE)).assertIsNotEnabled()
        assertEquals(FormColors.Light.surface, fill(ButtonJob.CONTINUE))
    }

    // ---- 12 ----

    @Test
    fun item12_contrastGuardNumbers() {
        assertNull("#ffff00 on #ffffff is dropped (1.07:1)", ContrastGuard.guard("#ffff00", "#ffffff"))
        assertNull("#1e293b on #0f172a is dropped", ContrastGuard.guard("#1e293b", "#0f172a"))
        assertEquals("#3b82f6 on #0f172a is kept", "#3b82f6", ContrastGuard.guard("#3b82f6", "#0f172a"))
        // The reference ratios of these three cases are pinned by the JVM golden test.
        assertEquals(3, Goldens.load("colour-guard").count { it.case.endsWith("(C12)") })
    }

    @Test
    fun item12_guardedColoursOnTheDarkSurface() {
        showBar(openDoc, StepKind.YESNO, 768, signed = false, style = ButtonBarStyle(null, null, "#1e293b", "#16a34a"), dark = true)
        assertEquals(FormColors.Dark.accent, fill(ButtonJob.YES)) // slate on the dark surface is dropped
        assertEquals(Color(0xFF16A34A), fill(ButtonJob.NO)) // green stays readable
    }
}
