package com.trajectorypro.solo

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import androidx.test.filters.SdkSuppress
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.AndroidServiceControl
import com.trajectorypro.solo.background.RunService
import com.trajectorypro.solo.runtime.EngineRuntime
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The foreground service (Plan 7 Task 4, design calls B1, B2, B6). */
@RunWith(AndroidJUnit4::class)
class RunServiceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ctx.applicationContext as SoloApplication
    private val control by lazy { AndroidServiceControl(ctx) }
    private val dbName = "run-service-${UUID.randomUUID()}.db"
    private var runtime: EngineRuntime? = null

    @After
    fun cleanup() {
        // The stop goes through a start command, so wait for the destroy it causes. RUNNING is process-global: do not
        // leak a stale true, or a service still on its way, into the next test.
        val destroyed = RunService.destroyedCountForTest()
        control.stop()
        runBlocking { withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) } }
        awaitRunning(false)
        RunService.renewIntervalMs = 5 * 60_000L
        app.runtimeForTest = null
        runtime?.close()
        ctx.deleteDatabase(dbName)
    }

    private fun awaitRunning(expected: Boolean) = awaitRunningWithin(expected, 5_000)

    private fun awaitRunningWithin(expected: Boolean, ms: Long) = runBlocking {
        withTimeout(ms) { control.running.first { it == expected } }
    }

    @Test
    fun keepStartsTheServiceWithTheRunningText() {
        assertTrue(control.keep("2 workflows running"))
        awaitRunning(true)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return
        // A previous test's service may still be showing its older text; wait for this start's text.
        fun text(sbn: android.service.notification.StatusBarNotification) =
            sbn.notification.extras.getCharSequence("android.text")?.toString()
        val n = runBlocking {
            withTimeout(5_000) {
                var found = nm.activeNotifications.firstOrNull { it.id == 1 && text(it) == "2 workflows running" }
                while (found == null) {
                    delay(50)
                    found = nm.activeNotifications.firstOrNull { it.id == 1 && text(it) == "2 workflows running" }
                }
                found
            }
        }
        assertEquals("running", n.notification.channelId)
        assertEquals("2 workflows running", n.notification.extras.getCharSequence("android.text").toString())
    }

    @Test
    fun stopStopsIt() {
        assertTrue(control.keep("1 workflow running"))
        awaitRunning(true)
        control.stop()
        awaitRunning(false)
    }

    @Test
    fun aWakeRunsTheRuntime() = runBlocking {
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtime = it }
        app.runtimeForTest = rt
        rt.wakeFor("settle") // the startup reload ticks too; let it finish so only the service's wake can raise the count
        val before = rt.tickCountForTest()
        assertTrue(control.wake("test"))
        withTimeout(5_000) { while (rt.tickCountForTest() <= before) delay(50) }
    }

    /** Fix round 2 (B6): a stop while a wake is in flight leaves the service up until the wake is done. */
    @Test
    fun aStopDuringAWakeWaitsForTheWakeThenTheServiceStopsItself() = runBlocking {
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtime = it }
        app.runtimeForTest = rt
        rt.wakeFor("settle")
        val before = rt.tickCountForTest()
        val destroyed = RunService.destroyedCountForTest()
        // Occupy the engine thread for 3 s, so the service's wake has to wait for it.
        val busy = CoroutineScope(Dispatchers.IO).launch { rt.write { Thread.sleep(3_000) } }
        delay(200)
        assertTrue(control.wake("slow"))
        control.stop()
        awaitRunning(true)
        delay(1_500)
        assertTrue("still running while the wake waits", control.running.value)
        assertEquals("the wake has not ticked yet", before, rt.tickCountForTest())
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        // The busy write settles (one tick) before the queued wake runs (a second): two ticks by the time it stopped.
        assertTrue("the wake ran before the stop", rt.tickCountForTest() >= before + 2)
        busy.join()
        assertEquals(false, withTimeout(5_000) { control.running.first { !it } })
    }

    /** Fix round 2: a stop right after a start, before `onCreate`, never crashes and the service ends. */
    @Test
    fun aStopRightAfterAKeepEndsTheServiceWithoutACrash() = runBlocking {
        val created = RunService.createdCountForTest()
        val destroyed = RunService.destroyedCountForTest()
        assertTrue(control.keep("1 workflow running"))
        control.stop()
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        assertTrue("it entered the foreground", RunService.createdCountForTest() > created)
        delay(1_000) // a crash ("did not then call startForeground") would end the process here
        assertEquals(false, control.running.value)
    }

    private val refusing by lazy {
        AndroidServiceControl(ctx) { _, _ -> throw ForegroundServiceStartNotAllowedException("refused for the test") }
    }

    /** T7: a stop reaches the live service directly, so a refused start does not matter and a wake in flight finishes. */
    @Test
    @SdkSuppress(minSdkVersion = 31) // the refusal type exists from Android 12
    fun aStopReachesTheLiveServiceDirectlyAndLetsAWakeFinish() = runBlocking {
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtime = it }
        app.runtimeForTest = rt
        rt.wakeFor("settle")
        val before = rt.tickCountForTest()
        assertTrue(control.keep("1 workflow running"))
        awaitRunning(true)
        val busy = CoroutineScope(Dispatchers.IO).launch { rt.write { Thread.sleep(3_000) } }
        delay(200)
        assertTrue(control.wake("slow"))
        delay(300)
        assertTrue("delivered to the live service", refusing.stop())
        delay(1_000)
        assertTrue("still running while the wake waits", control.running.value)
        awaitRunningWithin(false, 10_000)
        assertTrue("the wake ran", rt.tickCountForTest() >= before + 2)
        busy.join()
    }

    /** T7: with no live service a refused stop reports false (the coordinator asks again next pass). */
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun aRefusedStopWithNoServiceReportsFalse() {
        awaitRunning(false)
        runBlocking { delay(300) } // let a previous test's service finish onDestroy
        assertEquals(false, refusing.stop())
    }

    /** T7: a keep command that a later stop superseded (it was still on its way) does not keep the service. */
    @Test
    fun aKeepSupersededByAStopDoesNotKeep() = runBlocking {
        val destroyed = RunService.destroyedCountForTest()
        control.stop() // supersedes every keep sent so far
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        val again = RunService.destroyedCountForTest()
        val stale = android.content.Intent(ctx, RunService::class.java).setAction(RunService.ACTION_KEEP)
            .putExtra(RunService.EXTRA_TEXT, "1 workflow running").putExtra(RunService.EXTRA_SEQ, 0L)
        androidx.core.content.ContextCompat.startForegroundService(ctx, stale)
        withTimeout(5_000) { while (RunService.destroyedCountForTest() <= again) delay(25) }
        assertEquals(false, withTimeout(5_000) { control.running.first { !it } })
    }

    @Test
    fun aPlainWakeStopsByItself() = runBlocking {
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtime = it }
        app.runtimeForTest = rt
        rt.wakeFor("settle")
        val before = rt.tickCountForTest()
        val destroyed = RunService.destroyedCountForTest()
        assertTrue(control.wake("plain"))
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        assertTrue("the wake ran", rt.tickCountForTest() > before)
        assertEquals(false, control.running.value)
    }

    /** C1: a keeping service renews its own wake lock (no coordinator pass needed) and stops renewing once stopped. */
    @Test
    fun aKeptServiceRenewsItsWakeLockUntilStopped() = runBlocking {
        RunService.renewIntervalMs = 200
        assertTrue(control.keep("1 workflow running"))
        awaitRunning(true)
        val first = RunService.wakeLockAcquiredCountForTest()
        delay(1_100)
        val renewed = RunService.wakeLockAcquiredCountForTest()
        assertTrue("renewed while keeping: $first -> $renewed", renewed >= first + 3)
        val destroyed = RunService.destroyedCountForTest()
        control.stop()
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        val atStop = RunService.wakeLockAcquiredCountForTest()
        delay(700)
        assertEquals("no renewal after the stop", atStop, RunService.wakeLockAcquiredCountForTest())
    }

    /** M8: a service started only for a wake says it is checking schedules, not that a workflow runs. */
    @Test
    fun aWakeOnlyStartShowsCheckingSchedules() = runBlocking {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue("this test needs notifications allowed", nm.areNotificationsEnabled())
        assertTrue(control.keep("2 workflows running")) // an earlier kept text must not leak into a wake-only start
        awaitRunning(true)
        val destroyed = RunService.destroyedCountForTest()
        control.stop()
        withTimeout(10_000) { while (RunService.destroyedCountForTest() <= destroyed) delay(25) }
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtime = it }
        app.runtimeForTest = rt
        rt.wakeFor("settle")
        val busy = CoroutineScope(Dispatchers.IO).launch { rt.write { Thread.sleep(2_000) } }
        delay(200)
        assertTrue(control.wake("slow"))
        awaitRunning(true)
        val text = withTimeout(5_000) {
            var t: String? = null
            while (t == null) {
                t = nm.activeNotifications.firstOrNull { it.id == RunService.NOTIFICATION_ID }
                    ?.notification?.extras?.getCharSequence("android.text")?.toString()
                if (t == null) delay(50)
            }
            t
        }
        assertEquals("Checking schedules", text)
        busy.join()
    }

    @Test
    fun theServiceRunsWithNotificationsOff() {
        // Whatever areNotificationsEnabled() says, the service starts and runs.
        assertTrue(control.keep("1 workflow running"))
        awaitRunning(true)
    }
}
