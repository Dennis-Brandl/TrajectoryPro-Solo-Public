package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.library.RoomLibraryStore
import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.schedule.LibraryScheduleCatalog
import com.trajectorypro.solo.schedule.RuntimeScheduleGateway
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.recurrence.IntervalUnit
import com.trajectorypro.solo.scheduling.recurrence.RangeEnd
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.settings.SettingsStore
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import android.content.Intent
import com.trajectorypro.solo.runtime.ClockChangeReceiver
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.recurrence.CalendarRange
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The scheduler inside the app's [EngineRuntime] (Plan 6 Task 11, S6), on a real database and a test clock. */
@RunWith(AndroidJUnit4::class)
class ScheduleRuntimeTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "schedule-runtime-${UUID.randomUUID()}.db"
    private val settingsFile = "settings-schedule-${UUID.randomUUID()}"
    private val runtimes = mutableListOf<EngineRuntime>()
    private val zone: ZoneId = ZoneId.systemDefault()

    private class TestClock(start: Long) : EngineClock {
        val now = AtomicLong(start)
        override fun nowMs(): Long = now.get()
        fun advance(ms: Long) { now.addAndGet(ms) }
    }

    /** 2026-11-20T10:00:00Z: on a whole minute in every zone with whole-minute offsets. */
    private val clock = TestClock(1_795_168_800_000L)

    private val settings by lazy { SettingsStore(ctx, settingsFile) }

    /** The phone's zone the runtime sees; a test may move it (the [ZoneProvider] seam). */
    private val phoneZone = AtomicReference(zone)

    private fun newRuntime(): EngineRuntime =
        EngineRuntime(
            ctx, clock, dbName, lateToleranceMinutes = settings.settings.map { it.lateToleranceMinutes },
            zone = ZoneProvider { phoneZone.get() },
        ).also { runtimes += it }

    @After
    fun cleanup() {
        runtimes.forEach { runCatching { it.close() } }
        ctx.deleteDatabase(dbName)
        File(ctx.filesDir, "datastore/$settingsFile.preferences_pb").delete()
    }

    private fun step(oid: String, type: String) =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"}"""

    /** START -> USER_INTERACTION `ask` -> END: stays live until answered. */
    private fun waitSpec(oid: String) =
        """{"local_id":"$oid","oid":"$oid","version":"1.0.0","state":"Effective","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
            """"steps":[${step("start", "START")},${step("ask", "USER_INTERACTION")},${step("end", "END")}],""" +
            """"connections":[{"from_step_id":"start","to_step_id":"ask"},{"from_step_id":"ask","to_step_id":"end"}]}"""

    private class Rig(val runtime: EngineRuntime, val gateway: RuntimeScheduleGateway, val library: RoomLibraryStore)

    private fun rig(): Rig {
        val rt = newRuntime()
        val lib = RoomLibraryStore(rt.database)
        return Rig(rt, RuntimeScheduleGateway(rt, LibraryScheduleCatalog(lib)) { ScheduleActor.User("Tester") }, lib)
    }

    private fun Rig.addWorkflow(oid: String, name: String): Long = library.transaction {
        insert(MasterRecord(
            id = 0, key = EntryKey(oid, "1.0.0", "Effective"), name = name, libraryName = null, description = null,
            specJson = waitSpec(oid), contentHash = "hash-$oid", needsV2Reasons = emptyList(), warnings = emptyList(),
            importedAt = clock.nowMs(), sourceName = null,
        ))
    }

    /** "Every 1 minute from now + 1 min", in the phone's zone. */
    private fun everyMinute(): Recurrence = Recurrence.Interval(
        every = 1, unit = IntervalUnit.MINUTES,
        startAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMs() + MINUTE), zone),
        range = RangeEnd.NoEnd,
    )

    private fun item(oid: String, name: String, triggerOn: List<String>? = null, chain: List<ScheduleItemInput> = emptyList()) =
        ScheduleItemInput(WorkflowRef(oid, name, null), triggerOn, emptyMap(), chain)

    private suspend fun Rig.enable(vararg items: ScheduleItemInput): RuntimeScheduleRow {
        val master = gateway.saveMaster(null, ScheduleDefinition("Every minute", null, everyMinute(), items.toList()), null)
        return gateway.enable(master.id)
    }

    @Test
    fun anEnabledIntervalScheduleStartsItsRunWithoutPolling() = runBlocking {
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        val rs = r.enable(item("wf-parent", "Parent"))
        assertEquals("RS-1", rs.label)
        assertEquals(emptyList<Any>(), r.runtime.read { liveRuns() })

        clock.advance(MINUTE)
        r.runtime.wake()

        val run = r.runtime.read { liveRuns() }.single()
        assertEquals("RS-1 / occurrence 1", run.scheduleLabel)
        assertEquals("schedule", r.runtime.read { instance(run.instanceId) }!!.triggeredBy)
    }

    @Test
    fun aChainStartsInTheSameSettleAsItsParentEnded() = runBlocking {
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        r.addWorkflow("wf-child", "Child")
        r.enable(item("wf-parent", "Parent", chain = listOf(item("wf-child", "Child", triggerOn = listOf("completed")))))
        clock.advance(MINUTE)
        r.runtime.wake()
        val parent = r.runtime.read { liveRuns() }.single()
        assertEquals("wf-parent", parent.masterOid)

        val outcome = r.runtime.write { submit(parent.instanceId, "ask", UserAction("submit")) }
        assertEquals(SubmitOutcome.Accepted, outcome)

        val live = r.runtime.read { liveRuns() }
        assertEquals(listOf("wf-child"), live.map { it.masterOid })
        assertEquals("RS-1 / occurrence 1", live.single().scheduleLabel)
    }

    @Test
    fun theWakeTimerArmsAtTheNextFireTime() = runBlocking {
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        val rs = r.enable(item("wf-parent", "Parent"))
        val next = r.gateway.runtimes().single { it.id == rs.id }.nextFireAt
        assertEquals(clock.nowMs() + MINUTE, next)
        assertEquals(next, r.runtime.nextArmAtForTest())
    }

    @Test
    fun toleranceComesFromSettings() = runBlocking {
        settings.setLateToleranceMinutes(5)
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        val rs = r.enable(item("wf-parent", "Parent"))
        clock.advance(MINUTE + 6 * MINUTE) // the first slot is 6 minutes late
        r.runtime.wake()

        assertEquals(emptyList<Any>(), r.runtime.read { liveRuns() })
        val view = r.gateway.runtimes().single { it.id == rs.id }
        assertTrue("a 6-min-late slot is missed under a 5-min tolerance: $view", view.needsAttention.missedWindow)
    }

    @Test
    fun aFailingCatchupDoesNotSpin() = runBlocking {
        val r = rig()
        // An active Runtime carrying out a catch-up whose recurrence cannot be read: every tick fails
        // on it, and nextWakeAt stays at now.
        r.runtime.scheduleWrite { now ->
            insertRuntime(RuntimeScheduleRow(
                id = UUID.randomUUID().toString(), masterScheduleId = null, runtimeNumber = 1, label = "RS-1", name = "Broken",
                recurrence = JsonObject(mapOf("type" to JsonPrimitive("bogus"))), timeZone = zone.id, masterRevision = 1,
                status = RuntimeScheduleStatus.ACTIVE, nextFireAt = null, missedFrom = now - HOUR, missedTo = now,
                catchupMode = "all", catchupCursor = now - HOUR, catchupTo = now, enabledAt = now - 2 * HOUR,
                pausedAt = null, endedAt = null, removedAt = null,
            ))
        }
        val start = r.runtime.tickCountForTest()
        assertNotNull("a due scheduler wake is armed", r.runtime.nextArmAtForTest())
        delay(3_500)
        val ticks = r.runtime.tickCountForTest() - start
        // Backoff 1 s, 2 s, 4 s ...: retried, but a few times, not thousands.
        assertTrue("retried after the backoff: $ticks", ticks >= 1)
        assertTrue("does not spin: $ticks ticks in 3.5 s", ticks <= 3)
    }

    /** M7: during the backoff the reported scheduler wake keeps its due instant, so the alarm plan does not move on every settle. */
    @Test
    fun aDueSchedulerWakeKeepsItsReportedInstantDuringTheBackoff() = runBlocking {
        val r = rig()
        r.runtime.scheduleWrite { now ->
            insertRuntime(RuntimeScheduleRow(
                id = UUID.randomUUID().toString(), masterScheduleId = null, runtimeNumber = 1, label = "RS-1", name = "Broken",
                recurrence = JsonObject(mapOf("type" to JsonPrimitive("bogus"))), timeZone = zone.id, masterRevision = 1,
                status = RuntimeScheduleStatus.ACTIVE, nextFireAt = null, missedFrom = now - HOUR, missedTo = now,
                catchupMode = "all", catchupCursor = now - HOUR, catchupTo = now, enabledAt = now - 2 * HOUR,
                pausedAt = null, endedAt = null, removedAt = null,
            ))
        }
        val first = r.runtime.wakes.value!!.schedulerAt
        assertNotNull("a due scheduler wake is reported", first)
        r.runtime.write { } // another settle, no progress, the clock unchanged
        assertEquals("held while still in the future", first, r.runtime.wakes.value!!.schedulerAt)
        clock.advance(first!! - clock.nowMs() + 1) // the held instant has passed
        r.runtime.wake()
        val next = r.runtime.wakes.value!!.schedulerAt
        assertTrue("a new instant once the held one passed: $first -> $next", next != null && next > first)
    }

    /** Important 1 (final review): a zone change runs the tick at once, through the receiver the app registers. */
    @Test
    fun aZoneChangeBroadcastMovesADailyScheduleAtOnce() = runBlocking {
        val from = ZoneId.of("America/New_York")
        val to = ZoneId.of("America/Chicago")
        phoneZone.set(from)
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        val daily = Recurrence.Daily(
            every = 1, weekdaysOnly = false, times = listOf(LocalTime.of(7, 0)),
            range = CalendarRange(LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMs()), from).toLocalDate(), RangeEnd.NoEnd),
        )
        val master = r.gateway.saveMaster(null, ScheduleDefinition("Daily 07:00", null, daily, listOf(item("wf-parent", "Parent"))), null)
        val rs = r.gateway.enable(master.id)
        val oldNext = r.gateway.runtimes().single { it.id == rs.id }.nextFireAt!!
        assertEquals(oldNext, r.runtime.nextArmAtForTest())
        val ticks = r.runtime.tickCountForTest()

        phoneZone.set(to) // the phone flew west; nothing else happens on this test clock
        ClockChangeReceiver(CoroutineScope(Dispatchers.IO)) { r.runtime }.onReceive(ctx, Intent(Intent.ACTION_TIMEZONE_CHANGED))

        withTimeout(10_000) {
            while (r.runtime.scheduleRead { events(rs.id, 10) }.none { it.action == "time_zone_changed" }) delay(50)
        }
        assertTrue("the receiver ran a tick", r.runtime.tickCountForTest() > ticks)
        val row = r.runtime.scheduleRead { runtime(rs.id) }!!
        assertEquals(to.id, row.timeZone)
        // 07:00 Chicago is an hour after 07:00 New York: still 07:00 local, and the timer moved with it.
        assertEquals(oldNext + HOUR, row.nextFireAt)
        withTimeout(5_000) { while (r.runtime.nextArmAtForTest() != oldNext + HOUR) delay(50) }
    }

    @Test
    fun aClockSetBroadcastWakesTheScheduler() = runBlocking {
        val r = rig()
        r.addWorkflow("wf-parent", "Parent")
        r.enable(item("wf-parent", "Parent"))
        clock.advance(MINUTE) // the wall clock was set past the slot; the monotonic timer knows nothing of it
        ClockChangeReceiver(CoroutineScope(Dispatchers.IO)) { r.runtime }.onReceive(ctx, Intent(Intent.ACTION_TIME_CHANGED))
        withTimeout(10_000) { while (r.runtime.read { liveRuns() }.isEmpty()) delay(50) }
        assertEquals("RS-1 / occurrence 1", r.runtime.read { liveRuns() }.single().scheduleLabel)
    }

    @Test
    fun anUnrelatedBroadcastDoesNotWake() = runBlocking {
        val r = rig()
        r.runtime.wake() // past the startup reload
        val ticks = r.runtime.tickCountForTest()
        ClockChangeReceiver(CoroutineScope(Dispatchers.IO)) { r.runtime }.onReceive(ctx, Intent(Intent.ACTION_SCREEN_ON))
        delay(300)
        assertEquals(ticks, r.runtime.tickCountForTest())
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
