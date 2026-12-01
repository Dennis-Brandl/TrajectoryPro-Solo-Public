package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.buttons.StepButtons
import com.trajectorypro.solo.formkit.buttons.signedLabel
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.testkit.Goldens
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Compact JSON strings (so key order counts) against the reference output re-stringified. */
class StepButtonsGoldenTest {
    private fun str(e: JsonElement) = Json.encodeToString(JsonElement.serializer(), e)

    @Test
    fun `withStepButtons matches the reference byte for byte`() {
        val cases = Goldens.load("with-step-buttons")
        assertTrue(cases.size >= 200, "got ${cases.size}")
        for (c in cases) {
            val input = c.input as JsonObject
            val doc = input.getValue("doc").let { if (it is JsonNull) null else it as JsonObject }
            val kind = StepKind.fromKey((input.getValue("kind") as JsonPrimitive).content)!!
            assertEquals(str(c.output), str(StepButtons.withStepButtons(doc, kind)), c.case)
        }
    }

    @Test
    fun `stripButtonBlocks matches the reference byte for byte`() {
        val cases = Goldens.load("strip-buttons")
        assertTrue(cases.size >= 90, "got ${cases.size}")
        for (c in cases) {
            assertEquals(str(c.output), str(StepButtons.stripButtonBlocks(c.input as JsonObject)), c.case)
        }
    }

    @Test
    fun `signedLabel matches the reference`() {
        val cases = Goldens.load("signed-label")
        assertEquals(9, cases.size)
        for (c in cases) {
            assertEquals((c.output as JsonPrimitive).content, signedLabel((c.input as JsonPrimitive).content), c.case)
        }
    }
}
