package com.trajectorypro.solo.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The app's settings (design call P10). [lateToleranceMinutes] is how late a scheduled start may
 * still fire (spec §8.3, Plan 6): one of [SettingsStore.LATE_TOLERANCE_CHOICES]. [notificationsAsked] is whether the
 * app has asked for the notification permission (design call B9: it asks once, never again).
 */
data class Settings(
    val signerName: String,
    val theme: Theme,
    val textScale: Float,
    val lateToleranceMinutes: Int = SettingsStore.DEFAULT_LATE_TOLERANCE_MINUTES,
    val notificationsAsked: Boolean = false,
)

enum class Theme(val stored: String) { SYSTEM("system"), LIGHT("light"), DARK("dark") }

/**
 * Settings in DataStore Preferences (design call P10), file `datastore/[fileName].preferences_pb`. DataStore does its
 * I/O on its own IO scope. A missing or unknown value reads as its default, and a corrupt file is replaced by an
 * empty one. Stores on the same file share one DataStore (DataStore allows only one per file in a process).
 */
class SettingsStore(context: Context, fileName: String = "settings") {
    private val store: DataStore<Preferences> = stores.computeIfAbsent(fileName) {
        val app = context.applicationContext
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            produceFile = { app.preferencesDataStoreFile(fileName) },
        )
    }

    /** The current settings; an unreadable file (an I/O error) reads as the defaults. */
    val settings: Flow<Settings> = store.data.catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }.map { p ->
        Settings(
            signerName = p[SIGNER_NAME] ?: DEFAULT_NAME,
            theme = Theme.entries.firstOrNull { it.stored == p[THEME] } ?: Theme.SYSTEM,
            textScale = p[TEXT_SCALE]?.takeIf { it in TEXT_SCALES } ?: DEFAULT_TEXT_SCALE,
            lateToleranceMinutes = p[LATE_TOLERANCE]?.takeIf { it in LATE_TOLERANCE_CHOICES } ?: DEFAULT_LATE_TOLERANCE_MINUTES,
            notificationsAsked = p[NOTIFICATIONS_ASKED] ?: false,
        )
    }.distinctUntilChanged()

    /** Trimmed and capped at [MAX_NAME] characters. */
    suspend fun setSignerName(name: String) {
        store.edit { it[SIGNER_NAME] = cleanName(name) }
    }

    suspend fun setTheme(theme: Theme) {
        store.edit { it[THEME] = theme.stored }
    }

    /** Stored as the nearest of [TEXT_SCALES]. */
    suspend fun setTextScale(scale: Float) {
        store.edit { it[TEXT_SCALE] = TEXT_SCALES.minBy { s -> abs(s - scale) } }
    }

    /** Stored as the nearest of [LATE_TOLERANCE_CHOICES]. */
    suspend fun setLateToleranceMinutes(minutes: Int) {
        store.edit { it[LATE_TOLERANCE] = LATE_TOLERANCE_CHOICES.minBy { c -> abs(c - minutes) } }
    }

    /** B9: the notification permission was asked for; [MainActivity][com.trajectorypro.solo.MainActivity] never asks again. */
    suspend fun setNotificationsAsked() {
        store.edit { it[NOTIFICATIONS_ASKED] = true }
    }

    companion object {
        const val MAX_NAME = 80
        const val DEFAULT_LATE_TOLERANCE_MINUTES = 15
        val LATE_TOLERANCE_CHOICES = listOf(5, 15, 30, 60)
        const val DEFAULT_NAME = ""
        const val DEFAULT_TEXT_SCALE = 1.0f
        val TEXT_SCALES = listOf(0.85f, 1.0f, 1.15f, 1.3f)

        private val SIGNER_NAME = stringPreferencesKey("signer_name")
        private val THEME = stringPreferencesKey("theme")
        private val TEXT_SCALE = floatPreferencesKey("text_scale")
        private val LATE_TOLERANCE = intPreferencesKey("late_tolerance_minutes")
        private val NOTIFICATIONS_ASKED = booleanPreferencesKey("notifications_asked")

        private val stores = ConcurrentHashMap<String, DataStore<Preferences>>()

        internal fun cleanName(name: String): String {
            val t = name.trim()
            if (t.length <= MAX_NAME) return t
            // Never split a surrogate pair at the cut.
            val end = if (Character.isHighSurrogate(t[MAX_NAME - 1])) MAX_NAME - 1 else MAX_NAME
            return t.substring(0, end).trimEnd()
        }
    }
}
