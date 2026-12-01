package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.InputParameter
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Port of MissionEngine/test/form-sources.test.ts (FormKit spec X.3). */
internal class FormSourcesTest {
    private fun stepWith(blocks: String): MasterWorkflowStep = MasterWorkflowStep(
        oid = "st1",
        formDocument = Json.parseToJsonElement(
            """{"version":2,"sections":[{"id":"s1","role":"content","rows":[{"id":"r1","blocks":$blocks}]}]}""",
        ) as JsonObject,
    )

    private fun store(): PropertyStore {
        val s = PropertyStore.fromJson(null)
        s.set("Batch.Lot", "L-7")
        s.resolveInputParameters(listOf(InputParameter(id = "Operator", valueType = "literal", defaultValue = "Ada")))
        return s
    }

    @Test
    fun resolvesPropertyAndInputDefaultsAndEveryPlaceholderSourceByBlockId() {
        val step = stepWith(
            """[
            {"id":"a","type":"textInput","fieldName":"lot","defaultSource":{"mode":"property","value":"Batch.Lot"}},
            {"id":"b","type":"textInput","fieldName":"who","defaultSource":{"mode":"input","value":"Operator"}},
            {"id":"c","type":"textarea","fieldName":"n","placeholderSource":{"mode":"input","value":"Operator"}},
            {"id":"d","type":"textInput","fieldName":"p","placeholderSource":{"mode":"static","value":"Type here"}},
            {"id":"e","type":"textInput","fieldName":"s","defaultSource":{"mode":"static","value":"keep"}}
            ]""",
        )
        assertEquals(
            Json.parseToJsonElement("""{"defaults":{"a":"L-7","b":"Ada"},"placeholders":{"c":"Ada","d":"Type here"}}"""),
            resolveFormSources(step, store()),
        )
    }

    @Test
    fun unresolvableSourcesAreLeftOutAndAFormWithNothingToResolveGivesNull() {
        val step = stepWith(
            """[
            {"id":"a","type":"textInput","fieldName":"x","defaultSource":{"mode":"property","value":"Nope"}},
            {"id":"b","type":"textInput","fieldName":"y","defaultSource":{"mode":"static","value":"v"}},
            {"id":"c","type":"textInput","fieldName":"z","defaultSource":{"mode":"weird","value":"v"}}
            ]""",
        )
        assertNull(resolveFormSources(step, store()))
        assertNull(resolveFormSources(MasterWorkflowStep(oid = "x"), store()))
    }
}
