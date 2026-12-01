package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.store.SignatureRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/go-back.test.ts (fixed button row, spec 2026-11-11, C.7.2). Standalone
 * has no assignments: Back names the waiting step row directly and the operator is an optional name.
 *
 * Not ported (no multi-user — assignments, claims, roles): "back on a step no longer claimed by the
 * caller is refused" (NOT_CLAIMANT), "reopened screen is offered when the operator lacks its role",
 * "a committed Back still succeeds when the after-commit claim throws"; the claim assertions of "back
 * reopens the previous screen" (the reopened screen's assignment) are dropped.
 */
internal class GoBackTest : ControlTestBase() {

    private val fixed = """"button_bar":{"format":"fixed"}"""
    private fun screen(oid: String, allowBack: Boolean) = step(oid, "USER_INTERACTION", """$fixed,"allow_back":$allowBack""")
    private fun script(oid: String) = step(oid, "SCRIPT", """"script_config":{"source":"output.done = '$oid';"}""")
    private fun line(oid: String, steps: List<Pair<String, String>>): JsonElement = spec(oid, steps.map { it.second }, chain(*steps.map { it.first }.toTypedArray()))

    // START -> A (fixed, no Back) -> x (SCRIPT) -> B (fixed, Back) -> END
    private val aXB = line("wf-gb-axb", listOf("s1" to step("s1", "START"), "A" to screen("A", false), "x" to script("x"), "B" to screen("B", true), "e1" to step("e1", "END")))

    private fun form(vararg kv: Pair<String, JsonElement>) = UserAction("submit", formValues = mapOf(*kv))
    private fun es(id: String, key: String): JsonObject = engineState(id)[key] as JsonObject
    private fun runsOf(id: String, oid: String) = store.transaction { stepRuns(id) }.filter { it.stepOid == oid }.sortedBy { it.runNumber }

    /** Runs [spec] up to B (A submitted with [values]). */
    private fun atB(spec: JsonElement = aXB, values: UserAction = form("qty" to JsonPrimitive(3))): String {
        val id = start(spec)
        submit(id, "A", values, null)
        return id
    }

    private fun back(id: String, oid: String) = engine.back(id, row(id, oid)!!.id, actor = "op")

    @Test
    fun backReopensThePreviousScreenPrefilled() {
        val id = atB()
        accepted(back(id, "B"))

        assertNull(row(id, "B"))
        assertEquals(StepState.WAITING_USER, state(id, "A"))
        assertEquals(Json.parseToJsonElement("""{"qty":3}"""), es(id, "backPrefill")["A"])
        val bRuns = runsOf(id, "B")
        assertEquals(1, bRuns.size)
        assertEquals("went_back", bRuns[0].result)
        assertEquals("op", bRuns[0].performedByLoginName)
        assertEquals("user", bRuns[0].performedByKind)
        assertEquals(Triple("B", "OPERATOR", "went back to «A» [by op]"), trace(id).single { it.first == "B" && it.second == "OPERATOR" })
    }

    @Test
    fun forwardAgainReRunsTheAutomatedStep() {
        val id = atB()
        back(id, "B")
        submit(id, "A", form("qty" to JsonPrimitive(4)), null)

        assertEquals(2, runsOf(id, "x").size)
        assertEquals(StepState.WAITING_USER, state(id, "B"))
        assertNull(es(id, "backPrefill")["A"])
        assertEquals(JsonPrimitive("A"), es(id, "backFrom")["B"])
    }

    @Test
    fun backKeepsTheReopenedScreensOwnBackTarget() {
        val s = line("wf-gb-zab", listOf("s1" to step("s1", "START"), "Z" to screen("Z", false), "A" to screen("A", true), "B" to screen("B", true), "e1" to step("e1", "END")))
        val id = start(s)
        submit(id, "Z", form("z" to JsonPrimitive("zz")), null)
        submit(id, "A", form("a" to Json.parseToJsonElement("""["x","y"]""")), null)

        accepted(back(id, "B"))
        assertEquals(JsonPrimitive("Z"), es(id, "backFrom")["A"])
        accepted(back(id, "A"))
        assertEquals(StepState.WAITING_USER, state(id, "Z"))
        assertNull(row(id, "A"))
        assertEquals(Json.parseToJsonElement("""{"z":"zz"}"""), es(id, "backPrefill")["Z"])
        assertNull(es(id, "backPrefill")["A"])
    }

    @Test
    fun backSupersedesThePreviousScreensSignature() {
        val id = atB()
        store.transaction {
            insertSignature(SignatureRow(
                id = "sig-1", instanceId = id, runtimeNumber = 1, runtimeLabel = "RW-1", stepInstanceId = null, stepOid = "A",
                stepName = "A", signerLoginName = "op", operatorLoginName = "op", outcome = "signed", signedAt = clock.nowMs,
            ))
        }
        back(id, "B")
        assertNotNull(store.transaction { signatures(id) }.single().supersededAt)
    }

    @Test
    fun backIsRefusedWhenNotAllowed() {
        // Legacy B: no button_bar, even with allow_back set.
        val legacy = line("wf-gb-legacy", listOf("s1" to step("s1", "START"), "A" to screen("A", false), "B" to step("B", "USER_INTERACTION", """"allow_back":true"""), "e1" to step("e1", "END")))
        var id = atB(legacy)
        assertEquals("BACK_NOT_ALLOWED", rejected(back(id, "B")))
        // Fixed B without allow_back.
        id = atB(line("wf-gb-noback", listOf("s1" to step("s1", "START"), "A" to screen("A", false), "B" to screen("B", false), "e1" to step("e1", "END"))))
        assertEquals("BACK_NOT_ALLOWED", rejected(back(id, "B")))
        // B right after a PARALLEL split.
        val split = spec("wf-gb-split", listOf(step("s1", "START"), screen("A", false), step("p1", "PARALLEL"), screen("B", true), screen("C", true), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "A"), conn("A", "p1"), conn("p1", "B"), conn("p1", "C"), conn("B", "wa"), conn("C", "wa"), conn("wa", "e1")))
        id = atB(split)
        assertEquals(JsonNull, es(id, "backFrom")["B"])
        assertEquals("BACK_NOT_ALLOWED", rejected(back(id, "B")))
        assertEquals(StepState.WAITING_USER, state(id, "B"))
    }

    @Test
    fun backOnAStepThatIsNotWaitingIsRefused() {
        val id = atB()
        store.transaction { upsertStep(steps(id).single { it.stepOid == "B" }.copy(state = StepState.PAUSED)) }
        assertEquals("STEP_NOT_WAITING", rejected(back(id, "B")))
    }

    @Test
    fun backWhilePausedIsRefused() {
        val id = atB()
        store.transaction { updateInstance(instance(id)!!.copy(status = "paused")) }
        assertEquals("NOT_RUNNING", rejected(back(id, "B")))
        assertEquals(StepState.WAITING_USER, state(id, "B"))
    }

    @Test
    fun backOnAnUnknownStepRowIsRefused() {
        val id = atB()
        assertEquals("STEP_NOT_FOUND", rejected(engine.back(id, "no-such-row")))
    }
}
