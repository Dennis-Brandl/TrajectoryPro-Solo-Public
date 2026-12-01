package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EngineDeps
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.SIGNATURE_REQUIRED
import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.SignatureVerifier
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.SubmitRejection
import com.trajectorypro.solo.engine.core.UnsupportedActionGateway
import com.trajectorypro.solo.engine.core.submitCore
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.findESignatureBlock
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/esignature.test.ts (C.4.11, D.6, E.2.7) to Solo's single-user
 * e-signature (design §7.6): the reference's login-name + password verification becomes a
 * [SignatureVerifier] fake answering [SignatureCheck.Verified] / [SignatureCheck.Refused], and the
 * reference's operator-API route becomes [MissionEngine.submit].
 *
 * Ruled replacements (design §7.6 — `requireDifferentUser` and `roleName` are ignored):
 * - "403 per verification code": the password / account codes (INVALID_CREDENTIALS ×3) become
 *   device-lock refusals (each audited as a `failed` row); `SIGNATURE_SAME_USER` becomes
 *   [requireDifferentUserIsNotEnforcedTheStepSucceedsAndTheRowSaysSo]; `SIGNATURE_NOT_MEMBER` is
 *   dropped (no work centers).
 * - "role codes" (ROLE_UNKNOWN / ROLE_MISSING) becomes [roleNameIsNotEnforcedTheRowStoresTheAuthoredRole].
 * - "missing or blank credentials" becomes a refusal with [SIGNATURE_REQUIRED] (nothing attempted, no row).
 * - The signer's display name is the Settings name the verifier returns; the SIGNED trace reads
 *   `<signer> as member` (Solo never qualifies a role).
 *
 * Not ported: "a non-claimant cannot drive signature verification" (no assignments / claims in Solo).
 *
 * Fix round 1 additions: unlisted action strings are gated (the reference's kind:"complete" case,
 * generalised), submitCore's authoritative re-check under the lock, a signature bound to the step
 * activation it was given for, a pre-check that fails closed, and a signature step inside a child.
 */
internal class ESignatureTest {
    private val store = InMemoryEngineStore()
    private val clock = FakeClock(T0)

    /** A verifier answering [next] and recording every (instanceId, stepRowId) it was asked about. */
    private class FakeVerifier(var next: SignatureCheck) : SignatureVerifier {
        val calls = ArrayList<Pair<String, String>>()
        override fun verify(instanceId: String, stepRowId: String): SignatureCheck { calls.add(instanceId to stepRowId); return next }
    }

