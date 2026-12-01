package com.trajectorypro.solo.voice

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

const val VOICE_DENIED = "Allow the microphone to dictate."
const val VOICE_NEEDS_NETWORK = "Voice input needs a network connection on this device."
const val VOICE_UNAVAILABLE = "Voice input isn't available on this device."
const val VOICE_NO_MATCH = "Didn't catch that — try again."

private val MIC: ImageVector = ImageVector.Builder("Mic", 24.dp, 24.dp, 24f, 24f).addPath(
    pathData = addPathNodes(
        "M12,14c1.66,0 3,-1.34 3,-3V5c0,-1.66 -1.34,-3 -3,-3S9,3.34 9,5v6c0,1.66 1.34,3 3,3z" +
            "M17.3,11c0,3 -2.54,5.1 -5.3,5.1S6.7,14 6.7,11H5c0,3.41 2.72,6.23 6,6.72V21h2v-3.28c3.28,-0.48 6,-3.3 6,-6.72h-1.7z",
    ),
    fill = androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.Black),
).build()

/** The speech source in force: the one provided through [LocalSpeechSource] (tests), else the platform recogniser. */
@Composable
fun rememberSpeechSource(): SpeechSource {
    val provided = LocalSpeechSource.current
    val context = LocalContext.current
    return provided ?: remember(context) { AndroidSpeechSource(context) }
}

/**
 * A microphone for a text field: the first tap asks for the microphone, then dictates once and passes the text to
 * [insert]. While it listens the icon is tinted on a filled circle (`Listening`), and another tap stops listening.
 * A refusal, a missing network, a missing recogniser or language, or nothing heard shows its copy instead.
 */
@Composable
fun VoiceButton(source: SpeechSource, insert: (String) -> Unit, onMessage: (String?) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var listening by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun start() {
        if (listening) return
        when (source.availability()) {
            VoiceAvailability.NEEDS_NETWORK -> onMessage(VOICE_NEEDS_NETWORK)
            VoiceAvailability.UNAVAILABLE -> onMessage(VOICE_UNAVAILABLE)
            VoiceAvailability.READY -> {
                onMessage(null)
                listening = true
                // Lazy, so [job] is this listen before its body (and its finally) can run.
                val listen = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        source.listen()?.let(insert)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: VoiceNetworkException) {
                        Log.w("VoiceButton", "voice needs a network", e)
                        onMessage(VOICE_NEEDS_NETWORK)
                    } catch (e: VoiceUnavailableException) {
                        Log.w("VoiceButton", "voice unavailable", e)
                        onMessage(VOICE_UNAVAILABLE)
                    } catch (_: VoiceNoMatchException) {
                        onMessage(VOICE_NO_MATCH)
                    } catch (e: Exception) {
                        Log.w("VoiceButton", "voice failed", e)
                    } finally {
                        // A stopped listen cleans up a dispatch late; by then a new tap may own the button.
                        if (job === coroutineContext[Job]) {
                            listening = false
                            job = null
                        }
                    }
                }
                job = listen
                listen.start()
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else onMessage(VOICE_DENIED)
    }
    IconButton(
        onClick = {
            if (listening) {
                job?.cancel() // stops the recogniser; the finally block returns the button to idle
                listening = false
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        },
        modifier = Modifier.testTag("voice"),
        colors = if (listening) {
            IconButtonDefaults.iconButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.primary,
            )
        } else {
            IconButtonDefaults.iconButtonColors()
        },
    ) {
        Icon(MIC, contentDescription = if (listening) "Listening" else "Dictate")
    }
}

/** The voice copy line; shown by the host outside the field trailing slot. */
@Composable
fun VoiceMessage(text: String, padded: Boolean = true) {
    Text(
        text,
        Modifier.then(if (padded) Modifier.padding(horizontal = 16.dp, vertical = 4.dp) else Modifier)
            .testTag("voice-message").semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
    )
}
