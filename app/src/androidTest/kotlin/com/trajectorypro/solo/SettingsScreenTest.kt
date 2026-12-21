package com.trajectorypro.solo

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.settings.DeviceStatus
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.SettingsScreen
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.settings.SettingsViewModel
import com.trajectorypro.solo.settings.StorageSizes
import com.trajectorypro.solo.settings.Theme
import com.trajectorypro.solo.settings.notificationSettingsIntent
import com.trajectorypro.solo.settings.sizeText
import com.trajectorypro.solo.shell.SoloTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class FakeDevice : DeviceStatus {
    @Volatile var notifications = true
    @Volatile var exactAlarms = false
    val checks = AtomicInteger()
    override fun notificationsAllowed(): Boolean { checks.incrementAndGet(); return notifications }
    override fun exactAlarmsAllowed(): Boolean = exactAlarms
    override fun storage() = StorageSizes(workflows = 2048, runs = 3 * 1024 * 1024 + 512 * 1024, drafts = 0)
}

@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fileName = "settings-screen-${UUID.randomUUID()}"
    private val store by lazy { SettingsStore(ctx, fileName) }
    private val device = FakeDevice()
    private val runs = FakeRunGateway()
    private var resourcesOpened = 0
    private var library: FakeLibrary? = FakeLibrary(emptyList(), listOf(Category(1, "Dinner")))

    @Volatile private var dark: Boolean? = null
    @Volatile private var fontScale: Float? = null
    @Volatile private var baseFontScale: Float? = null

    @After fun cleanup() { File(ctx.filesDir, "datastore/$fileName.preferences_pb").delete() }

    /** The screen inside the theme the app builds from the same store (as `AppShell(app)` does). */
    private fun show() {
        compose.setContent {
            baseFontScale = LocalDensity.current.fontScale
            val settings by store.settings.collectAsStateWithLifecycle(Settings("", Theme.SYSTEM, 1f))
            SoloTheme(settings) {
                val d = MaterialTheme.colorScheme.background.luminance() < 0.5f
                val f = LocalDensity.current.fontScale
                SideEffect { dark = d; fontScale = f }
                val vm: SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                    factory = SettingsViewModel.Factory(store, device),
                )
                SettingsScreen(vm, onResources = { resourcesOpened++ }, onBack = {}, library = library)
            }
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun waitFor(t: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun theNamePersistsAsYouType() {
        show()
        waitFor("settings-name")
        tag("settings-name-help").assertTextEquals("Used when you sign a step.")
        compose.onNodeWithTag("settings-name").performTextInput("Ada Lovelace")
        compose.waitUntil(5_000) { runBlocking { store.settings.first().signerName } == "Ada Lovelace" }
        // A second store on the same file (the next process start) reads it too.
        assertEquals("Ada Lovelace", runBlocking { SettingsStore(ctx, fileName).settings.first().signerName })
    }

    @Test fun darkSwitchesTheTheme() {
        runBlocking { store.setTheme(Theme.LIGHT) }
        show()
        compose.waitUntil(5_000) { dark == false }
        tag("theme:dark").performScrollTo().performClick()
        compose.waitUntil(5_000) { dark == true }
        assertEquals(Theme.DARK, runBlocking { store.settings.first().theme })
        tag("theme:light").performScrollTo().performClick()
        compose.waitUntil(5_000) { dark == false }
    }

    @Test fun theLateStartToleranceRowStoresTheChoice() {
        show()
        waitFor("tolerance:15")
        compose.onNodeWithText("Late start tolerance").performScrollTo()
        listOf(5, 15, 30, 60).forEach { compose.onNodeWithTag("tolerance:$it").performScrollTo().assertTextEquals("$it minutes") }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("tolerance:15").assertIsSelected() }.isSuccess }
        compose.onNodeWithTag("tolerance:5").performScrollTo().performClick()
        compose.waitUntil(5_000) { runBlocking { store.settings.first().lateToleranceMinutes } == 5 }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("tolerance:5").assertIsSelected() }.isSuccess }
    }

    @Test fun largestScalesTheText() {
        show()
        waitFor("text:largest")
        val base = baseFontScale!!
        compose.waitUntil(5_000) { fontScale == base }
        tag("text:largest").performScrollTo().performClick()
        compose.waitUntil(5_000) { fontScale != null && kotlin.math.abs(fontScale!! - base * 1.3f) < 0.001f }
        assertEquals(1.3f, runBlocking { store.settings.first().textScale })
        tag("text:small").performScrollTo().performClick()
        compose.waitUntil(5_000) { fontScale != null && kotlin.math.abs(fontScale!! - base * 0.85f) < 0.001f }
    }

    @Test fun theDeviceLinesAndResources() {
        show()
        waitFor("storage-workflows")
        tag("notifications-status").assertTextEquals("Allowed")
        tag("alarms-status").assertTextEquals("Not allowed")
        tag("storage-workflows").performScrollTo().assertTextEquals("Workflows and images 2.0 KB")
        tag("storage-runs").assertTextEquals("Runs and history 3.5 MB")
        tag("storage-drafts").assertTextEquals("Drafts 0 B")
        compose.onNodeWithTag("open-resources").performScrollTo().assertTextEquals("Environments")
        tag("open-resources").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, resourcesOpened) }
    }

    /** The script engine is for workflow designers, not for the person running the workflow: Settings never names it. */
    @Test fun settingsHasNoScriptEngineLine() {
        runs.scriptsUnavailable = "no native library"
        show()
        waitFor("open-resources")
        tag("open-resources").performScrollTo()
        compose.onNodeWithTag("scripts-line").assertDoesNotExist()
        compose.onAllNodesWithText("Scripts", substring = true).assertCountEquals(0)
    }

    @Test fun theStatusIsReadAgainOnResume() {
        show()
        waitFor("notifications-status")
        tag("notifications-status").assertTextEquals("Allowed")
        device.notifications = false
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("notifications-status"), useUnmergedTree = true).fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.firstOrNull()?.text == "Not allowed"
        }
    }

    @Test fun notificationsCanBeAllowedFromTheAppsNotificationSettings() {
        // M2: the permission is declared (no runtime request until Plans 6/7), so allowing notifications in the
        // system page that Open settings shows turns the line to Allowed on return.
        val pm = ctx.packageManager
        val info = pm.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions.orEmpty().contains(Manifest.permission.POST_NOTIFICATIONS))
        val intent = notificationSettingsIntent(ctx)
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(ctx.packageName, intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun theCategoriesButtonCreatesRenamesAndDeletesCategories() {
        show()
        waitFor("open-categories")
        compose.onNodeWithTag("open-categories").performScrollTo().assertTextEquals("Categories").performClick()
        waitFor("rename:1")
        compose.onNodeWithText("Dinner").assertExists()

        compose.onNodeWithTag("new-category").performClick()
        compose.onNodeWithTag("category-name").performTextInput("Lunch")
        compose.onNodeWithTag("category-confirm").performClick()
        waitFor("rename:2")
        compose.onNodeWithText("Lunch").assertExists()

        compose.onNodeWithTag("rename:1").performClick()
        compose.onNodeWithTag("category-name").performTextInput("Late ")
        compose.onNodeWithTag("category-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Late Dinner").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag("delete-category:2").performClick()
        compose.onNodeWithTag("confirm-delete-category").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("rename:2")).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("Late Dinner"), runBlocking { library!!.categories() }.map { it.name })

        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithTag("new-category").assertDoesNotExist()
    }

    @Test fun aCategoryListThatCannotBeReadSaysSo() {
        library = FakeLibrary(emptyList(), categoriesError = IllegalStateException("disk"))
        show()
        waitFor("open-categories")
        tag("open-categories").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Could not load the library.").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun withoutALibraryThereIsNoCategoriesButton() {
        library = null
        show()
        waitFor("open-resources")
        compose.onNodeWithTag("open-categories").assertDoesNotExist()
    }

    @Test fun sizes() {
        assertEquals("0 B", sizeText(0))
        assertEquals("1023 B", sizeText(1023))
        assertEquals("1.0 KB", sizeText(1024))
        assertEquals("1.5 MB", sizeText(1024L * 1024 * 3 / 2))
        assertEquals("2.0 GB", sizeText(2L * 1024 * 1024 * 1024))
    }

    @Test fun theFallbackLineShowsWhileExactAlarmsAreOff() {
        device.exactAlarms = false
        show()
        waitFor("alarms-fallback")
        tag("alarms-fallback").performScrollTo().assertTextEquals("Without exact alarms, a start up to 60 minutes late still starts.")
        tag("alarms-status").assertTextEquals("Not allowed")
    }

    @Test fun theFallbackLineIsAbsentWhileExactAlarmsAreOn() {
        device.exactAlarms = true
        show()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("alarms-status"), useUnmergedTree = true).fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.firstOrNull()?.text == "Allowed"
        }
        assertTrue(compose.onAllNodes(hasTestTag("alarms-fallback"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
