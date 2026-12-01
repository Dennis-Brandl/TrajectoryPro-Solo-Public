package com.trajectorypro.solo.run

import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.StepView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonElement

/**
 * Where a step's typed values wait while the step is open (design call P9; Task 9's `DraftStore`). A draft is the
 * typed values only (those that differ from the seed), keyed by the step row and owned by one activation
 * ([startedAt]): [load] answers null for any other activation. [RunViewModel] saves about 300 ms after the last edit
 * and deletes on a successful submit, Back or Stop. Every call runs off the main thread (the implementation's job).
 *
 * A `null` [Drafts] passed to [RunViewModel] means no drafts: nothing is saved or restored.
 */
interface Drafts {
    suspend fun save(stepRowId: String, startedAt: Long?, typed: Map<String, JsonElement>)
    suspend fun load(stepRowId: String, startedAt: Long?): Map<String, JsonElement>?
    suspend fun delete(stepRowId: String)
}

/**
 * Collects the operator's e-signature for [StepView] before its submit (design calls P7, P8; Task 10's
 * `SignaturePrompt`). [SignResult.Signed] means the device lock was satisfied and the result is where the engine's
 * verifier reads it; [SignResult.Refused] carries one of `SignatureCodes` or the local [SIGNATURE_NO_NAME].
 *
 * A `null` [SignatureFlow] passed to [RunViewModel] refuses every signed press with `SignatureCodes.UNAVAILABLE`.
 */
interface SignatureFlow {
    suspend fun sign(step: StepView): SignResult

    /**
     * Who signs and whether this device can sign at all, re-emitted when either changes. While [SignReadiness.blocked]
     * is set the signing buttons (Continue / Yes) are disabled and No stays available. The default: always ready, no hint.
     */
    val readiness: Flow<SignReadiness> get() = flowOf(SignReadiness(null, null))

    /**
     * Forget the signature held for [step]'s row: called once its submit was accepted or rejected for a reason other
     * than `INSTANCE_BUSY`, and when the step leaves the screen. A busy outcome keeps it, so the next press reuses it.
     */
    fun release(step: StepView) {}
}

sealed interface SignResult {
    data class Signed(val verified: SignatureCheck.Verified) : SignResult
    data class Refused(val code: String) : SignResult
}

/**
 * [SignatureFlow.readiness]: [signerName] the Settings name (null or blank: no hint); [blocked] [SIGNATURE_NO_NAME]
 * or `SignatureCodes.NO_DEVICE_LOCK` while the device cannot sign, else null.
 */
data class SignReadiness(val signerName: String?, val blocked: String?)

/** A local refusal (never sent to the engine): Settings has no signer name (P7). */
const val SIGNATURE_NO_NAME = "SIGNATURE_NO_NAME"
