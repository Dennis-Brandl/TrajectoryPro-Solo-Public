package com.trajectorypro.solo

import android.app.Application
import android.util.Log
import com.trajectorypro.solo.data.library.RoomLibraryStore
import androidx.fragment.app.FragmentActivity
import com.trajectorypro.solo.library.AndroidBlobStore
import com.trajectorypro.solo.library.LibraryRepository
import com.trajectorypro.solo.run.DraftStore
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.sweepDrafts
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.library.store.LibraryStore
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.trajectorypro.solo.background.BackgroundPolicy
import com.trajectorypro.solo.background.AndroidNotices
import com.trajectorypro.solo.background.AndroidServiceControl
import com.trajectorypro.solo.background.AndroidWakeAlarms
import com.trajectorypro.solo.background.BackgroundCoordinator
import com.trajectorypro.solo.background.Notices
import com.trajectorypro.solo.background.WakeAlarms
import com.trajectorypro.solo.background.ExactAlarmState
import com.trajectorypro.solo.background.ServiceControl
import com.trajectorypro.solo.runtime.ClockChangeReceiver
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.schedule.LibraryScheduleCatalog
import com.trajectorypro.solo.schedule.RuntimeScheduleGateway
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.signature.DeviceSignatures
import com.trajectorypro.solo.signature.SignaturePrompt
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

/**
 * Process entry point: owns the one process-wide [EngineRuntime] and starts the [BackgroundCoordinator] over it
 * (service, alarm and notifications after every change, Plan 7).
 */
class SoloApplication : Application() {
    /** The one e-signature holder (design call P8): the prompt fills it, the engine's verifier reads it. */
    val signatures: DeviceSignatures by lazy { DeviceSignatures() }

    /** The activity a signature prompt shows over; [MainActivity] sets it while it is alive. */
    @Volatile private var signingActivity: WeakReference<FragmentActivity>? = null

    fun attachSigningActivity(activity: FragmentActivity) { signingActivity = WeakReference(activity) }
    fun detachSigningActivity(activity: FragmentActivity) {
        if (signingActivity?.get() === activity) signingActivity = null
    }

    /** The run screen's signature flow over the device screen lock (P7, P8). */
    val signaturePrompt: SignaturePrompt by lazy {
        SignaturePrompt({ signingActivity?.get() }, settings, signatures, this)
    }

    /**
     * Created on first use; its startup reload (pump, sweep, arm) runs on the engine thread. A script runner that
     * cannot be created does not stop it (it runs without scripts, [EngineRuntime.scriptsUnavailable]).
     */
    val runtime: EngineRuntime get() = runtimeForTest ?: realRuntime

    /**
     * Test seam: when set, [runtime] returns it and the real runtime is not created. The [runs], [schedules] and
     * [library] lazies capture whichever runtime is current on first access.
     */
    @VisibleForTesting
    @Volatile internal var runtimeForTest: EngineRuntime? = null

    private val realRuntime: EngineRuntime by lazy {
        EngineRuntime(
            this, signatures = signatures,
            lateToleranceMinutes = combine(
                settings.settings.map { it.lateToleranceMinutes }, exactAlarms.allowed, BackgroundPolicy::lateToleranceMinutes,
            ),
        )
    }

    /** The one way to [com.trajectorypro.solo.background.RunService] (shared by the receivers and the coordinator). */
    val services: ServiceControl get() = servicesForTest ?: realServices

    /** Test seam: when set, [services] returns it. */
    @VisibleForTesting
    @Volatile internal var servicesForTest: ServiceControl? = null

    private val realServices: ServiceControl by lazy { AndroidServiceControl(this) }

    /** [services] read on every call, so the coordinator follows [servicesForTest] too. */
    private val currentServices = object : ServiceControl {
        override fun keep(runningText: String): Boolean = services.keep(runningText)
        override fun wake(reason: String): Boolean = services.wake(reason)
        override fun stop(): Boolean = services.stop()
        override val running: StateFlow<Boolean> get() = services.running
    }

    /** The coordinator [onCreate] started, once the runtime exists. */
    @Volatile private var coordinator: BackgroundCoordinator? = null

    /** Test seam: when set, [awaitBackgroundApplied] waits on it instead. */
    @VisibleForTesting
    @Volatile internal var coordinatorForTest: BackgroundCoordinator? = null

