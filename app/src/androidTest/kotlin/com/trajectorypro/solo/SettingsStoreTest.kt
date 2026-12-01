package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.settings.Theme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsStoreTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fileName = "settings-test-${UUID.randomUUID()}"

    private fun store() = SettingsStore(ctx, fileName)

    @After
    fun cleanup() {
        File(ctx.filesDir, "datastore/$fileName.preferences_pb").delete()
    }

    @Test
    fun theDefaults() = runBlocking {
        assertEquals(Settings(signerName = "", theme = Theme.SYSTEM, textScale = 1.0f), store().settings.first())
    }

    @Test
    fun aSetValueRoundTrips() = runBlocking {
        val s = store()
        s.setSignerName("  Ada Lovelace  ")
        s.setTheme(Theme.DARK)
        s.setTextScale(1.15f)
        assertEquals(Settings(signerName = "Ada Lovelace", theme = Theme.DARK, textScale = 1.15f), s.settings.first())
        // A second store on the same file (the next screen, or the next process start) reads the same values.
        assertEquals(Settings(signerName = "Ada Lovelace", theme = Theme.DARK, textScale = 1.15f), store().settings.first())
        s.setTheme(Theme.LIGHT)
        assertEquals(Theme.LIGHT, s.settings.first().theme)
    }

    @Test
    fun theLateToleranceDefaultsTo15AndIsStoredAsTheNearestChoice() = runBlocking {
        val s = store()
        assertEquals(15, s.settings.first().lateToleranceMinutes)
        s.setLateToleranceMinutes(30)
        assertEquals(30, store().settings.first().lateToleranceMinutes)
        s.setLateToleranceMinutes(50)
        assertEquals(60, s.settings.first().lateToleranceMinutes)
    }

    @Test
    fun aNameOfAHundredCharactersIsStoredAtEighty() = runBlocking {
        val s = store()
        s.setSignerName("x".repeat(100))
        assertEquals("x".repeat(80), s.settings.first().signerName)
    }

    /** B9: the notification permission is asked once; the store remembers it across stores on the same file. */
    @Test
    fun notificationsAskedIsRememberedAndDefaultsToFalse() = runBlocking {
        val s = store()
        assertEquals(false, s.settings.first().notificationsAsked)
        s.setNotificationsAsked()
        assertEquals(true, s.settings.first().notificationsAsked)
        assertEquals(true, store().settings.first().notificationsAsked)
    }
}
