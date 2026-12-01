package com.trajectorypro.solo

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.ServiceControl
import com.trajectorypro.solo.background.SystemEventsReceiver
import com.trajectorypro.solo.background.WakeReceiver
import com.trajectorypro.solo.background.WakeRunner
import com.trajectorypro.solo.data.library.RoomLibraryStore
import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.schedule.LibraryScheduleCatalog
import com.trajectorypro.solo.schedule.RuntimeScheduleGateway
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.settings.AndroidDeviceStatus
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Boot, update and permission broadcasts reach the runtime (Plan 7 Task 3). */
@RunWith(AndroidJUnit4::class)
class SystemEventsReceiverTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ctx.applicationContext as SoloApplication
    private val dbName = "system-events-${UUID.randomUUID()}.db"
    private val zone: ZoneId = ZoneId.systemDefault()
    private val runtimes = mutableListOf<EngineRuntime>()

    private class TestClock(start: Long) : EngineClock {
        val now = AtomicLong(start)
        override fun nowMs(): Long = now.get()
        fun advance(ms: Long) { now.addAndGet(ms) }
    }

    /** 2026-11-20T10:00:00Z: on a whole minute in every zone with whole-minute offsets. */
    private val clock = TestClock(1_795_168_800_000L)

    /** A [ServiceControl] that records wakes and accepts or refuses them. */
    private class FakeServices(private val accept: Boolean, private val throws: Boolean = false) : ServiceControl {
        val wakes = mutableListOf<String>()
        override fun keep(runningText: String) = accept
        override fun wake(reason: String): Boolean {
            wakes += reason
            if (throws) throw IllegalStateException("not a refusal")
            return accept
        }
        override fun stop() = true
        override val running: StateFlow<Boolean> = MutableStateFlow(false)
    }

    @After
    fun cleanup() {
        app.servicesForTest = null
        app.runtimeForTest = null
        runtimes.forEach { runCatching { it.close() } }
        ctx.deleteDatabase(dbName)
    }

    private fun newRuntime(): EngineRuntime = EngineRuntime(ctx, clock, dbName).also { runtimes += it }

    private fun step(oid: String, type: String) =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"}"""

    private fun waitSpec(oid: String) =
        """{"local_id":"$oid","oid":"$oid","version":"1.0.0","state":"Effective","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
            """"steps":[${step("start", "START")},${step("ask", "USER_INTERACTION")},${step("end", "END")}],""" +
            """"connections":[{"from_step_id":"start","to_step_id":"ask"},{"from_step_id":"ask","to_step_id":"end"}]}"""

    private suspend fun awaitWakes(before: Int, count: Int) =
        withTimeout(20_000) { while (WakeRunner.finishedCountForTest() < before + count) delay(50) }

    /** A slot that passed while the phone was off (R2: enabled ahead, then the clock moved past it, inside the tolerance). */
    @Test
    fun aRepeatedBootFiresThePassedSlotOnce() = runBlocking {
        val rt = newRuntime()
        val lib = RoomLibraryStore(rt.database)
        val gateway = RuntimeScheduleGateway(rt, LibraryScheduleCatalog(lib)) { ScheduleActor.User("Tester") }
        lib.transaction {
            insert(MasterRecord(
                id = 0, key = EntryKey("wf-boot", "1.0.0", "Effective"), name = "Boot", libraryName = null, description = null,
                specJson = waitSpec("wf-boot"), contentHash = "hash-boot", needsV2Reasons = emptyList(), warnings = emptyList(),
                importedAt = clock.nowMs(), sourceName = null,
            ))
        }
        val slot = LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMs() + MINUTE), zone)
        val item = ScheduleItemInput(WorkflowRef("wf-boot", "Boot", null), null, emptyMap(), emptyList())
        val master = gateway.saveMaster(null, ScheduleDefinition("Once", null, Recurrence.Once(slot), listOf(item)), null)
        gateway.enable(master.id)
        clock.advance(2 * MINUTE) // the phone was off past the slot: 1 minute late

        app.runtimeForTest = rt
        app.servicesForTest = FakeServices(accept = false) // the service refuses: the goAsync path runs
        val before = WakeRunner.finishedCountForTest()
        val receiver = SystemEventsReceiver()
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        awaitWakes(before, 2)

        val live = rt.read { liveRuns() }
        assertEquals(listOf("RS-1 / occurrence 1"), live.map { it.scheduleLabel })
    }

    @Test
    fun aPermissionChangeRefreshesTheExactAlarmState() = runBlocking {
        app.runtimeForTest = newRuntime()
        val services = FakeServices(accept = true)
        app.servicesForTest = services
        val before = WakeRunner.finishedCountForTest()
        SystemEventsReceiver().onReceive(ctx, Intent("android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"))
        awaitWakes(before, 1)
        assertEquals(AndroidDeviceStatus(ctx).exactAlarmsAllowed(), app.exactAlarms.allowed.value)
        assertTrue("the permission change never starts the service", services.wakes.isEmpty())
    }

    /** M4: a service start that throws something other than a refusal falls back to the goAsync wake. */
    @Test
    fun aThrowingServiceStartFallsBackToTheReceiverWake() = runBlocking {
        app.runtimeForTest = newRuntime()
        val services = FakeServices(accept = true, throws = true)
        app.servicesForTest = services
        val before = WakeRunner.finishedCountForTest()
        SystemEventsReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        WakeReceiver().onReceive(ctx, Intent(WakeReceiver.ACTION_ALARM).putExtra(WakeReceiver.EXTRA_EXACT, true))
        awaitWakes(before, 2)
        assertEquals(listOf(Intent.ACTION_BOOT_COMPLETED, "alarm"), services.wakes)
    }

    @Test
    fun bootAndUpdateStartTheServiceFirst() {
        val services = FakeServices(accept = true)
        app.servicesForTest = services
        val before = WakeRunner.finishedCountForTest()
        SystemEventsReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        SystemEventsReceiver().onReceive(ctx, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED), services.wakes)
        assertEquals(before, WakeRunner.finishedCountForTest()) // the goAsync path did not run
    }

    private companion object {
        const val MINUTE = 60_000L
    }
}
