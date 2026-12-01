package com.trajectorypro.solo.background

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.trajectorypro.solo.R
import com.trajectorypro.solo.SoloApplication
import com.trajectorypro.solo.shell.Routes
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The `specialUse` foreground service (design call B1) that keeps timed work running while the phone sleeps. It
 * shows the ongoing notification at once, holds the `Solo:timed` partial wake lock (B2: a foreground service alone
 * does not keep the CPU awake) and, for [ACTION_WAKE], wakes the runtime on IO (B6). A sticky restart with a null
 * intent counts as a wake for `restart`.
 *
 * The service owns its lifetime. It has two reasons to live: [keeping] ([ACTION_KEEP] sets it, [ACTION_STOP] clears
 * it) and [wakesInFlight] (the wakes still running). Every start command calls `startForeground` first, so no
 * command, a stop included, can leave the system waiting for it. After [ACTION_STOP] and after each wake finishes,
 * it stops itself when neither reason holds, with `stopSelfResult(lastStartId)` so a start still queued keeps it.
 * This state is only touched on the main thread (a wake's completion is posted back to it).
 */
class RunService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private val main = Handler(Looper.getMainLooper())
    private var keeping = false
    private var wakesInFlight = 0
    private var lastStartId = 0
    private var destroyed = false

    /** C1: while [keeping], re-acquire the wake lock well inside its timeout, so a long timer never loses it. */
    private val renew = object : Runnable {
        override fun run() {
            if (destroyed || !keeping) return
            acquireWakeLock()
            main.postDelayed(this, renewIntervalMs)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        AndroidNotices.ensureChannels(this)
        // At once, so a stop right after the start cannot leave the system waiting for startForeground (it kills the app then).
        if (!enterForeground()) return
        createdCount.incrementAndGet()
        RUNNING.value = true
    }

    /** [startForeground] with the current text; false (and the service stops itself) when Android refuses. */
    private fun enterForeground(): Boolean {
        try {
            val notification = ongoing(text)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            return true
        } catch (e: Exception) { // not allowed to run as a foreground service right now
            Log.e(TAG, "startForeground refused", e)
            stopSelf()
            return false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_WAKE
        val reason = if (intent == null) "restart" else intent.getStringExtra(EXTRA_REASON) ?: "service"
        intent?.getStringExtra(EXTRA_TEXT)?.let { text = it }
        if (action == ACTION_STOP) text = BackgroundPolicy.CHECKING_TEXT // what is left is a wake in flight, if anything
        lastStartId = startId
        if (!enterForeground()) {
            // M5: the receiver believed the service took this wake; run it anyway, best effort, as the receiver would.
            if (action == ACTION_WAKE) WakeRunner.wakeDetached(application as SoloApplication, reason)
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_STOP -> stopKeeping()
            ACTION_KEEP -> {
                val seq = intent?.getLongExtra(EXTRA_SEQ, Long.MAX_VALUE) ?: Long.MAX_VALUE
                if (seq <= stoppedSeq) {
                    stopIfIdle() // T7: a stop was asked after this keep was sent
                } else {
                    keeping = true
                    acquireWakeLock()
                    main.removeCallbacks(renew)
                    main.postDelayed(renew, renewIntervalMs)
                }
            }
            else -> {
                acquireWakeLock()
                wakesInFlight++
                val app = application as SoloApplication
                scope.launch {
                    try {
                        // I2: also waits until the coordinator armed the next alarm, so the lock is held until then.
                        WakeRunner.wakeAndAwait(app, reason, WAKE_BUDGET_MS)
                    } finally {
                        main.post { wakeFinished() }
                    }
                }
            }
        }
        return START_STICKY
    }

    /** Main thread: no longer keeping; stops once no wake is in flight. */
    private fun stopKeeping() {
        keeping = false
        main.removeCallbacks(renew)
        stopIfIdle()
    }

    private fun wakeFinished() {
        if (destroyed) return
        wakesInFlight--
        stopIfIdle()
    }

    /** Stops when nothing keeps it; a start command delivered after [lastStartId] makes this a no-op (it decides then). */
    private fun stopIfIdle() {
        if (!keeping && wakesInFlight == 0) stopSelfResult(lastStartId)
    }

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        destroyedCount.incrementAndGet()
        main.removeCallbacks(renew)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        RUNNING.value = false
        text = BackgroundPolicy.CHECKING_TEXT // M8: the next wake-only start does not show a stale workflow count
        scope.cancel()
        super.onDestroy()
    }

    /**
     * One non-reference-counted lock with the 10-minute timeout (B2), re-acquired on every keep or wake command and,
     * while keeping, every [renewIntervalMs] by [renew] (C1).
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        acquiredCount.incrementAndGet()
    }

    private fun ongoing(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, AndroidNotices.openIntent(this, Routes.RUNNING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, AndroidNotices.CH_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_solo)
            .setContentTitle("Mission Solo")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        const val ACTION_KEEP = "com.trajectorypro.solo.KEEP"
        const val ACTION_WAKE = "com.trajectorypro.solo.WAKE"
        const val ACTION_STOP = "com.trajectorypro.solo.STOP"
        const val EXTRA_TEXT = "text"
        const val EXTRA_REASON = "reason"
        const val EXTRA_SEQ = "seq"
        const val NOTIFICATION_ID = 1

        private const val TAG = "SoloService"
        private const val WAKE_LOCK_TAG = "Solo:timed"
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L

        /** A wake inside the service may take as long as the lock lasts; the coordinator wait is 5 s of it. */
        private const val WAKE_BUDGET_MS = WAKE_LOCK_TIMEOUT_MS

        /** The live service in this process, from `onCreate` to `onDestroy` (main thread writes). */
        @Volatile private var instance: RunService? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        private val keepSeq = AtomicLong()

        /** The last keep sequence a stop superseded: a keep command with a sequence up to it does not keep (T7). */
        @Volatile private var stoppedSeq = 0L

        /** The sequence for the next keep command. */
        internal fun nextKeepSeq(): Long = keepSeq.incrementAndGet()

        /** Every keep sent so far is superseded by the stop being asked now. */
        internal fun supersedeKeeps() { stoppedSeq = keepSeq.get() }

        /**
         * T7: deliver a stop straight to the live service (posted to the main thread: no longer keeping, stops once no
         * wake is in flight). False when no service is live in this process.
         */
        internal fun requestStop(): Boolean {
            val service = instance ?: return false
            mainHandler.post { if (!service.destroyed) service.stopKeeping() }
            return true
        }

        /** Set by the service in `onCreate` / `onDestroy`; [AndroidServiceControl.running] mirrors it. */
        internal val RUNNING = MutableStateFlow(false)

        /** How often a keeping service re-acquires its wake lock (C1); a test shortens it. */
        @Volatile internal var renewIntervalMs: Long = RENEW_INTERVAL_MS
        private const val RENEW_INTERVAL_MS = 5 * 60_000L

        private val acquiredCount = AtomicInteger()

        /** How many times a service acquired the wake lock (test seam). */
        internal fun wakeLockAcquiredCountForTest(): Int = acquiredCount.get()

        private val createdCount = AtomicInteger()
        private val destroyedCount = AtomicInteger()

        /** How many times the service entered the foreground in `onCreate` / was destroyed (test seams). */
        internal fun createdCountForTest(): Int = createdCount.get()
        internal fun destroyedCountForTest(): Int = destroyedCount.get()

        /** The last ongoing text; a wake without one keeps it. A service started only for a wake shows [BackgroundPolicy.CHECKING_TEXT]. */
        @Volatile private var text: String = BackgroundPolicy.CHECKING_TEXT

        /**
         * Sets the ongoing text before a keep's start, so the `onCreate` post already shows it (Android sheds quick
         * repeated updates of one notification); returns the text it replaced.
         */
        internal fun presetText(next: String): String = text.also { text = next }

        /** Puts back the text [presetText] replaced, when the keep's start was refused. */
        internal fun restoreText(previous: String) { text = previous }
    }
}
