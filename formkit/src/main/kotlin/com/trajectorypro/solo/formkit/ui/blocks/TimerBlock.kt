package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.model.Emphasis
import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.state.timerDisplay
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.msToNextSecond
import com.trajectorypro.solo.formkit.ui.sp
import kotlinx.coroutines.delay

internal const val STOP_LABEL = "Stop"

/**
 * The timer (spec R.10): label, `MM:SS` at `2xl` with tabular figures and, while running, a secondary
 * Stop button. The run lives in the step state (D5), so redrawing this view never restarts it; the
 * view only samples the clock once a second to redraw. Settling is the form ticker's job.
 */
@Composable
internal fun TimerBlockView(block: TimerBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val state = env.state
    val runs by state.timers.collectAsState()
    val run = runs[block.id]
    var now by remember(state) { mutableLongStateOf(state.nowMs()) }
    LaunchedEffect(state) {
        while (true) {
            now = state.nowMs()
            delay(state.msToNextSecond())
        }
    }
    val settled = run?.settledSeconds != null
    Column(
        Modifier.fillMaxWidth().capWidth(sizing).floor(sizing).testTag("content:${block.id}"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FieldLabel(block.label, false)
        Text(
            timerDisplay(block, run, now),
            style = env.bodyStyle.copy(fontSize = TypeToken.XL2.sp(), fontFeatureSettings = "tnum"),
            modifier = Modifier.testTag("timer:${block.id}"),
        )
        if (!settled) {
            Box {
                FormButton(
                    STOP_LABEL, Emphasis.SECONDARY, true,
                    onClick = { state.stopTimer(block.id) },
                    modifier = Modifier.testTag("timer-stop:${block.id}"),
                    size = block.size, sizeAt = block.sizeAt,
                )
            }
        }
    }
}
