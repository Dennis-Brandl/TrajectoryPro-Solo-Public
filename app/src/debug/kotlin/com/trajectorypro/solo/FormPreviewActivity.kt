package com.trajectorypro.solo

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.buttons.barStyleOf
import com.trajectorypro.solo.formkit.buttons.prepareStepDocument
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.SignatureMode
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.state.FormClock
import com.trajectorypro.solo.formkit.ui.BarAction
import com.trajectorypro.solo.formkit.ui.FormHost
import com.trajectorypro.solo.formkit.ui.FormTheme
import com.trajectorypro.solo.formkit.ui.StepForm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Debug-only preview of the FormKit kitchen sink (`assets/kitchen-sink.json`) in a real
 * [StepFormState]: toggle legacy / fixed row, Continue / Yes-No and light / dark, and drag the
 * width between 320 and 1440 dp to watch the tier change. A job press shows a toast.
 */
class FormPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raw: JsonElement = assets.open("kitchen-sink.json").use { Json.parseToJsonElement(it.readBytes().decodeToString()) }
        setContent { MaterialTheme { Preview(raw) } }
    }
}

@Composable
private fun Preview(raw: JsonElement) {
    val context = LocalContext.current
    var fixed by rememberSaveable { mutableStateOf(true) }
    var yesNo by rememberSaveable { mutableStateOf(false) }
    var dark by rememberSaveable { mutableStateOf(false) }
    var width by remember { mutableFloatStateOf(380f) }
    val kind = if (yesNo) StepKind.YESNO else StepKind.CONTINUE

    // A new state per arrangement, like a new step instance: the timers start again.
    val state = remember(fixed, kind) {
        StepFormState(
            "preview-${if (fixed) "fixed" else "legacy"}-${kind.key}",
            prepareStepDocument(raw, kind, fixed),
            emptyMap(),
            FormClock.System,
            SignatureMode.DeviceLock,
        )
    }
    val signatureField = remember(state) {
        state.document.sections.flatMap { it.rows }.flatMap { it.blocks }.filterIsInstance<ESignatureBlock>().firstOrNull()?.fieldName
    }
    val host = FormHost(
        signed = signatureField != null,
        actionsEnabled = true,
        onJob = { Toast.makeText(context, "Job pressed: ${it.key}", Toast.LENGTH_SHORT).show() },
    )
    val barStyle = remember {
        barStyleOf(buildJsonObject { put("format", "fixed") })
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Toggle(if (fixed) "Fixed row" else "Legacy", fixed) { fixed = it }
            Toggle(if (yesNo) "Yes / No" else "Continue", yesNo) { yesNo = it }
            Toggle(if (dark) "Dark" else "Light", dark) { dark = it }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("${width.toInt()} dp", Modifier.width(72.dp))
            Slider(value = width, onValueChange = { width = it }, valueRange = 320f..1440f)
        }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF888888))
                .horizontalScroll(rememberScrollState()),
        ) {
            FormTheme(dark = dark) {
                Box(Modifier.width(width.dp).fillMaxHeight()) {
                    StepForm(
                        state = state,
                        kind = kind,
                        buttonBar = if (fixed) barStyle else null,
                        host = host,
                        back = BarAction(true) { Toast.makeText(context, "Back", Toast.LENGTH_SHORT).show() },
                        stop = BarAction(true) { Toast.makeText(context, "Stop", Toast.LENGTH_SHORT).show() },
                        compact = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun Toggle(label: String, selected: Boolean, onChange: (Boolean) -> Unit) {
    FilterChip(selected = selected, onClick = { onChange(!selected) }, label = { Text(label) }, modifier = Modifier.padding(end = 8.dp))
}
