package com.trajectorypro.solo.schedule.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.settings.exactAlarmSettingsIntent
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleView
import java.time.ZoneId
import kotlinx.coroutines.delay

private const val CLOCK_REFRESH_MS = 30_000L
/** One readable column on a tablet; a phone uses its full width. */
private val MAX_CONTENT_WIDTH = 720.dp

/**
 * The Schedules tab (XO's `SchedulesView`, phone layout: one column of cards): the clock note, the Runtime
 * Schedules, then the Master Schedules with Enable Schedule, Edit and Delete. Above the Runtimes, the exact-alarm
 * banner while exact alarms are off and a Runtime is active or paused (B10). [onOpenRuntime] opens a Runtime's
 * detail; [onResumeRuntime] opens it with the Resume dialog (a Resume that needs a decision, or Decide missed starts);
 * [onEditMaster] opens the editor of a Master.
 */
@Composable
fun SchedulesScreen(
    vm: SchedulesViewModel,
    onOpenRuntime: (runtimeId: String) -> Unit,
    onEditMaster: (masterId: String) -> Unit,
    onResumeRuntime: (runtimeId: String) -> Unit = onOpenRuntime,
) {
    val load by vm.load.collectAsStateWithLifecycle()
    val now by vm.now.collectAsStateWithLifecycle()
    val exactAllowed by vm.exactAlarmsAllowed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var cancelling by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var enabling by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(vm) { vm.toastFlow.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    LaunchedEffect(vm) { vm.openFlow.collect { onResumeRuntime(it) } }
    LaunchedEffect(vm) {
        while (true) {
            delay(CLOCK_REFRESH_MS)
            vm.refreshClock()
        }
    }

    Box(Modifier.fillMaxSize().testTag("screen:schedules"), contentAlignment = Alignment.TopCenter) {
        when (val l = load) {
            SchedulesLoad.Loading -> Text(ScheduleCopy.LOADING, Modifier.padding(16.dp))
            SchedulesLoad.Failed -> Text(ScheduleCopy.LOAD_FAILED, Modifier.padding(16.dp).testTag("schedules-error"))
            is SchedulesLoad.Loaded -> LazyColumn(
                Modifier.widthIn(max = MAX_CONTENT_WIDTH).fillMaxSize().testTag("schedules-list"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(16.dp),
            ) {
                item(key = "zone") {
                    Text(
                        ScheduleCopy.clockNote(l.zone.id, formatInZone(now, l.zone)), Modifier.testTag("schedules-zone"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showExactAlarmBanner(exactAllowed, l.runtimes)) item(key = "exact-alarm-banner") {
                    ExactAlarmBanner { openExactAlarmSettings(context) }
                }
                runtimes(l, onOpenRuntime, vm, onCancel = { cancelling = it }, onRemove = { removing = it })
                masters(l, onEnable = { enabling = it }, onEdit = onEditMaster, onDelete = { deleting = it })
            }
        }
    }

    val loaded = load as? SchedulesLoad.Loaded
    loaded?.runtimes?.firstOrNull { it.id == cancelling }?.let { r ->
        CancelScheduleDialog(r.label, r.name, onConfirm = { reason -> cancelling = null; vm.cancel(r, reason) }, onClose = { cancelling = null })
    }
    loaded?.runtimes?.firstOrNull { it.id == removing }?.let { r ->
        RemoveScheduleDialog(r.label, r.name, onConfirm = { removing = null; vm.remove(r) }, onClose = { removing = null })
    }
    loaded?.masters?.firstOrNull { it.id == deleting }?.let { m ->
        DeleteMasterDialog(m.name, onConfirm = { deleting = null; vm.deleteMaster(m.id) }, onClose = { deleting = null })
    }
    loaded?.masters?.firstOrNull { it.id == enabling }?.let { m ->
        EnableDialog(
            vm.gateway, m.id, m.name,
            onClose = { enabling = null },
            onEnabled = { row -> enabling = null; vm.enabled(row) },
            onError = vm::toast,
        )
    }
}

/** B10: exact alarms are never requested automatically; [onAllow] opens the system page. */
@Composable
private fun ExactAlarmBanner(onAllow: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().testTag("exact-alarm-banner"),
        color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                ScheduleCopy.EXACT_ALARMS_OFF, Modifier.weight(1f).testTag("exact-alarm-banner-text"),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onAllow, modifier = Modifier.testTag("exact-alarm-allow")) { Text(ScheduleCopy.ALLOW) }
        }
    }
}

private fun openExactAlarmSettings(context: Context) {
    try {
        context.startActivity(exactAlarmSettingsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Log.w("Schedules", "no exact-alarm settings activity", e)
    } catch (e: SecurityException) {
        Log.w("Schedules", "exact-alarm settings activity refused", e)
    }
}

private fun LazyListScope.heading(tag: String, text: String) {
    item(key = "h:$tag") {
        Text(text, Modifier.padding(top = 8.dp).testTag(tag), style = MaterialTheme.typography.titleSmall)
    }
}

private fun LazyListScope.runtimes(
    l: SchedulesLoad.Loaded,
    onOpen: (String) -> Unit,
    vm: SchedulesViewModel,
    onCancel: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    heading("schedules-runtimes", ScheduleCopy.RUNTIMES_HEADING)
    if (l.runtimes.isEmpty()) item(key = "runtimes-empty") {
        Text(
            ScheduleCopy.NO_RUNTIMES, Modifier.testTag("runtimes-empty"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    items(l.runtimes, key = { "r:${it.id}" }) { r ->
        RuntimeCard(r, l.zone, onOpen) { a ->
            when (a) {
                RuntimeAction.PAUSE -> vm.pause(r)
                RuntimeAction.RESUME -> vm.resume(r)
                RuntimeAction.DECIDE -> vm.decide(r)
                RuntimeAction.CANCEL -> onCancel(r.id)
                RuntimeAction.REMOVE -> onRemove(r.id)
            }
        }
    }
}

/** The next start in the Runtime's own zone, named when it is not the phone's (`RuntimeScheduleList.nextStart`). */
private fun nextStartText(r: RuntimeScheduleView, zone: ZoneId): String {
    val at = r.nextFireAt
    if (at == null || r.status !in RuntimeScheduleStatus.LIVE) return ScheduleCopy.NO_NEXT_START
    val own = runCatching { ZoneId.of(r.zone) }.getOrDefault(zone)
    return formatInZone(at, own) + if (own.id != zone.id) " ${own.id}" else ""
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuntimeCard(r: RuntimeScheduleView, zone: ZoneId, onOpen: (String) -> Unit, onAction: (RuntimeAction) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val actions = runtimeActions(r)
    Card(Modifier.fillMaxWidth().clickable { onOpen(r.id) }.testTag("runtime-row:${r.id}")) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(r.label, Modifier.testTag("runtime-label:${r.id}"), style = MaterialTheme.typography.titleMedium)
                    Text(r.name, Modifier.testTag("runtime-name:${r.id}"), style = MaterialTheme.typography.titleMedium)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(statusLabel(r.status), Modifier.testTag("runtime-status:${r.id}"), style = MaterialTheme.typography.bodyMedium)
                    if (r.needsAttention.any) NeedsAttentionPill(r.id)
                }
                if (r.needsAttention.any) {
                    Text(
                        needsAttentionText(r.needsAttention), Modifier.testTag("needs-attention-text:${r.id}"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    ScheduleCopy.nextStart(nextStartText(r, zone)), Modifier.testTag("runtime-next:${r.id}"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (actions.isNotEmpty()) Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("runtime-menu:${r.id}")) {
                    Icon(Icons.Default.MoreVert, contentDescription = ScheduleCopy.MORE_ACTIONS)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    actions.forEach { a ->
                        DropdownMenuItem(
                            text = { Text(a.label) },
                            onClick = { menu = false; onAction(a) },
                            modifier = Modifier.testTag("runtime-action:${r.id}:${a.tag}"),
                        )
                    }
                }
            }
        }
    }
}

/** Warning-coloured pill with words, never an icon alone (`NeedsAttentionPill.tsx`). */
@Composable
private fun NeedsAttentionPill(id: String) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer, shape = RoundedCornerShape(50)) {
        Text(
            ScheduleCopy.NEEDS_ATTENTION, Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("needs-attention:$id"),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium,
        )
    }
}

private fun LazyListScope.masters(
    l: SchedulesLoad.Loaded,
    onEnable: (String) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    heading("masters-list", ScheduleCopy.MASTERS_HEADING)
    if (l.masters.isEmpty()) item(key = "masters-empty") {
        Text(
            ScheduleCopy.NO_MASTERS, Modifier.testTag("masters-empty"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    items(l.masters, key = { "m:${it.id}" }) { m -> MasterCard(m, onEnable, onEdit, onDelete) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MasterCard(m: MasterRow, onEnable: (String) -> Unit, onEdit: (String) -> Unit, onDelete: (String) -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("master-row:${m.id}")) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(m.name, Modifier.testTag("master-name:${m.id}"), style = MaterialTheme.typography.titleMedium)
            Text(
                ScheduleCopy.masterMeta(m.revision, m.recurrenceText), Modifier.testTag("master-meta:${m.id}"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onEnable(m.id) }, modifier = Modifier.testTag("master-enable:${m.id}"),
                ) { Text(ScheduleCopy.ENABLE_SCHEDULE) }
                OutlinedButton(onClick = { onEdit(m.id) }, modifier = Modifier.testTag("master-edit:${m.id}")) { Text(ScheduleCopy.EDIT) }
                OutlinedButton(
                    onClick = { onDelete(m.id) }, modifier = Modifier.testTag("master-delete:${m.id}"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(ScheduleCopy.DELETE) }
            }
            m.liveRuntimeLabel?.let { label ->
                Text(
                    ScheduleCopy.liveOn(label), Modifier.testTag("master-live:${m.id}"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
