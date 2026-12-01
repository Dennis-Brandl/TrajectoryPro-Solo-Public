package com.trajectorypro.solo.runtime

import android.content.Context
import android.util.Log
import com.trajectorypro.solo.background.WakeTargets
import com.trajectorypro.solo.data.RoomEngineStore
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.data.open
import com.trajectorypro.solo.data.schedule.RoomScheduleStore
import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.NoSignatureVerifier
import com.trajectorypro.solo.engine.core.SignatureVerifier
import com.trajectorypro.solo.engine.core.SystemClock
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.schedule.EngineScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ZoneProvider
import com.trajectorypro.solo.scheduling.store.ScheduleTx
import com.trajectorypro.solo.scheduling.tick.OnceLog
import com.trajectorypro.solo.scheduling.tick.ScheduleTick
import com.trajectorypro.solo.scheduling.tick.TickContext
import com.trajectorypro.solo.scheduling.tick.TickResult
import com.trajectorypro.solo.script.android.ScriptRunners
import com.trajectorypro.solo.settings.SettingsStore
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's single [MissionEngine] owner (CONFORMANCE.md §6 "What a host must do").
 *
 * Threading: every engine WRITE runs on one dedicated engine thread ([write], the wake timer, the
 * startup reload, the sweep), so units of work never race each other and never run on the main
 * thread. [read] runs on [Dispatchers.IO] against the store's WAL reader and must not write.
 *
 * After every write and every wake the runtime pumps the engine until quiet, runs the schedule tick,
 * runs the retention sweep when 30 s have passed since the last one, re-arms the in-process wake
 * timer and emits [changes]. [MissionEngine.onWake] only POSTS a re-arm to the engine thread (it
 * fires inside engine calls; re-arming inline would re-enter the engine). The timer is a coroutine
 * `delay` (monotonic: it stops in deep sleep and ignores clock and zone changes), so the host also calls
 * [wakeFor] on foreground and on clock / zone broadcasts. Alarms for a dead process are set by
 * `BackgroundCoordinator` from [wakes]; on construction the runtime reloads what the last process left (pump, tick, sweep, arm).
 *
 * Scheduling (Plan 6, S6): the runtime owns a [RoomScheduleStore] on its database and ONE
 * [ScheduleTick] for its lifetime (its log-once memory and lost-scan clock live there). [settle] runs
 * the tick after the pump and pumps again while the tick created runs (at most [MAX_TICK_ROUNDS]
 * rounds), so a chain starts in the same settle in which its parent ended. The wake timer arms at
 * the earlier of [MissionEngine.nextWakeAt] and [ScheduleTick.nextWakeAt]. A scheduler wake that is
 * already due (a catch-up or held chain that keeps failing) waits at least [MIN_SCHEDULER_WAKE_MS],
 * doubling up to [MAX_SCHEDULER_WAKE_MS] while the tick makes no progress, so it cannot spin the
 * engine thread. The late tolerance comes from [lateToleranceMinutes] (Settings), cached in an
 * [AtomicLong] by a collector; the startup reload waits for its first value (at most
 * [TOLERANCE_WAIT_MS]), and every write, wake and schedule unit waits for that reload. Schedule
 * units ([scheduleWrite]) run on the engine thread, one store transaction each; [scheduleRead] on IO.
 *
 * The engine thread is never interrupted ([MissionEngine] swallows `InterruptedException` while
 * starting queued work): [close] cancels the timer, lets the running unit finish (up to 10 s), then
 * closes the script runner and the database.
 *
 * [signatures] answers the engine's e-signature checks (the app passes its device-lock holder). [scripts] makes the
 * script runner; when it throws, the runtime still starts with an [UnavailableScriptRunner] (design call P11) and
 * keeps the reason in [scriptsUnavailable]. [zone] is the phone's zone for the scheduler (S2).
 */
