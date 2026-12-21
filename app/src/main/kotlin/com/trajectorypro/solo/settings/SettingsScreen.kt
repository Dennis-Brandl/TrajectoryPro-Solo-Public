package com.trajectorypro.solo.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.ui.CategoriesManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private class Choice<T>(val tag: String, val label: String, val value: T)

private val THEMES = listOf(
    Choice("theme:system", "System", Theme.SYSTEM),
    Choice("theme:light", "Light", Theme.LIGHT),
    Choice("theme:dark", "Dark", Theme.DARK),
)

private val TEXT_SIZES = listOf(
    Choice("text:small", "Small", 0.85f),
    Choice("text:default", "Default", 1.0f),
    Choice("text:large", "Large", 1.15f),
    Choice("text:largest", "Largest", 1.3f),
)

private val LATE_TOLERANCES = SettingsStore.LATE_TOLERANCE_CHOICES.map { Choice("tolerance:$it", "$it minutes", it) }

private fun allowedWord(allowed: Boolean) = if (allowed) "Allowed" else "Not allowed"

/**
 * Settings (spec §5.2): your name, theme, text size, the late start tolerance (Plan 6), the notification and exact-alarm statuses (re-read on every
 * resume, so a change made in system settings shows on return), the fallback line while exact alarms are off (B5),
 * storage, the way to Environments ([onResources]), and Categories (the Library's category manager; shown when [library] is given).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: SettingsViewModel, onResources: () -> Unit, onBack: () -> Unit, library: LibraryGateway? = null) {
    var showCategories by rememberSaveable { mutableStateOf(false) }
    val settings by vm.settings.collectAsStateWithLifecycle()
    val name by vm.name.collectAsStateWithLifecycle()
    val device by vm.deviceLines.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleResumeEffect(vm) {
        vm.refresh()
        onPauseOrDispose {}
    }

    Column(Modifier.fillMaxSize().testTag("screen:settings")) {
        TopAppBar(
            modifier = Modifier.testTag("appbar"),
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("settings-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            title = { Text("Settings") },
        )
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            name?.let { n ->
                OutlinedTextField(
                    value = n,
                    onValueChange = vm::setName,
                    label = { Text("Your name") },
                    supportingText = { Text("Used when you sign a step.", Modifier.testTag("settings-name-help")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("settings-name"),
                )
            }

            Section("Theme")
            RadioGroup(THEMES, settings?.theme, vm::setTheme)

            Section("Text size")
            RadioGroup(TEXT_SIZES, settings?.textScale, vm::setTextScale)

            Section("Late start tolerance")
            Text(
                "A scheduled start this late or less still starts; a later one needs your decision.",
                Modifier.testTag("tolerance-help"), style = MaterialTheme.typography.bodySmall,
            )
            RadioGroup(LATE_TOLERANCES, settings?.lateToleranceMinutes, vm::setLateTolerance)

            HorizontalDivider()
            StatusRow("Notifications", device?.notifications, "notifications") { open(context, notificationSettingsIntent(context)) }
            StatusRow("Exact alarms", device?.exactAlarms, "alarms") { open(context, exactAlarmSettingsIntent(context)) }
            if (device?.exactAlarms == false) {
                // B5: the inexact fallback; the runtime's tolerance is at least 60 minutes meanwhile.
                Text(
                    "Without exact alarms, a start up to 60 minutes late still starts.",
                    Modifier.testTag("alarms-fallback"), style = MaterialTheme.typography.bodySmall,
                )
            }

            HorizontalDivider()
            Section("Storage")
            val s = device?.storage
            Text("Workflows and images ${s?.let { sizeText(it.workflows) } ?: "…"}", Modifier.testTag("storage-workflows"))
            Text("Runs and history ${s?.let { sizeText(it.runs) } ?: "…"}", Modifier.testTag("storage-runs"))
            Text("Drafts ${s?.let { sizeText(it.drafts) } ?: "…"}", Modifier.testTag("storage-drafts"))

            HorizontalDivider()
            OutlinedButton(onClick = onResources, modifier = Modifier.testTag("open-resources")) { Text("Environments") }
            if (library != null) {
                OutlinedButton(onClick = { showCategories = true }, modifier = Modifier.testTag("open-categories")) { Text("Categories") }
            }
        }
    }
    if (showCategories && library != null) CategoriesManager(library, onDismiss = { showCategories = false })
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun <T> RadioGroup(choices: List<Choice<T>>, selected: T?, onSelect: (T) -> Unit) {
    Column(Modifier.selectableGroup()) {
        choices.forEach { c ->
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = c.value == selected, onClick = { onSelect(c.value) }, role = Role.RadioButton)
                    .padding(vertical = 4.dp)
                    .testTag(c.tag),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = c.value == selected, onClick = null)
                Text(c.label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun StatusRow(title: String, allowed: Boolean?, tag: String, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(allowed?.let(::allowedWord) ?: "…", Modifier.testTag("$tag-status"), style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("$tag-open")) { Text("Open settings") }
    }
}

private fun open(context: Context, intent: Intent) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Log.w("Settings", "no settings activity for ${intent.action}", e)
    } catch (e: SecurityException) {
        Log.w("Settings", "settings activity for ${intent.action} refused", e) // a strict OEM Settings app
    }
}