    private val verifier = FakeVerifier(SignatureCheck.Verified("Jane Doe", "biometric"))
    private val engine = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC, signatures = verifier)

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun esigBlock(extra: String = "") =
        """{"id":"b2","type":"esignature","fieldName":"approval","label":"Approve","meaning":"I approve this record","roleName":"QA Lead","outputParameter":"Response.Approver"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun formDoc(esig: String?) =
        """{"version":2,"sections":[{"id":"sec1","role":"content","rows":[{"id":"r1","blocks":[""" +
            """{"id":"b1","type":"textInput","fieldName":"note","label":"Note","outputParameter":"Response.Note"}${esig?.let { ",$it" } ?: ""}]}]}]}"""

    private fun specWith(oid: String, formDocument: String, yesNo: Boolean = false): JsonElement {
        val ui = step(
            "ui-1", if (yesNo) "YES_NO" else "USER_INTERACTION",
            """"output_parameter_specifications":[{"id":"Response.Note","target":"Response.Note"},{"id":"Response.Approver","target":"Response.Approver"}],"form_document":$formDocument""",
        )
        val steps = listOf(step("s1", "START"), ui) + if (yesNo) listOf(step("end-yes", "END"), step("end-no", "END")) else listOf(step("e1", "END"))
        val conns = if (yesNo) {
            listOf(edge("s1", "ui-1"), edge("ui-1", "end-yes", "yes"), edge("ui-1", "end-no", "no"))
        } else {
            listOf(edge("s1", "ui-1"), edge("ui-1", "e1"))
        }
        return Json.parseToJsonElement(
            """{"local_id":"$oid","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
        )
    }

    private fun start(spec: JsonElement): String {
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        return id
    }

    private fun state(id: String, oid: String) = store.transaction { steps(id) }.firstOrNull { it.stepOid == oid }?.state
    private fun rows(id: String): List<SignatureRow> = store.transaction { signatures(id) }.sortedWith(compareBy({ it.signedAt }, { it.id }))
    private fun prop(id: String, key: String) = engine.properties(id)[key]
    private fun values(vararg kv: Pair<String, String>) = kv.associate { it.first to JsonPrimitive(it.second) as JsonElement }
    private fun submitNote(note: String = "n", vararg extra: Pair<String, String>) =
        UserAction("submit", formValues = values("note" to note, *extra))

    private fun code(o: SubmitOutcome) = (o as SubmitOutcome.Rejected).code

    @Test
    fun signatureRequiredWhenNothingIsAttemptedNoAuditRowAndTheStepStaysOpen() {
        val id = start(specWith("wf-esig-req", formDoc(esigBlock())))
        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        val r = engine.submit(id, "ui-1", submitNote()) as SubmitOutcome.Rejected
        assertEquals(SIGNATURE_REQUIRED, r.code)
        assertEquals("This step requires an e-signature", r.message)
        assertEquals(emptyList<SignatureRow>(), rows(id))
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
    }

    @Test
    fun theDefaultVerifierRefusesEverySignatureStep() {
        val plain = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)
        val id = plain.createInstance(specWith("wf-esig-default", formDoc(esigBlock())), emptyMap())
        plain.pumpUntilQuiet()
        assertEquals(SIGNATURE_REQUIRED, code(plain.submit(id, "ui-1", submitNote())))
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(id))
    }

    @Test
    fun anEmptySubmitCannotBypassTheGate() {
        // The reference's {kind:'complete'} reaches the engine as a bare submit with empty values.
        val id = start(specWith("wf-esig-complete", formDoc(esigBlock())))
        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        assertEquals(SIGNATURE_REQUIRED, code(engine.submit(id, "ui-1", UserAction("submit", formValues = emptyMap()))))
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(id))
    }

    @Test
    fun eachRefusedAttemptIsAuditedAsAFailedRowAndTheStepStaysOpen() {
        val id = start(specWith("wf-esig-refused", formDoc(esigBlock())))
        val codes = listOf("SIGNATURE_CANCELLED", "SIGNATURE_NO_DEVICE_LOCK", "SIGNATURE_LOCKOUT")
        for (c in codes) {
            verifier.next = SignatureCheck.Refused(c)
            assertEquals(c, code(engine.submit(id, "ui-1", submitNote(), actor = "Op Erator")))
            clock.advance(1)
        }
        val rows = rows(id)
        assertEquals(codes, rows.map { it.failureCode })
        assertTrue(rows.all { it.outcome == "failed" })
        val inst = engine.instance(id)!!
        assertTrue(rows.all { it.runtimeLabel == inst.runtimeLabel && it.runtimeNumber == inst.runtimeNumber })
        assertEquals("ui-1", rows[0].stepOid)
        assertEquals("ui-1", rows[0].stepName)
        assertEquals("Op Erator", rows[0].operatorLoginName)
        assertEquals("QA Lead", rows[0].roleName) // the block's configured role, as the reference audits it
        assertEquals("I approve this record", rows[0].meaning)
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
    }

    @Test
    fun requireDifferentUserIsNotEnforcedTheStepSucceedsAndTheRowSaysSo() {
        // Replaces the reference's SIGNATURE_SAME_USER case: the operator signs their own submission.
        val id = start(specWith("wf-esig-sameuser", formDoc(esigBlock(""""requireDifferentUser":true"""))))
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", submitNote(), actor = "Jane Doe"))
        assertEquals(StepState.COMPLETED, state(id, "ui-1"))
        val row = rows(id).single()
        assertEquals("signed", row.outcome)
        assertEquals("Jane Doe", row.signerLoginName)
        assertEquals("Jane Doe", row.operatorLoginName)
        assertFalse(row.differentUserEnforced)
        assertFalse(row.roleEnforced)
    }

    @Test
    fun roleNameIsNotEnforcedTheRowStoresTheAuthoredRole() {
        // Replaces the reference's SIGNATURE_ROLE_UNKNOWN / SIGNATURE_ROLE_MISSING cases.
        val id = start(specWith("wf-esig-role", formDoc(esigBlock().replace("QA Lead", "  Ghost Role "))))
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", UserAction("submit", formValues = emptyMap())))
        assertEquals(StepState.COMPLETED, state(id, "ui-1"))
        val row = rows(id).single()
        assertEquals("Ghost Role", row.roleName) // trimmed, as the reference reads it
        assertNull(row.roleId)
        assertFalse(row.roleEnforced)
        assertFalse(row.differentUserEnforced)
    }

    @Test
    fun successSignedRowSignedTraceBoundOutputIsTheSignerNameAndTheStepCompletes() {
        val id = start(specWith("wf-esig-ok", formDoc(esigBlock())))
        clock.advance(5_000)
        val out = engine.submit(id, "ui-1", submitNote("hello", "approval" to "forged"))
        assertEquals(SubmitOutcome.Accepted, out)
        assertEquals(StepState.COMPLETED, state(id, "ui-1"))
        val stepRowId = store.transaction { steps(id) }.single { it.stepOid == "ui-1" }.id
        assertEquals(listOf(id to stepRowId), verifier.calls)

        val inst = engine.instance(id)!!
        val row = rows(id).single()
        assertEquals("signed", row.outcome)
        assertNull(row.failureCode)
        assertEquals("Jane Doe", row.signerLoginName)
        assertEquals("Jane Doe", row.signerDisplayName)
        assertEquals("QA Lead", row.roleName)
        assertEquals("Jane Doe", row.operatorLoginName) // no actor given: the one user signs for themselves
        assertEquals("ui-1", row.stepOid)
        assertEquals("ui-1", row.stepName)
        assertEquals(inst.runtimeNumber, row.runtimeNumber)
        assertEquals(inst.runtimeLabel, row.runtimeLabel)
        assertEquals("I approve this record", row.meaning)
        assertNull(row.decision)
        assertEquals(stepRowId, row.stepInstanceId)
        assertNotNull(row.stepInstanceId)
        assertEquals("biometric", row.method)
        assertEquals(clock.nowMs, row.signedAt)
        assertNull(row.supersededAt)

        val signed = store.transaction { trace(id) }.filter { it.state == "SIGNED" }
        assertEquals(1, signed.size)
        assertEquals("Jane Doe as member", signed[0].error)
        assertEquals("Jane Doe", prop(id, "Response.Approver")) // the client's "forged" is ignored
        assertEquals("hello", prop(id, "Response.Note"))
    }

    @Test
    fun aBlockWithoutFieldNameStillRequiresAndRecordsASignatureButBindsNothing() {
        val id = start(specWith("wf-esig-nofield", formDoc("""{"id":"b2","type":"esignature","label":"Approve","roleName":"QA Lead"}""")))
        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        assertEquals(SIGNATURE_REQUIRED, code(engine.submit(id, "ui-1", submitNote())))
        verifier.next = SignatureCheck.Verified("Jane Doe", "device_credential")
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", submitNote()))
        val row = rows(id).single()
        assertEquals("signed", row.outcome)
        assertEquals("Jane Doe", row.signerLoginName)
        assertEquals("device_credential", row.method)
        assertEquals("n", prop(id, "Response.Note"))
        assertNull(prop(id, "Response.Approver"))
    }

    @Test
    fun aDeviceLockSignatureIsAcceptedAndRecordedAsIs() {
        // Android 10 cannot say which unlock was used: the app records `device_lock`, a third method value.
        val id = start(specWith("wf-esig-devlock", formDoc("""{"id":"b2","type":"esignature","label":"Approve"}""")))
        verifier.next = SignatureCheck.Verified("Jane Doe", "device_lock")
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", submitNote()))
        val row = rows(id).single()
        assertEquals("signed", row.outcome)
        assertEquals("device_lock", row.method)
    }

    @Test
    fun yesNoNoCompletesWithoutASignatureYesRequiresOneAndRecordsDecisionYes() {
        val yes = start(specWith("wf-esig-yes", formDoc(esigBlock()), yesNo = true))
        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        assertEquals(SIGNATURE_REQUIRED, code(engine.submit(yes, "ui-1", UserAction("yes", buttonOutput = "yes"))))
        verifier.next = SignatureCheck.Verified("Jane Doe", "biometric")
        assertEquals(SubmitOutcome.Accepted, engine.submit(yes, "ui-1", UserAction("yes", buttonOutput = "yes")))
        assertEquals(StepState.COMPLETED, state(yes, "end-yes"))
        val row = rows(yes).single()
        assertEquals("signed", row.outcome)
        assertEquals("yes", row.decision)
        assertEquals("Jane Doe", prop(yes, "Response.Approver"))

        verifier.calls.clear()
        verifier.next = SignatureCheck.Refused("SIGNATURE_CANCELLED")
        val no = start(specWith("wf-esig-no", formDoc(esigBlock()), yesNo = true))
        assertEquals(SubmitOutcome.Accepted, engine.submit(no, "ui-1", UserAction("no", buttonOutput = "no")))
        assertEquals(StepState.COMPLETED, state(no, "end-no"))
        assertEquals(emptyList<SignatureRow>(), rows(no))
        assertEquals(emptyList<Pair<String, String>>(), verifier.calls) // never asked
    }

    @Test
    fun aDocumentWithoutTheBlockNeverAsksTheVerifier() {
        val id = start(specWith("wf-esig-none", formDoc(null)))
        verifier.next = SignatureCheck.Refused("SIGNATURE_CANCELLED")
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", submitNote()))
        assertEquals(emptyList<SignatureRow>(), rows(id))
        assertEquals(emptyList<Pair<String, String>>(), verifier.calls)
    }

    @Test
    fun findESignatureBlockFirstBlockInDocumentOrderNullForAbsentOrMalformedDocuments() {
        val found = findESignatureBlock(Json.parseToJsonElement(formDoc(esigBlock())))!!
        assertEquals("approval", found.fieldName)
        assertEquals("QA Lead", found.roleName)
        assertEquals("Response.Approver", found.outputParameter)
        assertNull(findESignatureBlock(Json.parseToJsonElement(formDoc(null))))
        assertNull(findESignatureBlock(null))
        assertNull(findESignatureBlock(Json.parseToJsonElement("""{"sections":"nope"}""")))
        val two = formDoc("""{"id":"b0","type":"esignature","fieldName":"first"},${esigBlock()}""")
        assertEquals("first", findESignatureBlock(Json.parseToJsonElement(two))!!.fieldName)
    }

    @Test
    fun findESignatureBlockABlockMissingFieldNameIsStillFoundWithAnEmptyFieldName() {
        val block = findESignatureBlock(Json.parseToJsonElement(formDoc("""{"id":"b2","type":"esignature","roleName":"QA Lead"}""")))
        assertNotNull(block)
        assertEquals("", block!!.fieldName)
        assertEquals("QA Lead", block.roleName)
    }

    // ── fix round 1: the gate is an exempt-list, re-checked under the lock, bound to the activation ──

    @Test
    fun anUnlistedActionStringCannotBypassTheGate() {
        val id = start(specWith("wf-esig-unlisted", formDoc(esigBlock())))
        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        for (a in listOf(UserAction("complete"), UserAction("Submit", formValues = emptyMap()), UserAction("x", buttonOutput = "done"))) {
            assertEquals(SIGNATURE_REQUIRED, code(engine.submit(id, "ui-1", a)), a.action)
        }
        assertEquals(3, verifier.calls.size) // every one was gated
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(id))

        val yn = start(specWith("wf-esig-unlisted-yn", formDoc(esigBlock()), yesNo = true))
        for (a in listOf(UserAction("x", buttonOutput = "yes"), UserAction("no", buttonOutput = "yes"), UserAction("no"))) {
            assertEquals(SIGNATURE_REQUIRED, code(engine.submit(yn, "ui-1", a)), "${a.action}/${a.buttonOutput}")
        }
        assertEquals(StepState.WAITING_USER, state(yn, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(yn))
    }

    @Test
    fun submitCoreRejectsAnUnsignedCompletionOfASignatureStepWhateverThePreCheckSaw() {
        val id = start(specWith("wf-esig-core", formDoc(esigBlock())))
        val deps = EngineDeps(clock, GraalScriptRunner(), UnsupportedActionGateway, ZoneOffset.UTC, null)
        val r = assertThrows(SubmitRejection::class.java) {
            store.transaction { submitCore(this, deps, id, "ui-1", submitNote(), null, null, null) }
        }
        assertEquals(SIGNATURE_REQUIRED, r.code)
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(id))
    }

    @Test
    fun preCheckWhileTheStepIsPausedThenResumedBeforeTheSubmitStillRequiresAndRecordsTheSignature() {
        val id = start(specWith("wf-esig-paused", formDoc(esigBlock())))
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "ui-1", UserAction("pause")))
        assertEquals(StepState.PAUSED, state(id, "ui-1"))
        // The interleaving: the verifier runs between the unlocked pre-check and submitCore; the step resumes meanwhile.
        val resuming = object : SignatureVerifier {
            var calls = 0
            override fun verify(instanceId: String, stepRowId: String): SignatureCheck {
                calls++
                assertEquals(SubmitOutcome.Accepted, engine2.submit(instanceId, "ui-1", UserAction("resume")))
                return SignatureCheck.Verified("Jane Doe", "biometric")
            }
        }
        engine2Verifier = resuming
        assertEquals(SubmitOutcome.Accepted, engine2.submit(id, "ui-1", submitNote()))
        assertEquals(1, resuming.calls)
        assertEquals(StepState.COMPLETED, state(id, "ui-1"))
        assertEquals("signed", rows(id).single().outcome)
    }

    @Test
    fun aSignatureGivenForAnEarlierActivationOfTheStepIsRejected() {
        val id = start(specWith("wf-esig-stale", formDoc(esigBlock())))
        // Between the verification and submitCore the step is re-activated (same row id, new started_at).
        engine2Verifier = object : SignatureVerifier {
            override fun verify(instanceId: String, stepRowId: String): SignatureCheck {
                store.transaction {
                    val r = steps(instanceId).single { it.id == stepRowId }
                    upsertStep(r.copy(startedAt = (r.startedAt ?: 0) + 1_000))
                }
                return SignatureCheck.Verified("Jane Doe", "biometric")
            }
        }
        val r = engine2.submit(id, "ui-1", submitNote()) as SubmitOutcome.Rejected
        assertEquals(SIGNATURE_REQUIRED, r.code)
        assertTrue(r.message.contains("earlier activation"))
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
        assertEquals(emptyList<SignatureRow>(), rows(id))
    }

    @Test
    fun anUnreadableSpecFailsTheSignatureGateClosed() {
        val id = start(specWith("wf-esig-corrupt", formDoc(esigBlock())))
        store.transaction {
            val r = instance(id)!!
            updateInstance(r.copy(specJson = Json.parseToJsonElement("""{"oid":"wf-esig-corrupt","steps":"not-a-list"}""") as kotlinx.serialization.json.JsonObject))
        }
        verifier.calls.clear()
        assertEquals(SIGNATURE_REQUIRED, code(engine.submit(id, "ui-1", submitNote())))
        assertEquals(emptyList<Pair<String, String>>(), verifier.calls)
        assertEquals(StepState.WAITING_USER, state(id, "ui-1"))
    }

    @Test
    fun anESignatureStepInsideAChildWorkflowIsGatedAndSigned() {
        val ui = step(
            "c-ui", "USER_INTERACTION",
            """"output_parameter_specifications":[{"id":"Response.Note","target":"Response.Note"},{"id":"Response.Approver","target":"Response.Approver"}],"form_document":${formDoc(esigBlock())}""",
        )
        val child = childSpec("Kid", "child-esig", listOf(step("c-start", "START"), ui, step("c-end", "END")),
            listOf(edge("c-start", "c-ui"), edge("c-ui", "c-end")),
            """"output_parameter_specifications":[{"id":"Response.Approver","target":"Response.Approver"}]""")
        val spec = Json.parseToJsonElement(
            """{"local_id":"wf","oid":"wf-esig-child","version":"1.0.0","last_modified_date":"2026-01-01","schemaVersion":"5.0","steps":[""" +
                listOf(step("s1", "START"), stepL("Kid", "proxy", "WORKFLOW PROXY", """"output_parameter_specifications":[{"id":"Response.Approver","target":"Approver"}]"""), step("e1", "END")).joinToString(",") +
                """],"connections":[${edge("s1", "proxy")},${edge("proxy", "e1")}],${children(child)}}""",
        )
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        assertEquals(StepState.WAITING_USER, state(id, "c-ui"))

        verifier.next = SignatureCheck.Refused(SIGNATURE_REQUIRED)
        assertEquals(SIGNATURE_REQUIRED, code(engine.submit(id, "c-ui", submitNote())))
        assertEquals(StepState.WAITING_USER, state(id, "c-ui"))

        verifier.next = SignatureCheck.Verified("Jane Doe", "device_credential")
        assertEquals(SubmitOutcome.Accepted, engine.submit(id, "c-ui", submitNote("ok", "approval" to "forged")))
        engine.pumpUntilQuiet()
        assertEquals("completed", engine.instance(id)!!.status)
        val row = rows(id).single()
        assertEquals("signed", row.outcome)
        assertEquals("c-ui", row.stepOid)
        assertEquals("Jane Doe", engine.properties(id)["Approver"]) // child output mapped through the proxy
        assertEquals("Jane Doe as member", store.transaction { trace(id) }.single { it.state == "SIGNED" }.error)
    }

    /** A second engine on the same store whose verifier a test sets ([engine2Verifier]). */
    private var engine2Verifier: SignatureVerifier = NoSignatureVerifierProxy
    private object NoSignatureVerifierProxy : SignatureVerifier {
        override fun verify(instanceId: String, stepRowId: String): SignatureCheck = SignatureCheck.Refused(SIGNATURE_REQUIRED)
    }
    private val engine2 by lazy {
        MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC, signatures = object : SignatureVerifier {
            override fun verify(instanceId: String, stepRowId: String) = engine2Verifier.verify(instanceId, stepRowId)
        })
    }
}
