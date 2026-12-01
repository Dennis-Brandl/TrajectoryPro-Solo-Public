package com.trajectorypro.solo.voice

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "SpeechSource"

/** Whether this device can dictate right now. */
enum class VoiceAvailability { READY, NEEDS_NETWORK, UNAVAILABLE }

/** A source of dictated text. Tests substitute a fake. */
interface SpeechSource {
    fun availability(): VoiceAvailability

    /**
     * Listens once; the recognised text, or null for another error. A recogniser that cannot work without a network
     * throws [VoiceNetworkException]; one without the language (no language pack, or not supported) throws
     * [VoiceUnavailableException]; nothing usable heard (no match, speech timeout) throws [VoiceNoMatchException].
     * Cancelling the call stops listening.
     */
    suspend fun listen(): String?
}

/** The recogniser failed for want of a network; the button shows the needs-network copy. */
class VoiceNetworkException(message: String) : Exception(message)

/** The recogniser cannot work in this language on this device (errors 12, 13); the button shows the unavailable copy. */
class VoiceUnavailableException(message: String) : Exception(message)

/** The recogniser heard nothing it could use (errors 6, 7, or an empty result); the button asks to try again. */
class VoiceNoMatchException(message: String) : Exception(message)

/** `SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED` / `ERROR_LANGUAGE_UNAVAILABLE` (API 31 constants). */
private const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
private const val ERROR_LANGUAGE_UNAVAILABLE = 13

/** A recogniser error as the exception the button shows copy for, or null (no copy: busy, client, permission...). */
internal fun speechErrorFailure(error: Int): Exception? = when (error) {
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
        VoiceNetworkException("recognition error $error")
    ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE -> VoiceUnavailableException("recognition error $error")
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceNoMatchException("recognition error $error")
    else -> null
}

/** The speech source the voice buttons use; the default is the platform recogniser over the local context. */
val LocalSpeechSource = compositionLocalOf<SpeechSource?> { null }

/** The platform [SpeechRecognizer], preferring on-device recognition. It is created and used on the main thread. */
class AndroidSpeechSource(private val context: Context) : SpeechSource {
    private fun onDevice() = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    override fun availability(): VoiceAvailability {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return VoiceAvailability.UNAVAILABLE
        if (onDevice() || networkConnected()) return VoiceAvailability.READY
        return VoiceAvailability.NEEDS_NETWORK
    }

    private fun networkConnected(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    override suspend fun listen(): String? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val recognizer = try {
                if (onDevice()) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
            } catch (e: Exception) {
                Log.w(TAG, "recognizer could not be created", e)
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            fun finish(text: String?, failure: Exception? = null) {
                if (cont.isActive) { if (failure != null) cont.resumeWithException(failure) else cont.resume(text) }
                recognizer.destroy()
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }
                    if (text != null) finish(text) else finish(null, VoiceNoMatchException("empty result"))
                }
                override fun onError(error: Int) {
                    Log.w(TAG, "speech recognition error $error")
                    finish(null, speechErrorFailure(error))
                }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            cont.invokeOnCancellation { recognizer.cancel(); recognizer.destroy() }
            try {
                recognizer.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true),
                )
            } catch (e: Exception) {
                Log.w(TAG, "startListening failed", e)
                finish(null)
            }
        }
    }
}
