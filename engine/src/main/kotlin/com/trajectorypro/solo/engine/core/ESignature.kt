package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// E-signatures (C.4.11, D.6, E.2.7), Solo single-user form (design §7.6). The reference verifies a
// login name + password against Mission Commander's accounts; Solo re-authenticates with the
// device's own lock behind [SignatureVerifier] — the engine never sees a credential. The block's
// `requireDifferentUser` and `roleName` are NOT enforced (user decision): the signed row stores the
// authored role name with `differentUserEnforced = false` / `roleEnforced = false`.

/**
 * Re-authenticates the operator for the e-signature step [stepRowId] of [instanceId]. Called by
 * [MissionEngine.submit] outside any store transaction and outside the instance lock (the
 * reference verifies before the instance transaction opens). The app implementation answers from
 * the device lock (biometric / device credential).
 */
interface SignatureVerifier {
    fun verify(instanceId: String, stepRowId: String): SignatureCheck
}

sealed interface SignatureCheck {
    /** The device lock was satisfied. [signerName] is the operator name from Settings; [method] is `biometric`,
     *  `device_credential` or `device_lock` (the device cannot say which unlock was used, Android 10); stored as given. */
    data class Verified(val signerName: String, val method: String) : SignatureCheck

    /**
     * Not signed. [code] [SIGNATURE_REQUIRED] (nothing was attempted — not audited, like the
     * reference's missing credentials) or any other code of [SignatureCodes] (a failed attempt —
     * audited as a `failed` step_signature row, e.g. [SignatureCodes.CANCELLED], [SignatureCodes.NO_DEVICE_LOCK]).
     */
    data class Refused(val code: String) : SignatureCheck
}

/**
 * The fixed [SignatureCheck.Refused] code list (Plan 5, design call P8). A verifier refuses with one of these
 * only. [REQUIRED] writes no audit row; every other code writes a `failed` step_signature row.
 */
object SignatureCodes {
    /** Nothing was attempted (no signature collected for this step activation, or no signer name). Not audited. */
    const val REQUIRED = "SIGNATURE_REQUIRED"
    /** The operator dismissed the device-lock prompt. */
    const val CANCELLED = "SIGNATURE_CANCELLED"
    /** The device has no screen lock, so it cannot re-authenticate the operator. */
    const val NO_DEVICE_LOCK = "SIGNATURE_NO_DEVICE_LOCK"
    /** Too many failed attempts: the biometric / credential is locked out for now. */
    const val LOCKOUT = "SIGNATURE_LOCKOUT"
    /** The authenticator could not run (no hardware, unavailable, or any other prompt error). */
    const val UNAVAILABLE = "SIGNATURE_UNAVAILABLE"

    val ALL: Set<String> = setOf(REQUIRED, CANCELLED, NO_DEVICE_LOCK, LOCKOUT, UNAVAILABLE)
}

/** The reference's "missing credentials" code (D.6 step 3.2); a refusal with it writes no audit row. Alias of [SignatureCodes.REQUIRED]. */
const val SIGNATURE_REQUIRED = SignatureCodes.REQUIRED

/** The rejection message for a refused signature ([SIGNATURE_REQUIRED] keeps the reference's wording). */
internal fun signatureRefusalMessage(code: String): String =
    if (code == SIGNATURE_REQUIRED) "This step requires an e-signature" else "The e-signature was not given ($code)"

/** The default verifier: no device lock is wired, so every signature step is refused ([SIGNATURE_REQUIRED]). */
object NoSignatureVerifier : SignatureVerifier {
    override fun verify(instanceId: String, stepRowId: String): SignatureCheck = SignatureCheck.Refused(SIGNATURE_REQUIRED)
}

/** esignature.ts `ESignatureBlockDef`. */
internal data class ESignatureBlock(
    val fieldName: String,
    val label: String? = null,
    val meaning: String? = null,
    val roleName: String? = null,
    val requireDifferentUser: Boolean = false,
    val outputParameter: String? = null,
)

