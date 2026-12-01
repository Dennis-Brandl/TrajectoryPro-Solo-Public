package com.trajectorypro.solo

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.background.AndroidNotices
import com.trajectorypro.solo.background.NoticeDiff
import com.trajectorypro.solo.background.StepNote
import com.trajectorypro.solo.shell.Routes
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoticesTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val NOW = System.currentTimeMillis()
    private val note = StepNote("row-1@$NOW", "inst-1", "row-1", "Dinner prep", "Preheat oven", "RW-3", NOW)

    @Before
    fun grant() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After
    fun clean() = nm.cancelAll()

    /** The system posts asynchronously: poll briefly until [ready] holds. */
    private fun active(ready: (Array<android.service.notification.StatusBarNotification>) -> Boolean) =
        run {
            val end = System.currentTimeMillis() + 5_000
            while (!ready(nm.activeNotifications) && System.currentTimeMillis() < end) Thread.sleep(50)
            nm.activeNotifications
        }

    private fun diff(vararg n: StepNote) = NoticeDiff(n.toList(), emptySet(), 0, null)

    @Test
    fun aPostedStepCarriesItsRoute() {
        assumeTrue(NotificationManagerCompat.from(context).areNotificationsEnabled())
        assertTrue("enabled", AndroidNotices(context).enabled())
        AndroidNotices(context).apply(diff(note))
        val posted = active { a -> a.any { it.tag == AndroidNotices.TAG_STEP } }.single { it.tag == AndroidNotices.TAG_STEP }
        assertEquals(AndroidNotices.CH_STEPS, posted.notification.channelId)
        assertEquals(note.key.hashCode(), posted.id)
        val route = Routes.run("inst-1", "row-1")
        val same = PendingIntent.getActivity(
            context, note.key.hashCode(), AndroidNotices.openIntent(context, route),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        )
        assertNotNull(same)
        assertEquals(same, posted.notification.contentIntent)
        val other = PendingIntent.getActivity(
            context, note.key.hashCode(), AndroidNotices.openIntent(context, Routes.run("inst-1", "row-9")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        )
        assertNull("a different route is a different PendingIntent", other)
    }

    @Test
    fun twoStepsPostTheirNotificationsAndTheSummary() {
        assumeTrue(NotificationManagerCompat.from(context).areNotificationsEnabled())
        val other = StepNote("row-2@${NOW + 1}", "inst-1", "row-2", "Dinner prep", "Season", "RW-3", NOW + 1)
        AndroidNotices(context).apply(NoticeDiff(listOf(note, other), emptySet(), 2, null))
        val active = active { a -> a.any { it.tag == AndroidNotices.TAG_SUMMARY } && a.count { it.tag == AndroidNotices.TAG_STEP } == 2 }
        assertEquals(2, active.count { it.tag == AndroidNotices.TAG_STEP })
        val summary = active.single { it.tag == AndroidNotices.TAG_SUMMARY }
        assertEquals(AndroidNotices.CH_STEPS, summary.notification.channelId)
    }

    @Test
    fun cancellingOneStepKeepsTheOthersAndTheirSummary() {
        assumeTrue(NotificationManagerCompat.from(context).areNotificationsEnabled())
        val other = StepNote("row-2@${NOW + 1}", "inst-1", "row-2", "Dinner prep", "Season", "RW-3", NOW + 1)
        val notices = AndroidNotices(context)
        notices.apply(NoticeDiff(listOf(note, other), emptySet(), 2, null))
        active { a -> a.count { it.tag == AndroidNotices.TAG_STEP } == 2 }
        notices.apply(NoticeDiff(emptyList(), setOf(note.key), 0, null))
        Thread.sleep(500)
        val left = active { a -> a.count { it.tag == AndroidNotices.TAG_STEP } == 1 }
        assertEquals(listOf(other.key.hashCode()), left.filter { it.tag == AndroidNotices.TAG_STEP }.map { it.id })
        // the summary goes with the last child
        notices.apply(NoticeDiff(emptyList(), setOf(other.key), 0, null))
        val gone = active { a -> a.none { it.tag == AndroidNotices.TAG_SUMMARY } }
        assertTrue(gone.none { it.tag == AndroidNotices.TAG_SUMMARY })
    }

    @Test
    fun postingWithNotificationsOffDoesNothing() {
        AndroidNotices(context, enabled = { false }).apply(diff(note))
        assertTrue(nm.activeNotifications.none { it.tag == AndroidNotices.TAG_STEP })
    }
}
