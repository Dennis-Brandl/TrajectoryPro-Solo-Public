package com.trajectorypro.solo.signature

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.SignatureCodes
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.run.SIGNATURE_NO_NAME
import com.trajectorypro.solo.run.SignReadiness
import com.trajectorypro.solo.run.SignResult
import com.trajectorypro.solo.run.SignatureFlow
import com.trajectorypro.solo.settings.SettingsStore
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * The run screen's [SignatureFlow] over the device's own screen lock (design calls P7, P8; spec §7.6).
 *
 * [sign] checks, in order: the Settings signer name (empty: [SIGNATURE_NO_NAME]); whether the device can
 * authenticate with [signatureAuthenticators] at all ([availabilityCode]); then shows a [BiometricPrompt] titled
 * `Sign “{stepName}”` with the block's `meaning` (or `Confirm it's you`) as subtitle. Success puts the result into
 * [signatures] for the engine's verifier; every prompt error maps through [promptErrorCode].
 *
 * App-scoped: [activity] answers the current [FragmentActivity] (null while none is alive), so a rotation never
 * leaves it holding a dead one. A prompt whose activity is destroyed mid-prompt ends `CANCELLED` (its callback cannot
 * outlive the activity); a cancelled caller cancels the prompt.
 */
class SignaturePrompt(
    private val activity: () -> FragmentActivity?,
    private val settings: SettingsStore,
    private val signatures: DeviceSignatures,
    private val context: Context,
) : SignatureFlow {
    private val lockChecks = MutableStateFlow(0)

    override val readiness: Flow<SignReadiness> =
        combine(settings.settings.map { it.signerName }.distinctUntilChanged(), lockChecks) { name, _ ->
            val blocked = when {
                name.isBlank() -> SIGNATURE_NO_NAME
                availabilityCode() == SignatureCodes.NO_DEVICE_LOCK -> SignatureCodes.NO_DEVICE_LOCK
                else -> null
            }
            SignReadiness(name, blocked)
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    /** Re-check the device lock (the operator may have set one in system Settings): call when the app resumes. */
    fun recheck() { lockChecks.value++ }

    override fun release(step: StepView) = signatures.clear(step.instanceId, step.stepRowId)

    override suspend fun sign(step: StepView): SignResult {
        val name = settings.settings.first().signerName.trim()
        if (name.isEmpty()) return SignResult.Refused(SIGNATURE_NO_NAME)
        availabilityCode()?.let { recheck(); return SignResult.Refused(it) }
        val result = withContext(Dispatchers.Main.immediate) { prompt(step) }
        return when (result) {
            is PromptResult.Error -> SignResult.Refused(result.code)
            is PromptResult.Success -> {
                val verified = SignatureCheck.Verified(name, methodOf(result.authenticationType))
                signatures.put(step.instanceId, step.stepRowId, verified)
                SignResult.Signed(verified)
            }
        }
    }

    /** Why this device cannot sign now, or null when it can (try the prompt). */
    private fun availabilityCode(): String? {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val secure = keyguard?.isDeviceSecure ?: false
        val can = BiometricManager.from(context).canAuthenticate(signatureAuthenticators(Build.VERSION.SDK_INT))
        return availabilityCode(can, secure)
    }

    private sealed interface PromptResult {
        data class Success(val authenticationType: Int) : PromptResult
        data class Error(val code: String) : PromptResult
    }

    /** On the main thread: show the prompt and wait for its one terminal callback. */
    private suspend fun prompt(step: StepView): PromptResult {
        val host = activity()
        // androidx.biometric drops an authenticate() after onSaveInstanceState with no callback at all, which would
        // leave this coroutine (and the step's buttons) waiting forever: refuse instead, so the press resolves (M1).
        promptHostCode(
            present = host != null,
            state = host?.lifecycle?.currentState ?: Lifecycle.State.DESTROYED,
            finishing = host?.isFinishing ?: true,
            stateSaved = host?.supportFragmentManager?.isStateSaved ?: true,
        )?.let { return PromptResult.Error(it) }
        host!!
        return suspendCancellableCoroutine { cont ->
            var observer: DefaultLifecycleObserver? = null
            fun finish(r: PromptResult) {
                observer?.let { host.lifecycle.removeObserver(it) }
                observer = null
                if (cont.isActive) cont.resume(r)
            }
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                    finish(PromptResult.Success(result.authenticationType))
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) =
                    finish(PromptResult.Error(promptErrorCode(errorCode)))
                // onAuthenticationFailed: a rejected finger; the prompt stays up and the operator may try again.
            }
            val prompt = try {
                BiometricPrompt(host, ContextCompat.getMainExecutor(host), callback).also {
                    it.authenticate(promptInfo(step))
                }
            } catch (e: Exception) { // IllegalArgumentException for a combination this API level refuses
                finish(PromptResult.Error(SignatureCodes.UNAVAILABLE))
                return@suspendCancellableCoroutine
            }
            observer = object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    prompt.cancelAuthentication()
                    finish(PromptResult.Error(SignatureCodes.CANCELLED))
                }
            }.also { host.lifecycle.addObserver(it) }
            cont.invokeOnCancellation {
                // Cancellation may arrive on any thread; the prompt is touched on the main thread only.
                ContextCompat.getMainExecutor(host).execute {
                    prompt.cancelAuthentication()
                    observer?.let { host.lifecycle.removeObserver(it) }
                    observer = null
                }
            }
        }
    }

    private fun promptInfo(step: StepView): BiometricPrompt.PromptInfo =
        BiometricPrompt.PromptInfo.Builder()
            .setTitle(promptTitle(step.stepName))
            .setSubtitle(promptSubtitle(signatureMeaning(step)))
            // DEVICE_CREDENTIAL is allowed, so androidx.biometric forbids a negative button: the system supplies Cancel.
            .setAllowedAuthenticators(signatureAuthenticators(Build.VERSION.SDK_INT))
            .setConfirmationRequired(true)
            .build()
}

/**
 * The authenticators a signature accepts (P8): `BIOMETRIC_STRONG or DEVICE_CREDENTIAL` on API 30+; before that
 * androidx.biometric supports DEVICE_CREDENTIAL only together with `BIOMETRIC_WEAK`.
 */
fun signatureAuthenticators(sdkInt: Int): Int =
    if (sdkInt >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

/**
 * `BiometricManager.canAuthenticate` ([canAuthenticate]) and `KeyguardManager.isDeviceSecure` ([deviceSecure]) as a
 * refusal code, or null when the prompt may run. No screen lock (or nothing enrolled) is `NO_DEVICE_LOCK`; missing or
 * unavailable hardware is `UNAVAILABLE`. An unknown status lets the prompt decide.
 */
fun availabilityCode(canAuthenticate: Int, deviceSecure: Boolean): String? = when {
    !deviceSecure -> SignatureCodes.NO_DEVICE_LOCK
    canAuthenticate == BiometricManager.BIOMETRIC_SUCCESS -> null
    canAuthenticate == BiometricManager.BIOMETRIC_STATUS_UNKNOWN -> null
    canAuthenticate == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> SignatureCodes.NO_DEVICE_LOCK
    else -> SignatureCodes.UNAVAILABLE // NO_HARDWARE, HW_UNAVAILABLE, SECURITY_UPDATE_REQUIRED, UNSUPPORTED
}

/**
 * Whether the activity can host a prompt now, as a refusal code (null: it can). No activity is `UNAVAILABLE`; one that
 * is finishing, not yet (or no longer) STARTED, or whose state is already saved is `CANCELLED`: androidx.biometric
 * would ignore the request there without ever calling back.
 */
fun promptHostCode(present: Boolean, state: Lifecycle.State, finishing: Boolean, stateSaved: Boolean): String? = when {
    !present -> SignatureCodes.UNAVAILABLE
    finishing || stateSaved || !state.isAtLeast(Lifecycle.State.STARTED) -> SignatureCodes.CANCELLED
    else -> null
}

/**
 * A [BiometricPrompt] error as a refusal code: lockout is `LOCKOUT`; nothing enrolled / no credential is
 * `NO_DEVICE_LOCK`; missing or unavailable hardware is `UNAVAILABLE`; a user cancel, the system's Cancel, a timeout
 * and every other error are `CANCELLED`.
 */
fun promptErrorCode(errorCode: Int): String = when (errorCode) {
    BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> SignatureCodes.LOCKOUT
    BiometricPrompt.ERROR_NO_BIOMETRICS, BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> SignatureCodes.NO_DEVICE_LOCK
    BiometricPrompt.ERROR_HW_UNAVAILABLE, BiometricPrompt.ERROR_HW_NOT_PRESENT -> SignatureCodes.UNAVAILABLE
    else -> SignatureCodes.CANCELLED
}

/**
 * The signature row's method (P8): `biometric` for a fingerprint / face, `device_credential` for a PIN / pattern /
 * password, and `device_lock` when the system cannot say which (`AUTHENTICATION_RESULT_TYPE_UNKNOWN`, Android 10):
 * the user's ruling is that an audit row must not claim a method it does not know.
 */
fun methodOf(authenticationType: Int): String = when (authenticationType) {
    BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC -> "biometric"
    BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL -> "device_credential"
    else -> "device_lock"
}

fun promptTitle(stepName: String): String = "Sign “$stepName”"

fun promptSubtitle(meaning: String?): String = meaning?.takeIf { it.isNotBlank() } ?: "Confirm it's you"

/** The first e-signature block's `meaning` in [step]'s form (the block the engine checks), else null. */
fun signatureMeaning(step: StepView): String? {
    val doc = FormDocumentParser.accept(step.formDocument) ?: return null
    return runCatching {
        FormDocumentParser.parse(doc).sections.asSequence().flatMap { it.rows }.flatMap { it.blocks }
            .filterIsInstance<ESignatureBlock>().firstOrNull()?.meaning
    }.getOrNull()
}
