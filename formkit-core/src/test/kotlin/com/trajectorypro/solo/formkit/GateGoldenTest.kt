package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.SignatureDraft
import com.trajectorypro.solo.formkit.state.computeValidation
import com.trajectorypro.solo.formkit.testkit.Goldens
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** computeValidation against the reference on every hand-made gate case. */
class GateGoldenTest {
    @Test
    fun `computeValidation matches the reference on every golden case`() {
        val cases = Goldens.load("gate")
        assertTrue(cases.size >= 30, "expected at least 30 cases, got ${cases.size}")
        for (c in cases) {
            val input = c.input as JsonObject
            val doc = FormDocumentParser.parse(input.getValue("doc") as JsonObject)
            val values = (input.getValue("values") as JsonObject).mapValues { (_, v) ->
                when (v) {
                    is JsonArray -> FieldValue.Choices(v.map { (it as JsonPrimitive).content })
                    is JsonPrimitive -> if (v.isString) FieldValue.Text(v.content) else FieldValue.Num(v.content.toDouble())
                    else -> error("unexpected value in ${c.case}")
                }
            }
            val settled = (input.getValue("settled") as JsonArray).map { (it as JsonPrimitive).content }.toSet()
            val sig = (input.getValue("signature") as? JsonObject)?.let {
                SignatureDraft((it.getValue("loginName") as JsonPrimitive).content, (it.getValue("password") as JsonPrimitive).content)
            }
            val gate = computeValidation(doc, values, settled, sig)
            val expected = c.output as JsonObject
            assertEquals((expected.getValue("ok") as JsonPrimitive).content.toBoolean(), gate.ok, "${c.case}: ok")
            assertEquals(
                (expected.getValue("missing") as JsonArray).map { (it as JsonPrimitive).content },
                gate.missing,
                "${c.case}: missing",
            )
        }
    }
}
