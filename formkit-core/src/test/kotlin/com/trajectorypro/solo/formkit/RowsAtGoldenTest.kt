package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.resolveSectionRows
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.testkit.Goldens
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** resolveSectionRows against the reference output for every corpus section at tablet and phone. */
class RowsAtGoldenTest {
    @Test
    fun `resolveSectionRows matches the reference on every golden case`() {
        val cases = Goldens.load("rowsat")
        assertTrue(cases.size >= 100, "expected the full corpus, got ${cases.size}")
        for (c in cases) {
            val input = c.input as JsonObject
            val sectionJson = input.getValue("section") as JsonObject
            val tier = if ((input.getValue("bp") as JsonPrimitive).content == "tablet") Tier.TABLET else Tier.PHONE
            val section = FormDocumentParser
                .parse(JsonObject(mapOf("sections" to JsonArray(listOf(sectionJson)))))
                .sections.single()

            val blocksById = HashMap<String, JsonElement>()
            for (row in sectionJson["rows"] as JsonArray) {
                for (b in (row as JsonObject)["blocks"] as JsonArray) {
                    blocksById[((b as JsonObject).getValue("id") as JsonPrimitive).content] = b
                }
            }
            val actual = JsonArray(
                resolveSectionRows(section, tier).map { r ->
                    val m = LinkedHashMap<String, JsonElement>()
                    m["id"] = JsonPrimitive(r.id)
                    r.gap?.let { m["gap"] = JsonPrimitive(it.key) }
                    m["blocks"] = JsonArray(r.blocks.map { blocksById.getValue(it.id) })
                    JsonObject(m)
                },
            )
            assertEquals(c.output, actual, c.case)
        }
    }
}
