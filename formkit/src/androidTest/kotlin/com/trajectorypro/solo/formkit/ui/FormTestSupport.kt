package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.testkit.Corpus
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Corpus access and document surgery for the device suite. */
object Docs {
    fun kitchenSink(): JsonObject = Corpus.all().first { it.first == "corpus/kitchen-sink.json" }.second

    fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    fun state(doc: JsonObject, id: String = "step-1"): StepFormState =
        StepFormState(id, FormDocumentParser.parse(FormDocumentParser.accept(doc)!!), emptyMap(), FakeFormClock())

    /** A one-section, one-row document holding [blocks] (JSON object texts). */
    fun oneRow(vararg blocks: String): JsonObject = json(
        """{"version":2,"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[""" +
            blocks.joinToString(",") + "]}]}]}",
    )

    /** This document with [f] applied to the block whose id is [blockId]. */
    fun JsonObject.editBlock(blockId: String, f: (JsonObject) -> JsonObject): JsonObject = mapBlocks {
        if ((it["id"] as? JsonPrimitive)?.content == blockId) f(it) else it
    }

    fun JsonObject.with(key: String, value: JsonElement): JsonObject = JsonObject(this + (key to value))

    private fun JsonObject.mapBlocks(f: (JsonObject) -> JsonObject): JsonObject {
        val sections = (this["sections"] as JsonArray).map { s ->
            s as JsonObject
            val rows = (s["rows"] as JsonArray).map { r ->
                r as JsonObject
                r.with("blocks", JsonArray((r["blocks"] as JsonArray).map { f(it as JsonObject) }))
            }
            s.with("rows", JsonArray(rows))
        }
        return with("sections", JsonArray(sections))
    }

    /** This document with [n] extra text rows appended to its first content section, ids `tall-<i>`. */
    fun JsonObject.withTallContent(n: Int = 40): JsonObject {
        val sections = (this["sections"] as JsonArray).toMutableList()
        val i = sections.indexOfFirst { (it as JsonObject)["role"] == JsonPrimitive("content") }
        val s = sections[i] as JsonObject
        val extra = (1..n).map {
            json("""{"id":"tall-r$it","blocks":[{"id":"tall-$it","type":"text","content":"Filler line $it"}]}""")
        }
        sections[i] = s.with("rows", JsonArray((s["rows"] as JsonArray) + extra))
        return with("sections", JsonArray(sections))
    }
}

/** A box of exactly [width] x [height], also wider than the screen (Global Constraints). */
@Composable
fun Forced(width: Dp, height: Dp = 640.dp, content: @Composable () -> Unit) {
    Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(width, height)) { content() }
}

/** The node's text as one AnnotatedString (span styles included). */
fun SemanticsNodeInteraction.annotated(): AnnotatedString =
    fetchSemanticsNode().config[SemanticsProperties.Text].reduce { acc, s -> acc + s }

/** The span styles that cover all of [substring] in this text. */
fun AnnotatedString.stylesOver(substring: String): List<SpanStyle> {
    val start = text.indexOf(substring)
    require(start >= 0) { "'$substring' not in '$text'" }
    val end = start + substring.length
    return spanStyles.filter { it.start <= start && it.end >= end }.map { it.item }
}

/**
 * The node's layout bounds in the root, in dp, unclipped: `getBoundsInRoot` clips to the visible
 * area and reports a zero-area node (an empty cell) as all zeros.
 */
fun SemanticsNodeInteraction.layoutBounds(): DpRect {
    val node = fetchSemanticsNode()
    val density = node.layoutInfo.density
    val pos = node.positionInRoot
    return with(density) {
        DpRect(pos.x.toDp(), pos.y.toDp(), (pos.x + node.size.width).toDp(), (pos.y + node.size.height).toDp())
    }
}

/** Taps the middle of the first character of [word] in the text node holding it. */
fun androidx.compose.ui.test.junit4.ComposeTestRule.tapOn(word: String) {
    val node = onNode(androidx.compose.ui.test.hasText(word, substring = true))
    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
    node.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
    val i = node.annotated().text.indexOf(word)
    val box = layouts.single().getBoundingBox(i)
    node.performTouchInput { click(box.center) }
    waitForIdle()
}
