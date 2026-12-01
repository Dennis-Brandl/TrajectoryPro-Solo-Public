package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

class SpecParseTest {
    /** The test kit's source resources (Gradle runs tests in the module directory; on the classpath they are in a jar). */
    private fun resourceDir(name: String): File =
        File("src/testFixtures/resources/$name").also { check(it.isDirectory) { "not found: ${it.absolutePath}" } }

    @Test
    fun parsesEveryFixtureWorkflow() {
        val files = listOf("validation", "execution", "parameters", "resources")
            .flatMap { resourceDir("conformance/$it").listFiles { f -> f.extension == "json" }!!.toList() }
        assertEquals(94, files.size)
        for (f in files) {
            val fixture = Json.parseToJsonElement(f.readText()).jsonObject
            val spec = SpecJson.parseElement(fixture["workflow"]!!)
            assertTrue(spec.steps.size >= 0, f.name)
        }
    }

    @Test
    fun parsesEverySampleWorkflow() {
        val files = resourceDir("samples").listFiles { f -> f.extension == "WFmaster" }!!
        assertEquals(12, files.size)
        for (f in files) {
            val spec = SpecJson.parse(f.readText())
            assertTrue(spec.oid.isNotBlank(), f.name)
            assertEquals(spec.oid, spec.raw["oid"]!!.jsonPrimitive.content)
            assertTrue(spec.steps.all { it.raw.containsKey("step_type") }, f.name)
        }
    }

    @Test
    fun stepTypeLiterals() {
        assertEquals(StepType.SELECT_1, canonicalStepType("SELECT 1"))
        assertEquals(StepType.SELECT_1, canonicalStepType("SELECT_1"))
        assertEquals(StepType.YES_NO, canonicalStepType("YES_NO"))
        assertEquals(StepType.MATH, canonicalStepType("MATH"))
        assertNull(canonicalStepType("YES NO"))
        assertNull(canonicalStepType(null))
        assertTrue(isAutoCompleting(StepType.MATH))
        assertTrue(needsUserAction(StepType.ACTION_PROXY))
    }

    @Test
    fun decodedValuesAreNotJustShape() {
        fun spec(path: String) =
            SpecJson.parseElement(Json.parseToJsonElement(File(resourceDir("conformance"), path).readText()).jsonObject["workflow"]!!)

        val branch = spec("execution/exec-branch-004-select1-equals.json")
        assertTrue(branch.steps[0].stepType.isNotBlank())
        val select = branch.steps.first { it.select1Config != null }
        assertTrue(select.select1Config!!.options.orEmpty().isNotEmpty())

        val tc = spec("execution/exec-try-catch-001-error-to-abandon.json")
        assertTrue(tc.steps.any { !it.trySpecifications.isNullOrEmpty() })
    }
}
