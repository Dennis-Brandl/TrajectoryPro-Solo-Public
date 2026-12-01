package com.trajectorypro.solo.background

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.trajectorypro.solo.MainActivity
import com.trajectorypro.solo.R
import com.trajectorypro.solo.shell.Routes

/** Posts and cancels the notifications a [NoticeDiff] asks for. */
interface Notices {
    fun apply(diff: NoticeDiff)

    /** False when the user turned notifications off (or, on API 33+, has not granted the permission). */
    fun enabled(): Boolean
}

/**
 * Android notifications (B7, B8). A tap opens [MainActivity] with [EXTRA_ROUTE] and never answers the step. The
 * intent has no MAIN action, so no splash shows. [enabled] is a seam so a test can force notifications off.
 */
class AndroidNotices(
    context: Context,
    private val enabled: () -> Boolean = { systemEnabled(context) },
) : Notices {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)

    /** Step keys this instance has posted and not cancelled; the summary outlives them (cancelling it removes the group). */
    private val children = HashSet<String>()
    private var summaryShown = 0

    override fun enabled(): Boolean = enabled.invoke()

    @Suppress("MissingPermission") // enabled() checks POST_NOTIFICATIONS on API 33+.
    override fun apply(diff: NoticeDiff) {
        if (!enabled()) return
        ensureChannels(context)
        for (key in diff.cancel) {
            manager.cancel(TAG_STEP, key.hashCode())
            children -= key
        }
        for (note in diff.post) {
            val id = note.key.hashCode()
            manager.notify(
                TAG_STEP, id,
                NotificationCompat.Builder(context, CH_STEPS)
                    .setSmallIcon(R.drawable.ic_stat_solo)
                    .setContentTitle(note.title)
                    .setContentText(note.text)
                    .setSubText(note.subtext)
                    .setGroup(GROUP_STEPS)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(open(Routes.run(note.instanceId, note.stepRowId), id))
                    .build(),
            )
            children += note.key
        }
        if (diff.summaryCount == 0) {
            // Cancelling the summary cancels the whole group: only drop it with the last child.
            if (children.isEmpty() && summaryShown != 0) {
                manager.cancel(TAG_SUMMARY, 0)
                summaryShown = 0
            }
        } else if (diff.summaryCount != summaryShown) {
            summaryShown = diff.summaryCount
            manager.notify(
                TAG_SUMMARY, 0,
                NotificationCompat.Builder(context, CH_STEPS)
                    .setSmallIcon(R.drawable.ic_stat_solo)
                    .setContentTitle("${diff.summaryCount} steps need you")
                    .setGroup(GROUP_STEPS)
                    .setGroupSummary(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(open(Routes.RUNNING, 0))
                    .build(),
            )
        }
        when (val n = diff.attention) {
            null -> Unit
            0 -> manager.cancel(TAG_ATTENTION, 0)
            else -> manager.notify(
                TAG_ATTENTION, 0,
                NotificationCompat.Builder(context, CH_ATTENTION)
                    .setSmallIcon(R.drawable.ic_stat_solo)
                    .setContentTitle("Schedules need attention")
                    .setContentText(if (n == 1) "1 schedule needs your decision" else "$n schedules need your decision")
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(open(Routes.SCHEDULES, ATTENTION_REQUEST))
                    .build(),
            )
        }
    }

    private fun open(route: String, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode, openIntent(context, route),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        const val CH_STEPS = "steps"
        const val CH_ATTENTION = "attention"
        const val CH_RUNNING = "running"
        const val EXTRA_ROUTE = "route"
        const val ACTION_OPEN = "com.trajectorypro.solo.OPEN"
        const val TAG_STEP = "step"
        const val TAG_SUMMARY = "step-summary"
        const val TAG_ATTENTION = "attention"

        private const val GROUP_STEPS = "steps"
        private const val ATTENTION_REQUEST = 1

        /** The intent a notification tap fires: [MainActivity] with [route]; action OPEN, never MAIN (no splash). */
        fun openIntent(context: Context, route: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN)
                .setData(Uri.parse("solo://open/" + Uri.encode(route))) // makes filterEquals tell routes apart
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ROUTE, route)

        private fun systemEnabled(context: Context): Boolean =
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (
                    Build.VERSION.SDK_INT < 33 ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                    )

        /** Creates the channels that do not exist yet (ids and names are fixed copy); safe on every start. */
        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_STEPS, "Steps that need you", NotificationManager.IMPORTANCE_HIGH))
            nm.createNotificationChannel(NotificationChannel(CH_ATTENTION, "Schedule problems", NotificationManager.IMPORTANCE_DEFAULT))
            nm.createNotificationChannel(NotificationChannel(CH_RUNNING, "Running workflows", NotificationManager.IMPORTANCE_LOW))
        }
    }
}