class EngineRuntime(
    context: Context,
    private val clock: EngineClock = SystemClock,
    dbName: String? = "solo.db",
    signatures: SignatureVerifier = NoSignatureVerifier,
    scripts: () -> ScriptRunner = { ScriptRunners.create(context) },
    lateToleranceMinutes: Flow<Int> = flowOf(SettingsStore.DEFAULT_LATE_TOLERANCE_MINUTES),
    private val zone: ZoneProvider = ZoneProvider { ZoneId.systemDefault() },
) : AutoCloseable {
    @Volatile private var engineThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "solo-engine").also { engineThread = it }
    }
    private val engineDispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(
        SupervisorJob() + engineDispatcher + CoroutineExceptionHandler { _, e -> Log.e(TAG, "engine task failed", e) },
    )

    internal val database: SoloDatabase = SoloDatabase.open(context, dbName)
    private val db get() = database
    private val runner: ScriptRunner = try {
        scripts()
    } catch (e: Exception) {
        unavailable(e)
    } catch (e: LinkageError) { // a native library that cannot load
        unavailable(e)
    }

    /** Why scripts cannot run on this device (the runner could not be created), else null. */
    val scriptsUnavailable: String? = (runner as? UnavailableScriptRunner)?.reason

    private val engine = MissionEngine(
        RoomEngineStore(db), clock, runner,
        zone = ZoneId.systemDefault(),
        signatures = signatures,
    )

    /** The schedule store (S4: its transactions and the engine's join each other on this database). */
    private val scheduleStore = RoomScheduleStore(db)
    private val scheduleEngine = EngineScheduleEngine(engine)
    private val lateToleranceMs = AtomicLong(SettingsStore.DEFAULT_LATE_TOLERANCE_MINUTES * MINUTE_MS)
    private val tick = ScheduleTick(
        TickContext(
            scheduleStore, scheduleEngine, zone,
            lateTolerance = { lateToleranceMs.get() },
            log = OnceLog { Log.w(TAG, it) },
        ),
    )
    private val toleranceRead = CompletableDeferred<Unit>()
    /** Completes after the startup reload's settle; writes, wakes and schedule units wait for it. */
    private val ready = CompletableDeferred<Unit>()

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits after every [write] and every wake-driven pump (screens re-read on it). */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _wakes = MutableStateFlow<WakeTargets?>(null)

    /**
     * The instants the engine and the scheduler next want a wake, set on every re-arm, also when the
     * in-process timer is not armed. [WakeTargets.engineAt] is the raw [MissionEngine.nextWakeAt]. Null until the
     * startup reload's first arm (I3), so nobody mistakes "not known yet" for "nothing to wake for".
     */
    val wakes: StateFlow<WakeTargets?> = _wakes.asStateFlow()

    // Engine-thread state.
    private var timer: Job? = null
    private var lastSweepAt: Long? = null
    private var lastFiredAt: Long? = null
    /** The wait for a scheduler wake that is already due (S6 backoff). */
    private var schedulerBackoffMs = MIN_SCHEDULER_WAKE_MS
    private var settles = 0L
    private var lastTickProgress = true
    private var backoffDoubledAt = -1L
    /** The last [schedulerWait] was for a wake already due (the backoff case). */
    private var schedulerDue = false
    /** M7: the due instant [wakes] reports during the backoff, held while it is still in the future. */
    private var heldDueAt: Long? = null
    /** The last settle stopped after [MAX_TICK_ROUNDS] rounds with runs still being created. */
    private var tickBacklog = false
    @Volatile private var armedAt: Long? = null
    @Volatile private var tickCount = 0

    private val closed = AtomicBoolean(false)

    init {
        engine.onWake = { scope.launch { arm() } }
        scope.launch(Dispatchers.IO) {
            try {
                lateToleranceMinutes.collect { m ->
                    lateToleranceMs.set(m * MINUTE_MS)
                    toleranceRead.complete(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "late tolerance setting unreadable; using ${lateToleranceMs.get() / MINUTE_MS} min", e)
            } finally {
                toleranceRead.complete(Unit)
            }
        }
        scope.launch {
            try {
                val started = System.nanoTime()
                if (withTimeoutOrNull(TOLERANCE_WAIT_MS) { toleranceRead.await() } == null) {
                    Log.w(TAG, "late tolerance not read in $TOLERANCE_WAIT_MS ms; using ${lateToleranceMs.get() / MINUTE_MS} min")
                }
                settle()
                Log.i(TAG, "startup reload: pumped, ticked, swept and armed in ${(System.nanoTime() - started) / 1_000_000} ms (db=$dbName)")
            } finally {
                ready.complete(Unit)
            }
        }
    }

    /**
     * Run [block] on the engine thread, then pump until quiet, tick, maybe sweep, re-arm the wake
     * timer and emit [changes]. Safe to call from the main thread (it suspends, never blocks).
     */
    suspend fun <T> write(block: MissionEngine.() -> T): T {
        check(!closed.get()) { "EngineRuntime is closed" }
        return withContext(engineDispatcher) {
            ready.await()
            try { engine.block() } finally { settle() } // settle never throws: the block's result or exception wins
        }
    }

    /** Run a read-only [block] on [Dispatchers.IO] (no pump). Never call a writing engine method here. */
    suspend fun <T> read(block: MissionEngine.() -> T): T {
        check(!closed.get()) { "EngineRuntime is closed" }
        return withContext(Dispatchers.IO) { engine.block() }
    }

    /**
     * One schedule unit (S4) on the engine thread: [block] runs inside one schedule store transaction,
     * which engine writes inside it join, given the clock's now; then the runtime settles as after [write].
     */
    suspend fun <T> scheduleWrite(block: ScheduleTx.(now: Long) -> T): T {
        check(!closed.get()) { "EngineRuntime is closed" }
        return withContext(engineDispatcher) {
            ready.await()
            try { scheduleStore.transaction { block(clock.nowMs()) } } finally { settle() }
        }
    }

    /** A read-only schedule [block] on [Dispatchers.IO] (committed rows), given the clock's now. Never write here. */
    suspend fun <T> scheduleRead(block: ScheduleTx.(now: Long) -> T): T {
        check(!closed.get()) { "EngineRuntime is closed" }
        return withContext(Dispatchers.IO) { scheduleStore.read { block(clock.nowMs()) } }
    }

    /** The phone's zone the scheduler uses (S2). */
    fun zone(): ZoneId = zone.zone()

    /** Run what is due now (engine work and the schedule tick), then settle: what the wake timer does, on demand. */
    suspend fun wake() {
        check(!closed.get()) { "EngineRuntime is closed" }
        withContext(engineDispatcher) {
            ready.await()
            guarded("runDue") { engine.runDue() }
            settle()
        }
    }

    /**
     * [wake] for a host signal ([reason]: the app came to the foreground, the clock was set, the zone
     * changed). The wake timer is a coroutine `delay` on the monotonic clock: it stops in deep sleep and
     * ignores wall-clock and zone changes, so the host calls this to settle against the real now. Waits
     * for the startup reload like every unit; logs instead of throwing; a no-op once closed.
     */
    suspend fun wakeFor(reason: String) {
        if (closed.get()) return
        try {
            wake()
            Log.i(TAG, "woke for $reason")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "wake for $reason failed", e)
        }
    }

    /** The instant the wake timer is armed for, or null when it is not armed. */
    internal fun nextArmAtForTest(): Long? = armedAt

    /** How many schedule ticks have run since construction. */
    internal fun tickCountForTest(): Int = tickCount

    /**
     * Engine thread: pump, tick (pumping again while the tick created runs, S6), sweep at most every
     * [SWEEP_INTERVAL_MS], re-arm, notify. Never throws: each step is isolated, and the re-arm and the
     * emit always run, so one failure can neither disarm the wake timer nor replace a write's outcome.
     */
    private fun settle() {
        try {
            guarded("pumpUntilQuiet") { engine.pumpUntilQuiet() }
            runTicks()
            guarded("sweepFinished") {
                val now = clock.nowMs()
                val last = lastSweepAt
                if (last == null || now - last >= SWEEP_INTERVAL_MS) {
                    lastSweepAt = now
                    val deleted = engine.sweepFinished()
                    if (last == null || deleted > 0) Log.i(TAG, "retention sweep deleted $deleted finished run(s)")
                }
            }
        } finally {
            guarded("arm") { arm() }
            _changes.tryEmit(Unit)
        }
    }

    /** Engine thread: tick, and pump after each round that created runs, at most [MAX_TICK_ROUNDS] rounds. A throw is logged. */
    private fun runTicks() {
        var progress = false
        tickBacklog = false
        for (round in 1..MAX_TICK_ROUNDS) {
            val before = scheduleEngine.created
            val result = try {
                tick.run(clock.nowMs())
            } catch (e: Exception) {
                Log.e(TAG, "schedule tick failed", e)
                null
            } finally {
                tickCount++
            }
            if (result != null && result.anyWork()) progress = true
            if (scheduleEngine.created == before) break
            progress = true
            guarded("pumpUntilQuiet") { engine.pumpUntilQuiet() }
            // Runs may have ended in that last pump with no tick left to see them: tick again soon.
            if (round == MAX_TICK_ROUNDS) tickBacklog = true
        }
        settles++
        lastTickProgress = progress
        if (progress) schedulerBackoffMs = MIN_SCHEDULER_WAKE_MS
    }

    /**
     * Engine thread: how long until the scheduler wants a tick, or null for never. A wake already due
     * (a catch-up, a waiting start request, a backlog, an instant in the past) waits the backoff,
     * which doubles once per tick that made no progress and resets on progress.
     */
    private fun schedulerWait(now: Long): Long? {
        val at = try {
            tick.nextWakeAt(now)
        } catch (e: Exception) {
            Log.e(TAG, "schedule nextWakeAt failed", e)
            null
        }
        val due = tickBacklog || (at != null && at <= now)
        schedulerDue = due
        if (!due) return at?.let { it - now }
        val wait = schedulerBackoffMs
        if (!lastTickProgress && backoffDoubledAt != settles) {
            backoffDoubledAt = settles
            schedulerBackoffMs = (schedulerBackoffMs * 2).coerceAtMost(MAX_SCHEDULER_WAKE_MS)
        }
        return wait
    }

    private fun TickResult.anyWork() = chains + catchup + fired + lost + finished + recorded + zoneChanges > 0

    private fun unavailable(e: Throwable): ScriptRunner {
        Log.e(TAG, "no script runner: scripts will fail as step errors", e)
        return UnavailableScriptRunner(e.message ?: e::class.java.simpleName)
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { Log.e(TAG, "$what failed", e) }
    }

    /** Engine thread: (re)arm the in-process wake timer at the earlier of the engine's and the scheduler's next wake. */
    private fun arm() {
        if (closed.get()) return
        timer?.cancel()
        timer = null
        armedAt = null
        val now = clock.nowMs()
        val engineAt = engine.nextWakeAt()
        // A wake that already fired for this instant and is still pending (e.g. its lock was busy) backs off.
        val engineWait = engineAt?.let { (it - now).coerceAtLeast(if (it == lastFiredAt) RETRY_BACKOFF_MS else 0L) }
        val schedulerWait = schedulerWait(now) // mutates the backoff: once per arm
        val schedulerAt = schedulerWait?.let { now + it }
        // M7: a due wake reports the instant it first got while that is in the future, so the background alarm does not
        // move on every settle during the backoff; the in-process timer below still waits the backoff.
        val reportedSchedulerAt = if (schedulerDue && schedulerAt != null) {
            heldDueAt?.takeIf { it > now } ?: schedulerAt.also { heldDueAt = it }
        } else {
            heldDueAt = null
            schedulerAt
        }
        _wakes.value = WakeTargets(engineAt, reportedSchedulerAt)
        val wait = listOfNotNull(engineWait, schedulerWait).minOrNull() ?: return
        val forEngine = engineWait != null && engineWait <= wait
        armedAt = now + wait
        timer = scope.launch {
            delay(wait)
            timer = null
            armedAt = null
            if (forEngine) lastFiredAt = engineAt
            guarded("runDue") { engine.runDue() }
            settle()
        }
    }

    override fun close() {
        check(Thread.currentThread() !== engineThread) { "close() from the engine thread would wait on itself" }
        if (!closed.compareAndSet(false, true)) return
        engine.onWake = null
        scope.cancel() // cancels the timer, the settings collector and pending posted re-arms; never interrupts the thread
        executor.shutdown()
        if (!executor.awaitTermination(CLOSE_WAIT_S, TimeUnit.SECONDS)) {
            Log.w(TAG, "engine unit still running after $CLOSE_WAIT_S s; closing anyway")
        }
        try { (runner as? AutoCloseable)?.close() } catch (e: Exception) { Log.w(TAG, "script runner close failed", e) }
        db.close()
    }

    private companion object {
        const val TAG = "SoloRuntime"
        const val SWEEP_INTERVAL_MS = 30_000L
        const val RETRY_BACKOFF_MS = 1_000L
        const val CLOSE_WAIT_S = 10L
        const val MINUTE_MS = 60_000L
        const val MAX_TICK_ROUNDS = 3
        const val MIN_SCHEDULER_WAKE_MS = 1_000L
        const val MAX_SCHEDULER_WAKE_MS = 60_000L
        const val TOLERANCE_WAIT_MS = 2_000L
    }
}
