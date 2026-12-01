package com.trajectorypro.solo

import android.content.Intent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The "Mission Solo" start-up screen on a launch from the home screen: version, copyright, licence, and it stays until Continue. */
@RunWith(AndroidJUnit4::class)
class SplashTest {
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
    private fun splashShown() = compose.onAllNodes(hasTestTag("splash")).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aLauncherStartShowsTheSplashUntilContinue() {
        val scenario = ActivityScenario.launch<MainActivity>(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClass(target, MainActivity::class.java),
        )
        compose.waitUntil(5_000) { splashShown() }
        compose.onNodeWithTag("splash-version").assertTextEquals("Version ${BuildConfig.VERSION_NAME}")
        compose.onNodeWithTag("splash-copyright").assertTextEquals("Copyright © 2026 Dennis L. Brandl")
        compose.onNodeWithTag("splash-license").assertTextEquals("Licensed under the Apache License, Version 2.0")
        Thread.sleep(4_000) // longer than the old 2.5 s timeout: no timeout now
        compose.waitForIdle()
        assertTrue("still shown with no tap", splashShown())
        compose.onNodeWithTag("splash-continue").performClick()
        compose.waitUntil(5_000) { !splashShown() }
        compose.onNodeWithTag("tab:available").assertExists()
        scenario.close()
    }

    @Test
    fun anOpenWithStartHasNoSplash() {
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW).setClass(target, MainActivity::class.java))
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("tab:available")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("no splash", !splashShown())
        scenario.close()
    }
}
