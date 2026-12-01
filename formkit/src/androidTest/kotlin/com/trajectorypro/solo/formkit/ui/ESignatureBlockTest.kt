package com.trajectorypro.solo.formkit.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ESignatureBlockTest {
    @get:Rule
    val rule = createComposeRule()

    private fun show(doc: JsonObject, host: FormHost = FormHost()) {
        val state = StepFormState(
            "step-1", FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), FakeFormClock(),
        )
        rule.setContent { Forced(600.dp) { FormDocumentView(state, host) } }
        rule.waitForIdle()
    }

    private fun esig(extra: String = "") =
        "{\"id\":\"e1\",\"type\":\"esignature\",\"fieldName\":\"sig\"$extra}"

    private fun textStartingWith(prefix: String) = SemanticsMatcher("text starting with $prefix") {
        SemanticsProperties.Text in it.config && it.config[SemanticsProperties.Text].any { t -> t.text.startsWith(prefix) }
    }

    @Test
    fun defaultHeadingIsESignature() {
        show(Docs.oneRow(esig()))
        rule.onNodeWithText("E-signature").assertExists()
    }

    @Test
    fun authoredLabelReplacesTheHeading() {
        show(Docs.oneRow(esig(",\"label\":\"Approve batch\"")))
        rule.onNodeWithText("Approve batch").assertExists()
        rule.onAllNodes(textStartingWith("E-signature")).assertCountEquals(0)
    }

    @Test
    fun meaningHintAndErrorShowAndTheErrorIsALiveRegion() {
        show(
            Docs.oneRow(esig(",\"meaning\":\"I approve this batch\",\"roleName\":\"QA\"")),
            FormHost(signatureHint = "Uses your phone lock", signatureError = "Not verified"),
        )
        rule.onNodeWithText("I approve this batch").assertExists()
        rule.onNodeWithText("Uses your phone lock").assertExists()
        rule.onNodeWithText("Not verified").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive),
        )
        // D4: no role line.
        rule.onAllNodes(textStartingWith("Sign as")).assertCountEquals(0)
    }

    @Test
    fun hasNoEditableTextField() {
        show(Docs.oneRow(esig(",\"meaning\":\"m\"")), FormHost(signatureHint = "h"))
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test
    fun withOnSignATapSignsAndWithoutItTheBlockIsNotAButton() {
        var taps = 0
        show(Docs.oneRow(esig(",\"meaning\":\"m\"")), FormHost(signatureHint = "h", onSign = { taps++ }))
        val block = rule.onNodeWithTag("content:e1")
        block.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        assertEquals("Sign", block.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
        block.performClick()
        assertEquals(1, taps)
    }

    @Test
    fun withoutOnSignThereIsNoClickAction() {
        show(Docs.oneRow(esig(",\"meaning\":\"m\"")), FormHost(signatureHint = "h"))
        rule.onNodeWithTag("content:e1").assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsActions.OnClick))
    }

    @Test
    fun aDoneSignatureShowsACheckBeforeTheHint() {
        show(Docs.oneRow(esig(",\"meaning\":\"m\"")), FormHost(signatureHint = "Signed as Ada.", signatureDone = true))
        rule.onNodeWithText("✓ Signed as Ada.").assertExists()
    }
}