    /**
     * I2: after a wake, wait (at most the coordinator's timeout) until a coordinator pass armed the alarm for the
     * runtime's current targets, so a wake path never lets go before the next alarm is set. Skips when no coordinator
     * runs for [runtime] or nothing is armed yet.
     */
    suspend fun awaitBackgroundApplied() {
        val c = coordinatorForTest ?: coordinator ?: return
        val rt = runtime
        if (!c.isFor(rt)) return
        val target = rt.wakes.value ?: return
        if (!c.awaitApplied(target)) Log.w("SoloApp", "no alarm applied for $target in time")
    }

    /** The one wake alarm (B4). One instance per process: it skips a plan equal to the last one it set. */
    val alarms: WakeAlarms by lazy { AndroidWakeAlarms(this) }

    /** Step and attention notifications (B7). One instance per process: it remembers what it posted. */
    val notices: Notices by lazy { AndroidNotices(this) }

    /** Whether the app is on screen: [MainActivity] sets it in `onStart` / `onStop`. A step waiting while visible is seen (B7). */
    val visible = MutableStateFlow(false)

    /** Whether exact alarms are allowed; the tolerance follows it ([ExactAlarmState.refresh] on start and on grant changes). */
    val exactAlarms: ExactAlarmState by lazy { ExactAlarmState(this) }

    /** The screens' only way to the engine (design call P2). */
    val runs: RunGateway by lazy { RuntimeRunGateway(runtime) }

    /** Encrypted step drafts (design call P9). */
    val drafts: DraftStore by lazy { DraftStore(this) }

    /** Settings (design call P10). */
    val settings: SettingsStore by lazy { SettingsStore(this) }

    /**
     * Created on first use. Constructing it starts the orphan-blob sweep on IO; plan, commit and
     * delete wait for it, so no import can race it.
     */
    val library: LibraryRepository by lazy {
        LibraryRepository(this, runtime, libraryStore, AndroidBlobStore(this))
    }

    private val libraryStore: LibraryStore by lazy { RoomLibraryStore(runtime.database) }

    /** The schedule screens' only way to the scheduler (Plan 6). Its actor is the Settings signer name, or "You" (S3). */
    val schedules: ScheduleGateway by lazy {
        RuntimeScheduleGateway(runtime, LibraryScheduleCatalog(libraryStore)) {
            RuntimeScheduleGateway.actorNamed(settings.settings.first().signerName)
        }
    }

    /** Process-lifetime work off the main thread (scheduler wakes, the background coordinator). */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Run the scheduler now ([EngineRuntime.wakeFor]): [MainActivity] calls it when the app comes to the
     * foreground, [ClockChangeReceiver] when the clock is set or the zone changes. Never blocks the caller.
     */
    fun wakeScheduler(reason: String) {
        appScope.launch {
            val rt = try { runtime } catch (e: Exception) { Log.e("SoloApp", "engine start failed", e); return@launch }
            rt.wakeFor(reason)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // A clock or zone change while the process lives runs the scheduler at once (S2); a dead process is woken by
        // the coordinator's alarm (B4).
        ContextCompat.registerReceiver(
            this, ClockChangeReceiver(appScope) { runtime }, ClockChangeReceiver.filter(), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // First touch of the engine (Room open, script runner, reload of the runs the last process left) and of the
        // library (blob sweep) happens off the main thread; screens reach them only through suspend calls on IO.
        // Once the engine exists, the coordinator applies the background policy after every change (Plan 7).
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { runtime }.onFailure { Log.e("SoloApp", "engine start failed", it) }.onSuccess { rt ->
                runCatching {
                    BackgroundCoordinator(rt, runs, schedules, alarms, currentServices, notices, exactAlarms.allowed, visible)
                        .also { coordinator = it }
                        .start(appScope)
                }.onFailure { Log.e("SoloApp", "background coordinator start failed", it) }
            }
            runCatching { library }.onFailure { Log.e("SoloApp", "library start failed", it) }
        }
        // Drafts of steps that no longer wait for a user are deleted at start and on every change (P9).
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runs.changes.onStart { emit(Unit) }.conflate().collect {
                    try {
                        sweepDrafts(runs, drafts)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("SoloApp", "draft sweep failed", e)
                    }
                    delay(SWEEP_THROTTLE_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SoloApp", "draft sweep feed failed", e)
            }
        }
    }

    private companion object {
        const val SWEEP_THROTTLE_MS = 2_000L
    }
}
