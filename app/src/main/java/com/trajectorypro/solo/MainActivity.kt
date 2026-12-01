package com.trajectorypro.solo

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.trajectorypro.solo.about.AppInfo
import com.trajectorypro.solo.shell.SplashScreen
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.importUris
import com.trajectorypro.solo.background.AndroidNotices
import com.trajectorypro.solo.shell.AppShell
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : FragmentActivity() {
    private val importFlow: ImportFlow by viewModels { ImportFlow.Factory(application as SoloApplication) }

    /** The route a notification tap asked for; [AppShell] opens it once and clears it. */
    private val openRoute = MutableStateFlow<String?>(null)

    /** B9: the one notification permission ask; the answer is read by the coordinator on its next pass. */
    private val askNotifications = registerForActivityResult(RequestPermission()) {}
    private var asking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only on a fresh start: a rotation or process restore must not import the same file again.
        if (savedInstanceState == null) {
            handleView(intent)
            openRoute.value = routeOf(intent)
        }
        val app = application as SoloApplication
        app.attachSigningActivity(this)
        // The start-up picture: only on a launch from the home screen (not "Open with", not a rotation).
        val splash = savedInstanceState == null && intent?.action == Intent.ACTION_MAIN
        setContent {
            var showing by rememberSaveable { mutableStateOf(splash) }
            // The splash stays until Continue; the one notification ask comes after it, never under it.
            LaunchedEffect(showing) { if (!showing) askNotificationsOnce() }
            Box(Modifier.fillMaxSize()) {
                AppShell(app, openRoute) { openRoute.value = null }
                if (showing) SplashScreen(AppInfo.versionLine()) { showing = false }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val app = application as SoloApplication
        app.visible.value = true
        // The exact-alarm permission can change in system Settings while the app is away.
        app.exactAlarms.refresh()
        // Back in the foreground: the in-process wake timer may have slept through a slot (deep sleep stops it).
        app.wakeScheduler("foreground")
    }

    override fun onStop() {
        (application as SoloApplication).visible.value = false
        super.onStop()
    }

    /**
     * B9: after the splash, on API 33+, ask for the notification permission once if it is not granted, as soon as the
     * activity is started. The store remembers the ask, so it never comes again (Settings, Open settings is the way back).
     */
    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33 || asking) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        asking = true
        val settings = (application as SoloApplication).settings
        lifecycleScope.launch {
            try {
                if (settings.settings.first().notificationsAsked) return@launch
                // Only while started: Home during the splash must not spend the one ask on a dialog nobody sees.
                lifecycle.withStarted { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                settings.setNotificationsAsked()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainActivity", "notification permission ask failed", e)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The operator may have set (or removed) a screen lock in system Settings meanwhile.
        (application as SoloApplication).signaturePrompt.recheck()
    }

    override fun onDestroy() {
        (application as SoloApplication).detachSigningActivity(this)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleView(intent)
        routeOf(intent)?.let { openRoute.value = it }
    }

    companion object {
        /**
         * B8: the notification route an intent carries. None for a launch from recents (M9): Android replays the
         * intent that first started the task, so an old tap would navigate again.
         */
        internal fun routeOf(intent: Intent?): String? {
            if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
            return intent.getStringExtra(AndroidNotices.EXTRA_ROUTE)
        }
    }

    private fun handleView(intent: Intent) {
        val uris = intent.importUris()
        if (uris.isNotEmpty()) importFlow.start(uris)
    }
}
