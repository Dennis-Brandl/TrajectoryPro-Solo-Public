package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.spec.isOperatorMode
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Port of MissionEngine/test/operator-try-validation.test.ts (spec 2026-11-06): all 6 cases. */
internal class OperatorTryValidationTest {

    private fun base(): JsonObject {
        val text = javaClass.classLoader.getResource("conformance/validation/val-try-catch-013-operator-modes-workflow-level.json")!!.readText()
        return (Json.parseToJsonElement(text) as JsonObject)["workflow"] as JsonObject
    }

    private fun JsonObject.with(key: String, v: JsonElement?): JsonObject = JsonObject(if (v == null) this - key else this + (key to v))
    private fun j(s: String) = Json.parseToJsonElement(s)

    @Test
    fun acceptsOperatorStopAndOperatorAbortWorkflowRows() {
        assertTrue(Validator.validate(base()).valid)
    }

    @Test
    fun rejectsOperatorStopOnAStep() {
        var wf = base().with("try_specifications", null)
        val steps = (wf["steps"] as JsonArray).toMutableList()
        steps[1] = (steps[1] as JsonObject).with("try_specifications", j("""[{"mode":"OPERATOR_STOP","catch_id":"C1"}]"""))
        wf = wf.with("steps", JsonArray(steps))
        val r = Validator.validate(wf)
        assertFalse(r.valid)
        assertEquals("INVALID_TRY_MODE", r.errorCode)
        assertTrue(r.errorMessage!!.contains("s2"))
    }

    @Test
    fun rejectsDuplicateOperatorStopWorkflowRows() {
        val wf = base().with("try_specifications", j("""[{"mode":"OPERATOR_STOP","catch_id":"C1"},{"mode":"OPERATOR_STOP","catch_id":"C1"}]"""))
        assertEquals("DUPLICATE_TRY_MODE", Validator.validate(wf).errorCode)
    }

    @Test
    fun acceptsOperatorRowsOnAChildWorkflowExport() {
        val wf = base().with("children", j("""[{"local_id":"child","oid":"child-1","version":"1.0.0","last_modified_date":"2026-05-31T12:00:00.000Z",
            "schemaVersion":"4.0","parentChildSpecId":null,"state":"RELEASED","steps":[],"connections":[],
            "try_specifications":[{"mode":"OPERATOR_ABORT","catch_id":"C1"}]}]"""))
        val r = Validator.validate(wf)
        assertNull(r.errorMessage)
        assertTrue(r.valid)
    }

    @Test
    fun rejectsAnOperatorModeOnAChildWorkflowStepRowInTheSchema() {
        val wf = base().with("children", j("""[{"local_id":"child","oid":"child-1","version":"1.0.0","last_modified_date":"2026-05-31T12:00:00.000Z",
            "schemaVersion":"4.0","parentChildSpecId":null,"state":"RELEASED","steps":[{"local_id":"S","oid":"cs1","version":"1.0.0",
            "last_modified_date":"2026-05-31T12:00:00.000Z","step_type":"SCRIPT","try_specifications":[{"mode":"OPERATOR_STOP","catch_id":"C1"}]}],"connections":[]}]"""))
        assertFalse(Validator.validate(wf).valid)
    }

    @Test
    fun isOperatorModeRecognisesBothOperatorModesOnly() {
        assertTrue(isOperatorMode("OPERATOR_STOP"))
        assertTrue(isOperatorMode("OPERATOR_ABORT"))
        assertFalse(isOperatorMode("ERROR"))
    }
}
