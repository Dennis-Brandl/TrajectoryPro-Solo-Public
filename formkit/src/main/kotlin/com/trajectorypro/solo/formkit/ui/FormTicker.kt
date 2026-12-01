package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.trajectorypro.solo.formkit.state.StepFormState
import kotlinx.coroutines.delay

/**
 * Milliseconds until the next whole second since the timers started (D5: they all start with the
 * state). A state without timers has none; the answer is then a full second.
 */
internal fun StepFormState.msToNextSecond(): Long {
    val phase = timers.value.values.firstOrNull()?.startedAtMs ?: 0L
    return 1000L - Math.floorMod(nowMs() - phase, 1000L)
}

/**
 * The form-level ticker (D5): one effect per state that calls [StepFormState.tick] at each next
 * whole second of the run's clock. [FormDocumentView] hosts it, so a timer settles whether or not
 * its block is drawn. The wall clock decides what has elapsed, so a late tick (the phone slept)
 * still settles every timer whose time is up.
 */
@Composable
fun FormTicker(state: StepFormState) {
    LaunchedEffect(state) {
        if (state.timers.value.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(state.msToNextSecond())
            state.tick()
        }
    }
}
