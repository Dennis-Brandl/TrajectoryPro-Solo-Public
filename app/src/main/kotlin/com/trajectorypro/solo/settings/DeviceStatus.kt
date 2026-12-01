package com.trajectorypro.solo.settings

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as SystemSettings
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

/** The Storage lines' byte counts. */
data class StorageSizes(val workflows: Long, val runs: Long, val drafts: Long)

/**
 * What Settings reads from the device. Every method may touch files or permissions: call it
 * off the main thread. UI tests fake it.
 */
interface DeviceStatus {
    /** API 33+: `POST_NOTIFICATIONS` is granted; below 33 always true. */
    fun notificationsAllowed(): Boolean

    /** API 31+: `AlarmManager.canScheduleExactAlarms`; below 31 always true. */
    fun exactAlarmsAllowed(): Boolean

    fun storage(): StorageSizes
}

/**
 * [DeviceStatus] of this app. Storage: `Workflows and images` is the `filesDir/library/blobs` total, `Runs and
 * history` the `solo.db*` files (the database and its -wal / -shm / -journal), `Drafts` the `filesDir/drafts` total.
 */
class AndroidDeviceStatus(context: Context, private val dbName: String = "solo.db") : DeviceStatus {
    private val app = context.applicationContext

    override fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun exactAlarmsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            app.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    override fun storage(): StorageSizes {
        val db = app.getDatabasePath(dbName)
        val dbFiles = db.parentFile?.listFiles { f -> f.isFile && f.name.startsWith(dbName) }.orEmpty()
        return StorageSizes(
            workflows = treeSize(File(app.filesDir, "library/blobs")),
            runs = dbFiles.sumOf { it.length() },
            drafts = treeSize(File(app.filesDir, "drafts")),
        )
    }

    private fun treeSize(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

/** `{n} B` below 1 KB, else one decimal of KB / MB / GB (1024-based). */
fun sizeText(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return String.format(Locale.ROOT, "%.1f %s", v, units[i])
}

/** This app's notification settings. */
fun notificationSettingsIntent(context: Context): Intent =
    Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(SystemSettings.EXTRA_APP_PACKAGE, context.packageName)

/** API 31+: this app's "Alarms & reminders" page; below 31 its app details (exact alarms need no grant there). */
fun exactAlarmSettingsIntent(context: Context): Intent {
    val pkg = Uri.parse("package:${context.packageName}")
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Intent(SystemSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)
    else Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
}
