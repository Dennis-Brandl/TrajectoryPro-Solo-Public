package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.TimerDirection

/** Source of wall-clock time. The default counts time the device slept (spec P.1). */
fun interface FormClock {
    fun nowMs(): Long

    companion object {
        /** `System.currentTimeMillis()`. */
        val System: FormClock = FormClock { java.lang.System.currentTimeMillis() }
    }
}

/** One timer's run: when it started, and its final seconds once settled (elapsed or stopped). */
data class TimerRun(val startedAtMs: Long, val settledSeconds: Int?)

/** Whole seconds since the start, from the wall clock, clamped to `[0, durationSeconds]` (spec R.10). */
fun elapsedSeconds(run: TimerRun, durationSeconds: Int, nowMs: Long): Int {
    val s = Math.floorDiv(nowMs - run.startedAtMs, 1000L)
    return s.coerceIn(0L, maxOf(durationSeconds, 0).toLong()).toInt()
}

/** `MM:SS`, minutes not wrapped at 60, never negative. A timer with no run shows its start value. */
fun timerDisplay(block: TimerBlock, run: TimerRun?, nowMs: Long): String {
    val settled = run?.settledSeconds
    val elapsed = when {
        run == null -> 0
        settled != null -> settled
        else -> elapsedSeconds(run, block.durationSeconds, nowMs)
    }
    val shown = if (block.direction == TimerDirection.COUNTDOWN) block.durationSeconds - elapsed else elapsed
    val clamped = maxOf(0, shown)
    return "${(clamped / 60).toString().padStart(2, '0')}:${(clamped % 60).toString().padStart(2, '0')}"
}
