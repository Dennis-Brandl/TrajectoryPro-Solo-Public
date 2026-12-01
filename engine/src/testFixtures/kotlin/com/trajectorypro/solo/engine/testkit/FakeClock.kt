package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.core.EngineClock

/** An [EngineClock] that only moves when a test sets [nowMs] or calls [advance]. */
class FakeClock(var nowMs: Long) : EngineClock {
    override fun nowMs(): Long = nowMs
    fun advance(ms: Long) { nowMs += ms }
}
