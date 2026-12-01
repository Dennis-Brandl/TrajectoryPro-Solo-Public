package com.trajectorypro.solo.engine.spec

import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A pre-2026-08-10 Designer export's Acquire/Release on a countable resource is read as the pool command. */
class LegacyResourceCommandsTest {
    private fun cmd(type: String, name: String, amount: Int, source: String? = "wf") =
        """{"oid":"c-$type-$name","command_type":"$type","resource_name":"$name"""" +
            (source?.let { ""","resource_source_type":"workflow","resource_source_oid":"$it"""" } ?: "") + ""","amount":$amount}"""

    private fun step(id: String, type: String, vararg cmds: String) =
        """{"local_id":"$id","oid":"$id","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"""" +
            (if (cmds.isEmpty()) "" else ""","resource_command_specifications":[${cmds.joinToString(",")}]""") + "}"

    /** The shape of Test_Loops-Scripts-Resources-1a (schema 4.0): grab 20 of a counted pool, release 15, then 5. */
    private fun workflow(vararg cmds: String): JsonObject = Json.parseToJsonElement(
        """{"schemaVersion":"4.0","local_id":"W","oid":"wf","version":"1.0.0","last_modified_date":"2026-01-01",
        "resource_property_specifications":[
          {"name":"LibraryCountedUse","resource_type":"countable use with pool limits","use_limit":100},
          {"name":"Printer","resource_type":"binary exclusive use"}],
        "steps":[${step("s", "START")},${step("a", "USER_INTERACTION", *cmds)},${step("e", "END")}],
        "connections":[{"from_step_id":"s","to_step_id":"a"},{"from_step_id":"a","to_step_id":"e"}]}""",
    ).jsonObject

    @Test
    fun acquireAndReleaseOnACountableResourceAreValidAsThePoolCommands() {
        val wf = workflow(
            cmd("Acquire", "LibraryCountedUse", 20), cmd("Release", "LibraryCountedUse", 15),
            cmd("Release", "LibraryCountedUse", 5, source = null), cmd("Acquire", "Printer", 1),
        )
        val r = Validator.validate(wf)
        assertTrue(r.valid, "${r.errorCode}: ${r.errorMessage}")

        val cmds = SpecJson.parseElement(wf).steps.single { it.oid == "a" }.resourceCommandSpecifications!!
        assertEquals(
            listOf("Acquire Pool Amount" to 20.0, "Release Pool Amount" to 15.0, "Release Pool Amount" to 5.0, "Acquire" to 1.0),
            cmds.map { it.commandType to it.amount },
        )
        // The attached raw JSON (what the resource runtime reads) carries the mapped type too.
        assertEquals("\"Acquire Pool Amount\"", cmds[0].raw["command_type"].toString())
    }

    @Test
    fun aSpecWithNothingToMapIsReadAsItIs() {
        val wf = workflow(cmd("Acquire", "Printer", 1), cmd("Acquire Pool Amount", "LibraryCountedUse", 2))
        assertSame(wf, LegacyResourceCommands.normalize(wf))
    }

    @Test
    fun anUnknownResourceStillFails() {
        val r = Validator.validate(workflow(cmd("Acquire", "Nope", 1)))
        assertEquals("INVALID_RESOURCE_COMMAND", r.errorCode)
    }
}
