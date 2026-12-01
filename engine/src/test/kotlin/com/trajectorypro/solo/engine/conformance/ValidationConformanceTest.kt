package com.trajectorypro.solo.engine.conformance

import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import com.trajectorypro.solo.engine.testkit.ValidationHarness
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class ValidationConformanceTest {
    @Test
    fun loadsAllValidationFixtures() {
        // 36 in validation/ + 3 res-validation-* in resources/ (self-report `validation`).
        assertEquals(39, ConformanceSuite.load("validation").size)
    }

    @TestFactory
    fun validationFixtures(): List<DynamicTest> =
        ConformanceSuite.load("validation").map { f ->
            dynamicTest("${f.testId}: ${f.name}") {
                val r = ValidationHarness.run(f)
                assertTrue(r.pass, r.detail)
            }
        }

    @Test
    fun unboundFormInputIsNeitherAnErrorNorAWarning() {
        // Binding a form input to an output parameter is the author's decision (user ruling 2026-11-23).
        val f = ConformanceSuite.load("validation").single { it.testId == "val-struct-002" }
        val r = Validator.validate(f.workflow)
        assertTrue(r.valid)
        assertTrue(r.warnings.none { it.code == "UNBOUND_FORM_INPUT" }, "warnings: ${r.warnings}")
    }

    @Test
    fun nonObjectRootIsAStructuralError() {
        for (el in listOf(JsonNull, JsonArray(emptyList()), JsonPrimitive("x"))) {
            val r = Validator.validate(el)
            assertFalse(r.valid)
            assertEquals("MISSING_REQUIRED_FIELD", r.errorCode)
        }
    }

    @Test
    fun wrongTypedStepsIsAStructuralError() {
        val r = Validator.validate(Json.parseToJsonElement("""{"steps":"x","connections":[]}"""))
        assertEquals("MISSING_REQUIRED_FIELD", r.errorCode)
        assertEquals("Missing steps array", r.errorMessage)
    }
}
