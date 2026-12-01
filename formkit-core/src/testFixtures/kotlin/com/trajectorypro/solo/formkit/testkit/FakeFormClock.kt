package com.trajectorypro.solo.formkit.testkit

import com.trajectorypro.solo.formkit.state.FormClock

/** A clock the test moves by hand. Shared by the JVM tests and the device suite. */
class FakeFormClock(var nowMs: Long = 1_000_000L) : FormClock {
    override fun nowMs(): Long = nowMs

    fun advanceMs(ms: Long) {
        nowMs += ms
    }

    fun advanceSeconds(s: Long) = advanceMs(s * 1000)
}