/**
 * esignature.ts `findESignatureBlock` (D.6 item 1-2): the first block with `type === 'esignature'`
 * walking `sections[].rows[].blocks[]`; tolerant of any malformed shape. A block without a string
 * `fieldName` is still found (fail closed) with `fieldName = ''`. `roleName` is trimmed, blank -> null.
 */
internal fun findESignatureBlock(formDocument: JsonElement?): ESignatureBlock? {
    val sections = (formDocument as? JsonObject)?.get("sections") as? JsonArray ?: return null
    for (section in sections) {
        val rows = (section as? JsonObject)?.get("rows") as? JsonArray ?: continue
        for (row in rows) {
            val blocks = (row as? JsonObject)?.get("blocks") as? JsonArray ?: continue
            for (el in blocks) {
                val o = el as? JsonObject ?: continue
                if ((o["type"] as? JsonPrimitive)?.let { it.isString && it.content == "esignature" } != true) continue
                fun str(k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                return ESignatureBlock(
                    fieldName = str("fieldName") ?: "",
                    label = str("label"), meaning = str("meaning"), outputParameter = str("outputParameter"),
                    roleName = str("roleName")?.trim()?.ifEmpty { null },
                    requireDifferentUser = (o["requireDifferentUser"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true,
                )
            }
        }
    }
    return null
}

/** What the submit pre-check found: the step needs a signature for this action. */
internal data class SignatureNeed(val instance: InstanceRow, val row: StepRow, val stepDef: MasterWorkflowStep, val block: ESignatureBlock)

/**
 * A verified signature handed into the submit transaction (reference `claim.signature`), bound to
 * the step activation it was given for ([stepRowId] + [stepStartedAt]).
 */
internal data class VerifiedSignature(
    val block: ESignatureBlock, val signerName: String, val method: String, val operatorName: String,
    val stepRowId: String, val stepStartedAt: Long?,
)

/** Actions that never complete a step (submitCore handles them before any completion). */
private val EXEMPT_ACTIONS = setOf("pause", "resume", "fail")

/**
 * The reference route's gate (app.ts:523-530): a signature is required exactly when the frozen
 * step's form_document holds an esignature block, for EVERY action except a YES_NO `no` decision.
 * The route only ever produces submit / yes / no; the engine takes a free action string, so the
 * rule is an exempt-list: `pause`, `resume` and `fail` (which never complete the step) and a
 * YES_NO whose routing value ([UserAction.buttonOutput], the only thing YES_NO routing reads) is
 * exactly `no`. Everything else, unknown action strings included, is gated. Returns the block
 * when a signature is needed.
 */
internal fun signatureRequirement(stepDef: MasterWorkflowStep, action: UserAction): ESignatureBlock? {
    if (action.action in EXEMPT_ACTIONS) return null
    val block = findESignatureBlock(stepDef.formDocument) ?: return null
    if (stepDef.canonical() == StepType.YES_NO.wire && action.buttonOutput == "no") return null
    return block
}

/**
 * The pre-check [MissionEngine.submit] runs before asking the verifier (outside the lock). It does
 * not look at the row's state: the requirement depends only on the step and the action, and
 * submitCore re-checks it authoritatively under the lock ([requireSignatureFor]). Null when no
 * signature is needed or the step has no row (submitCore then rejects). Fails CLOSED: a spec that
 * cannot be read rejects with [SIGNATURE_REQUIRED] rather than skipping the gate.
 */
internal fun signatureNeed(tx: StoreTx, instanceId: String, stepOid: String, action: UserAction): SignatureNeed? {
    if (action.action in EXEMPT_ACTIONS) return null
    val inst = tx.instance(instanceId) ?: return null
    val row = tx.steps(instanceId).firstOrNull { it.stepOid == stepOid } ?: return null
    val spec = try {
        SpecJson.parseElement(inst.specJson)
    } catch (e: Exception) {
        throw SubmitRejection(SIGNATURE_REQUIRED, "The step's e-signature requirement could not be read: ${e.message}")
    }
    val stepDef = findStepInSpec(spec, stepOid)?.second ?: return null
    val block = signatureRequirement(stepDef, action) ?: return null
    return SignatureNeed(inst, row, stepDef, block)
}

/**
 * submitCore's authoritative gate, under the instance lock: a step that needs a signature for
 * [action] must come with one given for THIS activation of the step ([target]'s row id and
 * started_at). Otherwise the submit is rejected [SIGNATURE_REQUIRED] and nothing is written.
 */
internal fun requireSignatureFor(stepDef: MasterWorkflowStep, action: UserAction, target: StepRow, signature: VerifiedSignature?) {
    signatureRequirement(stepDef, action) ?: return
    if (signature == null) throw SubmitRejection(SIGNATURE_REQUIRED, signatureRefusalMessage(SIGNATURE_REQUIRED))
    if (signature.stepRowId != target.id || signature.stepStartedAt != target.startedAt) {
        throw SubmitRejection(SIGNATURE_REQUIRED, "The e-signature was given for an earlier activation of step ${target.stepOid}; sign again")
    }
}

/** The YES_NO answer of [action] (`step_signature.decision`): its button output, else a `yes` / `no` action. */
private fun decisionOf(action: UserAction): String? = action.buttonOutput ?: action.action.takeIf { it == "yes" || it == "no" }

private fun MasterWorkflowStep.nameOr(oid: String): String = localId.ifEmpty { oid }

/** D.6 step 3.5: a failed attempt, audited in its own transaction before any instance transaction. */
internal fun failedSignatureRow(need: SignatureNeed, code: String, action: UserAction, operatorName: String?, nowMs: Long) = SignatureRow(
    id = UUID.randomUUID().toString(), instanceId = need.instance.id, runtimeNumber = need.instance.runtimeNumber,
    runtimeLabel = need.instance.runtimeLabel, stepInstanceId = need.row.id, stepOid = need.row.stepOid,
    stepName = need.stepDef.nameOr(need.row.stepOid), signerLoginName = "", signerDisplayName = null,
    roleId = null, roleName = need.block.roleName, operatorLoginName = operatorName ?: "",
    meaning = need.block.meaning, decision = decisionOf(action),
    outcome = "failed", failureCode = code, signedAt = nowMs,
)

/**
 * submit.ts's signed branch (D.6 step 3.6), inside the completion's transaction: insert the `signed`
 * row, trace SIGNED with `<signer> as member` (Solo never qualifies a role), and override
 * `form_values[fieldName]` with the signer's name (skipped for a block without fieldName).
 * Returns the action to continue with.
 */
internal fun recordSignature(
    ctx: WorkflowContext, stepCtx: WorkflowContext, inst: InstanceRow, target: StepRow, stepDef: MasterWorkflowStep,
    sig: VerifiedSignature, action: UserAction,
): UserAction {
    ctx.tx.insertSignature(SignatureRow(
        id = UUID.randomUUID().toString(), instanceId = inst.id, runtimeNumber = inst.runtimeNumber, runtimeLabel = inst.runtimeLabel,
        stepInstanceId = target.id, stepOid = target.stepOid, stepName = stepDef.nameOr(target.stepOid),
        signerLoginName = sig.signerName, signerDisplayName = sig.signerName,
        roleId = null, roleName = sig.block.roleName, operatorLoginName = sig.operatorName,
        meaning = sig.block.meaning, decision = decisionOf(action),
        outcome = "signed", failureCode = null, signedAt = ctx.now(),
        method = sig.method, differentUserEnforced = false, roleEnforced = false,
    ))
    stepCtx.recordTrace(target.stepOid, TraceState.SIGNED, null, "${sig.signerName} as member")
    if (sig.block.fieldName.isEmpty()) return action
    return action.copy(formValues = LinkedHashMap(action.formValues ?: emptyMap()).apply { put(sig.block.fieldName, JsonPrimitive(sig.signerName)) })
}
