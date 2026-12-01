package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.AlarmPlan
import com.trajectorypro.solo.background.BackgroundCoordinator
import com.trajectorypro.solo.background.NoticeDiff
import com.trajectorypro.solo.background.Notices
import com.trajectorypro.solo.background.ServiceControl
import com.trajectorypro.solo.background.WakeAlarms
import com.trajectorypro.solo.data.library.RoomLibraryStore
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.run.RuntimeRunGateway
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
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The background policy applied after every runtime change (Plan 7 Task 7, B3, B4, B7), on a real runtime. */
@RunWith(AndroidJUnit4::class)
class BackgroundCoordinatorTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "coordinator-${UUID.randomUUID()}.db"
    private val runtimes = mutableListOf<EngineRuntime>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class RecordingAlarms : WakeAlarms {
        val plans = CopyOnWriteArrayList<AlarmPlan?>()
        override fun set(plan: AlarmPlan?) { plans += plan }
    }

    /**
     * [keepResult]: what keep returns; [keepThrows]: keep throws instead. An accepted keep turns [running] true after
     * [runningDelayMs] (the real `RUNNING` turns true only in `RunService.onCreate`, after the start call returned).
     * [runningAnyway]: the service is in the foreground whatever keep returns (a refused re-start of a running one).
     */
    private class RecordingServices(
        @Volatile var keepResult: Boolean = true,
        @Volatile var keepThrows: Boolean = false,
        @Volatile var runningDelayMs: Long = 0,
        @Volatile var runningAnyway: Boolean = false,
        @Volatile var stopResult: Boolean = true,
    ) : ServiceControl {
        val kept = CopyOnWriteArrayList<String>()
        @Volatile var stops = 0
        override val running = MutableStateFlow(false)
        override fun keep(runningText: String): Boolean {
            kept += runningText
            if (runningAnyway) running.value = true
            if (keepThrows) throw IllegalStateException("keep failed")
            if (keepResult && !running.value) {
                if (runningDelayMs == 0L) running.value = true
                else Thread { Thread.sleep(runningDelayMs); if (stops == 0) running.value = true }.start()
            }
            return keepResult
        }
        override fun wake(reason: String): Boolean = keepResult
        override fun stop(): Boolean {
            stops++
            if (stopResult) running.value = false
            return stopResult
        }
    }

    private class RecordingNotices : Notices {
        val applied = CopyOnWriteArrayList<NoticeDiff>()
        override fun apply(diff: NoticeDiff) { applied += diff }
        override fun enabled(): Boolean = true
    }

    private val alarms = RecordingAlarms()
    private val services = RecordingServices()
    private val notices = RecordingNotices()

    private class Rig(
        val runtime: EngineRuntime,
        val gateway: RuntimeScheduleGateway,
        val library: RoomLibraryStore,
        val coordinator: BackgroundCoordinator,
    )

    /** I2: an alarm manager that takes [ms] per set, counting the sets that completed. */
    private class SlowAlarms(private val ms: Long) : WakeAlarms {
        val completed = java.util.concurrent.atomic.AtomicInteger()
        override fun set(plan: AlarmPlan?) { Thread.sleep(ms); completed.incrementAndGet() }
    }

    private fun rig(
        exactAllowed: StateFlow<Boolean> = MutableStateFlow(true),
        visible: StateFlow<Boolean> = MutableStateFlow(true),
        tolerance: Flow<Int> = flowOf(15),
        alarms: WakeAlarms = this.alarms,
    ): Rig {
        val rt = EngineRuntime(ctx, dbName = dbName, lateToleranceMinutes = tolerance).also { runtimes += it }
        val lib = RoomLibraryStore(rt.database)
        val gateway = RuntimeScheduleGateway(rt, LibraryScheduleCatalog(lib)) { ScheduleActor.User("Tester") }
        val coordinator = BackgroundCoordinator(rt, RuntimeRunGateway(rt), gateway, alarms, services, notices, exactAllowed, visible)
        coordinator.start(scope)
        return Rig(rt, gateway, lib, coordinator)
    }

    private val app get() = ctx.applicationContext as SoloApplication

    @After
    fun cleanup() {
        app.coordinatorForTest = null
        app.runtimeForTest = null
        scope.cancel()
        runtimes.forEach { runCatching { it.close() } }
        ctx.deleteDatabase(dbName)
    }

    private fun step(oid: String, type: String, extra: String = "") =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""
    private fun conn(from: String, to: String) = """{"from_step_id":"$from","to_step_id":"$to"}"""
    private fun spec(oid: String, vararg steps: String): JsonElement {
        val oids = steps.map { (Json.parseToJsonElement(it) as JsonObject)["oid"]!!.toString().trim('"') }
        return Json.parseToJsonElement(
            """{"local_id":"$oid","oid":"$oid","version":"1.0.0","state":"Effective","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${oids.zipWithNext { a, b -> conn(a, b) }.joinToString(",")}]}""",
        )
    }

    private fun gate(seconds: Int) =
        spec("wf-coord-gate-$seconds", step("s", "START"), step("g", "GATE", """"gate_config":{"mode":"timer","delay_seconds":$seconds}"""), step("e", "END"))

    private val uiSpec = spec("wf-coord-ui", step("s", "START"), step("ask", "USER_INTERACTION"), step("e", "END"))

    private suspend fun until(ms: Long = 5_000, what: String, check: () -> Boolean) {
        try {
            withTimeout(ms) { while (!check()) delay(25) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    @Test
    fun aTimerGateKeepsTheServiceUntilItEnds() = runBlocking {
        val r = rig()
        val id = r.runtime.write { createInstance(gate(2), emptyMap()) }
        until(what = "keep") { "1 workflow running" in services.kept }
        assertEquals(0, services.stops)
        until(ms = 8_000, what = "stop") { services.stops > 0 }
        assertEquals("completed", r.runtime.read { instance(id) }!!.status)
        assertFalse(services.running.value)
        delay(500) // the running flip and later changes start passes; kept is cleared, so no second stop
        assertEquals(1, services.stops)
    }

    /** Fix round 2 (B6): a service up only for a wake (an alarm, a boot) is not stopped; it stops itself. */
    @Test
    fun aServiceRunningForAWakeIsLeftAlone() = runBlocking {
        rig()
        delay(300)
        services.running.value = true // RunService.onCreate for an ACTION_WAKE
        delay(500)
        assertEquals(0, services.stops)
        assertTrue(services.kept.isEmpty())
    }

    /** I2: awaitApplied returns once a pass has set the alarm for the target. */
    @Test
    fun awaitAppliedWaitsUntilTheAlarmIsSet() = runBlocking {
        val slow = SlowAlarms(1_500)
        val r = rig(alarms = slow)
        until(what = "the startup pass") { slow.completed.get() >= 1 }
        delay(300)
        val before = slow.completed.get()
        r.runtime.write { createInstance(gate(60), emptyMap()) } // a new target; its pass takes 1.5 s
        val target = r.runtime.wakes.value!!
        assertTrue(r.coordinator.awaitApplied(target))
        assertTrue("the alarm was set before awaitApplied returned", slow.completed.get() > before)
    }

    /** I2: when no pass applies (a stalled coordinator: never started here), the wait times out instead of hanging. */
    @Test
    fun awaitAppliedTimesOut() = runBlocking {
        val rt = EngineRuntime(ctx, dbName = dbName).also { runtimes += it }
        val lib = RoomLibraryStore(rt.database)
        val gateway = RuntimeScheduleGateway(rt, LibraryScheduleCatalog(lib)) { ScheduleActor.User("Tester") }
        val stalled = BackgroundCoordinator(rt, RuntimeRunGateway(rt), gateway, alarms, services, notices, MutableStateFlow(true), MutableStateFlow(true))
        rt.wakeFor("ready")
        val started = System.nanoTime()
        assertFalse(stalled.awaitApplied(rt.wakes.value!!, timeoutMs = 300))
        assertTrue("returned within 2 s", System.nanoTime() - started < 2_000_000_000L)
    }

    /** I2: the goAsync wake path finishes only after the coordinator armed the next alarm. */
    @Test
    fun aReceiverWakeFinishesOnlyAfterTheAlarmIsSet() = runBlocking {
        val slow = SlowAlarms(1_500)
        val r = rig(alarms = slow)
        until(what = "the startup pass") { slow.completed.get() >= 1 }
        delay(300)
        app.runtimeForTest = r.runtime
        app.coordinatorForTest = r.coordinator
        val before = slow.completed.get()
        val finished = com.trajectorypro.solo.background.WakeRunner.finishedCountForTest()
        r.runtime.write { createInstance(gate(60), emptyMap()) } // its pass is setting the alarm for 1.5 s
        com.trajectorypro.solo.background.WakeRunner.wakeAsync(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {}
        }, app, "test")
        withTimeout(10_000) { while (com.trajectorypro.solo.background.WakeRunner.finishedCountForTest() <= finished) delay(10) }
        assertTrue("finished after the alarm was set", slow.completed.get() > before)
    }

    /** I2: a service wake stops only after the coordinator armed the next alarm. */
    @Test
    fun aServiceWakeStopsOnlyAfterTheAlarmIsSet() = runBlocking {
        val slow = SlowAlarms(1_500)
        val r = rig(alarms = slow)
        until(what = "the startup pass") { slow.completed.get() >= 1 }
        delay(300)
        app.runtimeForTest = r.runtime
        app.coordinatorForTest = r.coordinator
        val before = slow.completed.get()
        val destroyed = com.trajectorypro.solo.background.RunService.destroyedCountForTest()
        r.runtime.write { createInstance(gate(60), emptyMap()) }
        assertTrue(com.trajectorypro.solo.background.AndroidServiceControl(ctx).wake("test"))
        withTimeout(10_000) { while (com.trajectorypro.solo.background.RunService.destroyedCountForTest() <= destroyed) delay(10) }
        assertTrue("stopped after the alarm was set", slow.completed.get() > before)
    }

    /** I3: the coordinator does not cancel the stored alarm before the runtime's startup reload armed. */
    @Test
    fun noAlarmIsSetBeforeTheRuntimesFirstArm() = runBlocking {
        rig(tolerance = flow { delay(1_500); emit(15) }) // the reload waits for the tolerance
        delay(1_000)
        assertTrue("no alarm before the first arm: ${alarms.plans}", alarms.plans.isEmpty())
        until(what = "the pass after the reload") { alarms.plans.isNotEmpty() }
    }

    @Test
    fun aRefusedServiceStartArmsTheEngineWake() = runBlocking {
        services.keepResult = false
        val r = rig()
        r.runtime.write { createInstance(gate(60), emptyMap()) }
        until(what = "the engine wake armed") {
            val at = r.runtime.wakes.value?.engineAt
            at != null && alarms.plans.lastOrNull()?.at == at
        }
        assertEquals(0, services.stops) // the service never ran, so nothing to stop
    }

    @Test
    fun aStartStillOnItsWayIsStoppedWhenTheTimedWorkEnds() = runBlocking {
        services.runningDelayMs = 30_000 // RUNNING stays false for the whole run
        val r = rig()
        val id = r.runtime.write { createInstance(gate(1), emptyMap()) }
        until(what = "keep") { services.kept.isNotEmpty() }
        until(ms = 8_000, what = "stop") { services.stops > 0 }
        assertEquals("completed", r.runtime.read { instance(id) }!!.status)
        assertFalse(services.running.value)
    }

    @Test
    fun aRefusedReStartOfARunningServiceKeepsTheEngineWakeOutOfTheAlarm() = runBlocking {
        services.runningAnyway = true // already in the foreground; the re-start is refused in the background
        services.keepResult = false
        val r = rig()
        r.runtime.write { createInstance(gate(30), emptyMap()) } // under a minute: no backstop alarm (C1)
        until(what = "the engine wake") { r.runtime.wakes.value?.engineAt != null }
        until(what = "keep") { services.kept.isNotEmpty() }
        delay(500)
        val engineAt = r.runtime.wakes.value?.engineAt
        assertTrue("no alarm at the engine wake", alarms.plans.none { it?.at == engineAt })
        assertEquals(null, alarms.plans.last())
        assertEquals(0, services.stops)
    }

    /** T7: a refused stop leaves the service counted as kept, so the next pass asks again. */
    @Test
    fun aRefusedStopIsRetriedOnTheNextPass() = runBlocking {
        services.stopResult = false
        val r = rig()
        r.runtime.write { createInstance(gate(1), emptyMap()) }
        until(ms = 8_000, what = "the first stop") { services.stops >= 1 }
        services.stopResult = true
        val refused = services.stops // later passes may have asked again (and been refused) meanwhile
        r.runtime.wakeFor("next pass")
        until(what = "the retried stop") { services.stops > refused }
        delay(500)
        val accepted = services.stops
        r.runtime.wakeFor("one more pass")
        delay(500)
        assertEquals("no stop after one was accepted", accepted, services.stops)
    }

    /** M6: keep is called once, not on every pass, while the text and the service stay the same. */
    @Test
    fun keepIsNotRepeatedWhileNothingChanges() = runBlocking {
        val r = rig()
        r.runtime.write { createInstance(gate(30), emptyMap()) }
        until(what = "keep") { services.kept.isNotEmpty() }
        repeat(3) { r.runtime.wakeFor("pass $it"); delay(200) }
        assertEquals(listOf("1 workflow running"), services.kept.toList())
    }

    /** C1 backstop: a 30-minute timer arms an alarm at its end even while the service runs. */
    @Test
    fun aLongTimerArmsABackstopAlarmWhileTheServiceRuns() = runBlocking {
        val r = rig()
        r.runtime.write { createInstance(gate(30 * 60), emptyMap()) }
        until(what = "keep") { services.kept.isNotEmpty() && services.running.value }
        until(what = "the backstop alarm") {
            val at = r.runtime.wakes.value?.engineAt
            at != null && alarms.plans.lastOrNull()?.at == at
        }
        assertEquals(0, services.stops)
    }

    @Test
    fun aThrowingKeepStillSetsTheAlarm() = runBlocking {
        services.keepThrows = true
        val r = rig()
        r.runtime.write { createInstance(gate(60), emptyMap()) }
        until(what = "the engine wake armed") {
            val at = r.runtime.wakes.value?.engineAt
            at != null && alarms.plans.lastOrNull()?.at == at
        }
    }

    @Test
    fun aRunReachingAScreenInTheBackgroundPostsItsStep() = runBlocking {
        val r = rig(visible = MutableStateFlow(false))
        r.runtime.write { createInstance(uiSpec, emptyMap()) }
        until(what = "a post") { notices.applied.any { it.post.isNotEmpty() } }
        delay(500) // later passes must not post it again
        val posts = notices.applied.filter { it.post.isNotEmpty() }
        assertEquals(1, posts.size)
        assertEquals(1, posts.single().post.size)
    }

    @Test
    fun withoutExactAlarmsTheAlarmIsInexact() = runBlocking {
        val r = rig(exactAllowed = MutableStateFlow(false))
        r.library.transaction {
            insert(MasterRecord(
                id = 0, key = EntryKey("wf-coord-ui", "1.0.0", "Effective"), name = "Ask", libraryName = null, description = null,
                specJson = uiSpec.toString(), contentHash = "hash-coord", needsV2Reasons = emptyList(), warnings = emptyList(),
                importedAt = System.currentTimeMillis(), sourceName = null,
            ))
        }
        val zone = ZoneId.systemDefault()
        val every = Recurrence.Interval(
            every = 1, unit = IntervalUnit.MINUTES,
            startAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(System.currentTimeMillis() + 60_000), zone),
            range = RangeEnd.NoEnd,
        )
        val item = ScheduleItemInput(WorkflowRef("wf-coord-ui", "Ask", null), null, emptyMap(), emptyList())
        val master = r.gateway.saveMaster(null, ScheduleDefinition("Every minute", null, every, listOf(item)), null)
        r.gateway.enable(master.id)
        until(what = "a scheduler wake") { r.runtime.wakes.value?.schedulerAt != null }
        until(what = "the scheduler alarm") { alarms.plans.lastOrNull()?.at == r.runtime.wakes.value?.schedulerAt }
        val plan = alarms.plans.last()
        assertNotNull(plan)
        assertFalse(plan!!.exact)
        assertTrue(plan.at > System.currentTimeMillis() - 1_000)
    }
}
