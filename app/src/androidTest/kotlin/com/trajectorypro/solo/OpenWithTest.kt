package com.trajectorypro.solo

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenWithTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    /** B9: granted, so MainActivity's one-time permission ask does not put the system dialog over the app. */
    @Before
    fun grantNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(target.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun resolves(type: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://some.provider/file"), type)
        return target.packageManager.queryIntentActivities(intent, 0)
            .any { it.activityInfo.packageName == target.packageName && it.activityInfo.name == MainActivity::class.java.name }
    }

    @Test fun viewOfAnOctetStreamContentUriResolvesToMainActivity() {
        assertTrue(resolves("application/octet-stream"))
        assertTrue(resolves("application/zip"))
        assertTrue(resolves("application/json"))
    }

    @Test fun viewOfAnImageDoesNotResolveToMainActivity() {
        assertFalse(resolves("image/png"))
    }

    /** singleTask + onNewIntent while the user is on another tab: Review must still appear. */
    @Test fun aViewIntentDeliveredOnTheRunningTabReachesReview() {
        val name = "Spaghetti_Bolognese_Dinner(1.0.0).WFmasterX"
        val uri = Uri.Builder().scheme("content").authority("com.trajectorypro.solo.test.packages").appendPath(name).build()
        val view = Intent(Intent.ACTION_VIEW)
            .setClass(target, MainActivity::class.java)
            .setDataAndType(uri, "application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Not `use {}`: the second delivery makes close() wait for a DESTROYED that the task re-parenting never reports.
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        // A launcher-style start shows the splash first; it takes every touch until Continue.
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("splash-continue")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("splash-continue").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("splash")).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("tab:running").performClick()
        compose.onNodeWithTag("screen:running").assertIsDisplayed()
        scenario.onActivity { it.startActivity(view) } // singleTask: delivered to the running activity as onNewIntent
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Spaghetti", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Cancel").performClick()
        scenario.onActivity { it.finish() }
    }

    /** The content:// path through the real repository: DISPLAY_NAME query and the provider's stream. */
    @Test fun openingAContentUriReachesReviewWithTheWorkflowName() {
        val name = "Spaghetti_Bolognese_Dinner(1.0.0).WFmasterX"
        val uri = Uri.Builder().scheme("content").authority("com.trajectorypro.solo.test.packages").appendPath(name).build()
        val intent = Intent(Intent.ACTION_VIEW)
            .setClass(target, MainActivity::class.java)
            .setDataAndType(uri, "application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<MainActivity>(intent).use {
            compose.waitUntil(30_000) {
                compose.onAllNodesWithText("Spaghetti", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Cancel").performClick()
        }
    }
}
