package com.trajectorypro.solo

import android.app.PendingIntent
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.AlarmApi
import com.trajectorypro.solo.background.AlarmPlan
import com.trajectorypro.solo.background.AndroidWakeAlarms
import com.trajectorypro.solo.background.WakeReceiver
import com.trajectorypro.solo.background.WakeReceiver.Companion.EXTRA_EXACT
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The one wake alarm (Plan 7 Task 3, design call B4). */
@RunWith(AndroidJUnit4::class)
class WakeAlarmsTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun lookup(): PendingIntent? = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, WakeReceiver::class.java).setAction(WakeReceiver.ACTION_ALARM),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    )

    @After
    fun cleanup() {
        AndroidWakeAlarms(ctx).set(null)
    }

    @Test
    fun setArmsOneAlarmAndNullCancelsIt() {
        val alarms = AndroidWakeAlarms(ctx)
        alarms.set(AlarmPlan(System.currentTimeMillis() + 60_000, exact = false))
        assertNotNull(lookup())
        alarms.set(null)
        assertNull(lookup())
    }

    @Test
    fun aSecurityExceptionFallsBackToInexact() {
        val calls = mutableListOf<String>()
        val api = object : AlarmApi {
            override fun exact(at: Long, pi: PendingIntent) { calls += "exact@$at"; throw SecurityException("no permission") }
            override fun inexact(at: Long, pi: PendingIntent) { calls += "inexact@$at" }
            override fun cancel(pi: PendingIntent) { calls += "cancel" }
        }
        val at = System.currentTimeMillis() + 60_000
        AndroidWakeAlarms(ctx, api).set(AlarmPlan(at, exact = true))
        assertEquals(listOf("exact@$at", "inexact@$at"), calls)
    }

    private val quietApi = object : AlarmApi {
        override fun exact(at: Long, pi: PendingIntent) {}
        override fun inexact(at: Long, pi: PendingIntent) {}
        override fun cancel(pi: PendingIntent) {}
    }

    @Test
    fun theArmedIntentCarriesTheExactFlagActuallyUsed() {
        val at = System.currentTimeMillis() + 60_000
        val alarms = AndroidWakeAlarms(ctx, quietApi)
        alarms.set(AlarmPlan(at, exact = true))
        assertEquals(true, alarms.lastIntentForTest()!!.getBooleanExtra(EXTRA_EXACT, false))
        alarms.set(AlarmPlan(at, exact = false))
        assertEquals(false, alarms.lastIntentForTest()!!.getBooleanExtra(EXTRA_EXACT, true))
    }

    @Test
    fun theFallbackIntentSaysInexact() {
        val refusing = object : AlarmApi {
            override fun exact(at: Long, pi: PendingIntent) = throw SecurityException("no permission")
            override fun inexact(at: Long, pi: PendingIntent) {}
            override fun cancel(pi: PendingIntent) {}
        }
        val alarms = AndroidWakeAlarms(ctx, refusing)
        alarms.set(AlarmPlan(System.currentTimeMillis() + 60_000, exact = true))
        assertEquals(false, alarms.lastIntentForTest()!!.getBooleanExtra(EXTRA_EXACT, true))
    }
}
