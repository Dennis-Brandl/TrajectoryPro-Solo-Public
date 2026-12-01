package com.trajectorypro.solo.schedule.ui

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.scheduling.recurrence.describeRecurrence
import com.trajectorypro.solo.scheduling.store.ItemRunStatus
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleStatus
import com.trajectorypro.solo.scheduling.store.ScheduleEventRow
import com.trajectorypro.solo.scheduling.views.OccurrenceRunView
import com.trajectorypro.solo.scheduling.views.OccurrenceView
import com.trajectorypro.solo.scheduling.views.RuntimeItemView
import com.trajectorypro.solo.scheduling.views.RuntimeScheduleDetail
import com.trajectorypro.solo.scheduling.views.eventText
import java.time.ZoneId

/** One readable column on a tablet; a phone uses its full width. */
private val MAX_CONTENT_WIDTH = 720.dp
/** How far each chain level is indented (the reference's 1.5rem). */
private val INDENT = 24.dp

/**
 * One Runtime Schedule in one column (Commander's `RuntimeScheduleDetail`, XO's `schedules.$runtimeId` phone
 * layout): the header and its controls, the item tree with Disable, the occurrences with their item runs, and the
 * event log. A run label opens [onOpenRun] while the run is live and [onOpenHistory] once it has ended.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuntimeDetailScreen(
    vm: RuntimeDetailViewModel,
    onBack: () -> Unit,
    onOpenRun: (instanceId: String) -> Unit,
    onOpenHistory: (historyId: String) -> Unit,
) {
    val load by vm.load.collectAsStateWithLifecycle()
    val resume by vm.resume.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val busyItem by vm.busyItem.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var cancelling by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(vm) { vm.toastFlow.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    LaunchedEffect(vm) {
        vm.linkFlow.collect {
            when (it) {
                is RunLink.Live -> onOpenRun(it.instanceId)
                is RunLink.Record -> onOpenHistory(it.historyId)
            }
        }
    }
    LaunchedEffect(vm) { vm.goneFlow.collect { onBack() } }

    val loaded = load as? RuntimeDetailLoad.Loaded
    Column(Modifier.fillMaxSize().testTag("screen:schedule-runtime")) {
        TopAppBar(
            title = {
                Text(loaded?.detail?.view?.label ?: ScheduleCopy.RUNTIMES_HEADING, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("schedule-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = ScheduleCopy.BACK_TO_RUNTIMES)
                }
            },
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            when (val l = load) {
                RuntimeDetailLoad.Loading -> Text(ScheduleCopy.LOADING, Modifier.padding(16.dp))
                RuntimeDetailLoad.Missing -> Text(ScheduleCopy.RUNTIME_UNAVAILABLE, Modifier.padding(16.dp).testTag("runtime-missing"))
                RuntimeDetailLoad.Failed -> Text(ScheduleCopy.LOAD_FAILED, Modifier.padding(16.dp).testTag("runtime-error"))
                is RuntimeDetailLoad.Loaded -> Detail(
                    l.detail, l.zone, busy, busyItem, vm,
                    onCancel = { cancelling = true }, onRemove = { removing = true },
                )
            }
        }
    }

    if (loaded != null) {
        val v = loaded.detail.view
        resume?.let { ask ->
            ResumeDialog(
                v.label, v.name, loaded.zone, ask.preview, ask.outage, ask.notice, vm.now(), busy,
                onConfirm = vm::confirmResume, onClose = vm::closeResume,
            )
        }
        if (cancelling && v.status in RuntimeScheduleStatus.LIVE) {
            CancelScheduleDialog(v.label, v.name, busy = busy, onConfirm = { reason -> vm.cancel(reason) { cancelling = false } }, onClose = { cancelling = false })
        }
        if (removing && v.removable) {
            RemoveScheduleDialog(v.label, v.name, onConfirm = { removing = false; vm.remove() }, onClose = { removing = false })
        }
    }
}

@Composable
private fun Detail(
    d: RuntimeScheduleDetail,
    zone: ZoneId,
    busy: Boolean,
    busyItem: String?,
    vm: RuntimeDetailViewModel,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
) {
    val live = d.view.status in RuntimeScheduleStatus.LIVE
    val anyDismissable = d.occurrences.any { o -> o.runs.any { it.needsAttention } }
    LazyColumn(
        Modifier.fillMaxSize().widthIn(max = MAX_CONTENT_WIDTH).testTag("runtime-detail"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        item(key = "header") { Header(d, zone) }
        item(key = "controls") { Controls(d, busy, vm, onCancel, onRemove) }
        item(key = "h:tree") { SectionHeading(ScheduleCopy.WORKFLOWS) }
        item(key = "tree") { ItemTree(d.items, canControl = live, busyItem = busyItem, onToggle = vm::toggle) }
        item(key = "h:occurrences") { SectionHeading(ScheduleCopy.OCCURRENCES) }
        if (d.occurrences.isEmpty()) {
            item(key = "occurrences-empty") { Muted(ScheduleCopy.NO_OCCURRENCES, Modifier.testTag("occurrences-empty")) }
        } else if (anyDismissable) {
            item(key = "dismiss-all") {
                OutlinedButton(onClick = { vm.dismiss(null) }, modifier = Modifier.testTag("dismiss-all")) { Text(ScheduleCopy.DISMISS_ALL) }
            }
        }
        items(d.occurrences, key = { "o:${it.id}" }) { o -> OccurrenceCard(o, zone, onOpen = vm::openRun, onDismiss = { vm.dismiss(listOf(it)) }) }
        item(key = "h:events") { SectionHeading(ScheduleCopy.EVENT_LOG) }
        item(key = "events") { EventLog(d.events, zone) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(d: RuntimeScheduleDetail, zone: ZoneId) {
    val v = d.view
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(ScheduleCopy.runtimeTitle(v.label, v.name), Modifier.testTag("runtime-title"), style = MaterialTheme.typography.titleLarge)
            Text(
                statusLabel(v.status), Modifier.testTag("runtime-status"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (v.needsAttention.any) AttentionPill()
        }
        Muted(ScheduleCopy.recurrenceLine(describeRecurrence(d.recurrence, zone), v.zone), Modifier.testTag("runtime-recurrence"))
        val next = v.nextFireAt?.takeIf { v.status in RuntimeScheduleStatus.LIVE }
        Text(
            ScheduleCopy.nextStart(next?.let { formatInZone(it, zone) } ?: ScheduleCopy.NO_NEXT_START), Modifier.testTag("runtime-next"),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (v.needsAttention.any) {
            Text(
                needsAttentionText(v.needsAttention), Modifier.testTag("needs-attention-text"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary,
            )
        }
        if (v.masterChanged) Muted(ScheduleCopy.MASTER_CHANGED, Modifier.testTag("master-changed"))
    }
}

/** Warning-coloured pill with words, never an icon alone (`NeedsAttentionPill.tsx`). */
@Composable
private fun AttentionPill() {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer, shape = RoundedCornerShape(50)) {
        Text(
            ScheduleCopy.NEEDS_ATTENTION, Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("needs-attention"),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium,
        )
    }
}

/** `ScheduleControls` for a live Runtime; an ended one that may leave the list offers Remove. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(d: RuntimeScheduleDetail, busy: Boolean, vm: RuntimeDetailViewModel, onCancel: () -> Unit, onRemove: () -> Unit) {
    val v = d.view
    val active = v.status == RuntimeScheduleStatus.ACTIVE
    val paused = v.status == RuntimeScheduleStatus.PAUSED
    if (!active && !paused && !v.removable) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (active) ControlButton("control-pause", ScheduleCopy.PAUSE, ScheduleCopy.pauseFor(v.label), !busy) { vm.pause() }
        if (paused) ControlButton("control-resume", ScheduleCopy.RESUME, ScheduleCopy.resumeFor(v.label), !busy) { vm.startResume(outage = false) }
        if (active && v.needsAttention.missedWindow) {
            ControlButton("control-decide", ScheduleCopy.DECIDE_MISSED, ScheduleCopy.decideMissedFor(v.label), !busy) { vm.startResume(outage = true) }
        }
        if (active || paused) ControlButton("control-cancel", ScheduleCopy.CANCEL, ScheduleCopy.cancelFor(v.label), true, destructive = true, onClick = onCancel)
        if (v.removable) ControlButton("control-remove", ScheduleCopy.REMOVE, ScheduleCopy.removeFor(v.label), !busy, destructive = true, onClick = onRemove)
    }
}

@Composable
private fun ControlButton(tag: String, text: String, description: String, enabled: Boolean, destructive: Boolean = false, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = description }.testTag(tag),
        colors = if (destructive) ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.outlinedButtonColors(),
    ) { Text(text) }
}

@Composable
private fun SectionHeading(text: String) {
    Text(text, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun Muted(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Chip(text: String, tag: String, color: Color, contentColor: Color) {
    Surface(shape = MaterialTheme.shapes.small, color = color, contentColor = contentColor) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 2.dp).testTag(tag), style = MaterialTheme.typography.labelMedium)
    }
}

/** `ScheduleItemTree.tsx`: the frozen start list and its chains, indented by depth. Disable stays until re-enabled (§7.2). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ItemTree(items: List<RuntimeItemView>, canControl: Boolean, busyItem: String?, onToggle: (RuntimeItemView) -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("runtime-tree")) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            items.forEachIndexed { n, it ->
                if (n > 0) HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(start = INDENT * it.depth).heightIn(min = 48.dp).padding(vertical = 6.dp).testTag("item:${it.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FlowRow(
                        Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            it.name, Modifier.testTag("item-name:${it.id}"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                            textDecoration = if (it.disabled) TextDecoration.LineThrough else null,
                            color = if (it.disabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            ScheduleCopy.version(it.version), Modifier.testTag("item-version:${it.id}"),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Chip(it.state, "item-state:${it.id}", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                        it.triggerOn?.let { on ->
                            Text(
                                ScheduleCopy.triggerAfter(on), Modifier.testTag("item-trigger:${it.id}"),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (it.newerVersion) {
                            Chip(ScheduleCopy.NEWER_VERSION, "item-newer:${it.id}", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        if (it.disabled) {
                            Chip(ScheduleCopy.DISABLED, "item-disabled:${it.id}", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (canControl) {
                        val description = ScheduleCopy.toggleFor(it.disabled, it.name)
                        OutlinedButton(
                            onClick = { onToggle(it) }, enabled = busyItem != it.id,
                            modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = description }.testTag("item-disable:${it.id}"),
                        ) { Text(if (it.disabled) ScheduleCopy.REENABLE else ScheduleCopy.DISABLE) }
                    }
                }
            }
        }
    }
}

/** One row of `OccurrenceList.tsx`: the occurrence and each item's outcome. Failed and lost runs can be dismissed; there is no Retry. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OccurrenceCard(o: OccurrenceView, zone: ZoneId, onOpen: (OccurrenceRunView) -> Unit, onDismiss: (String) -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("occurrence:${o.id}")) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(ScheduleCopy.occurrence(o.number), Modifier.testTag("occurrence-title:${o.id}"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Muted(formatInZone(o.scheduledAt, zone), Modifier.testTag("occurrence-at:${o.id}"))
                Text(
                    ScheduleCopy.ORIGIN[o.origin] ?: o.origin, Modifier.testTag("occurrence-origin:${o.id}"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            o.runs.forEach { r -> ItemRunRow(r, onOpen, onDismiss) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ItemRunRow(r: OccurrenceRunView, onOpen: (OccurrenceRunView) -> Unit, onDismiss: (String) -> Unit) {
    val name = r.itemName.ifEmpty { ScheduleCopy.REMOVED_ITEM }
    val status = ScheduleCopy.RUN_STATUS[r.status] ?: r.status
    Row(Modifier.fillMaxWidth().padding(start = 16.dp).testTag("item-run:${r.id}"), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(
            Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, Modifier.testTag("item-run-name:${r.id}"), style = MaterialTheme.typography.bodyMedium)
            r.runtimeLabel?.let { label ->
                if (r.instanceId != null) {
                    Text(
                        label,
                        Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { onOpen(r) }.testTag("run-link:${r.id}").wrapContentHeight(),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline,
                    )
                } else {
                    Text(label, Modifier.testTag("run-link:${r.id}"), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text(
                status, Modifier.testTag("item-run-status:${r.id}"), style = MaterialTheme.typography.bodyMedium,
                color = if (r.needsAttention) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            r.finalState?.let { Muted(it, Modifier.testTag("item-run-final:${r.id}")) }
            r.detail?.let { Muted(it, Modifier.testTag("item-run-detail:${r.id}")) }
        }
        if (r.needsAttention && r.status in DISMISSABLE) {
            val description = ScheduleCopy.dismissFor(name, status)
            OutlinedButton(
                onClick = { onDismiss(r.id) },
                modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = description }.testTag("dismiss:${r.id}"),
            ) { Text(ScheduleCopy.DISMISS) }
        }
    }
}

private val DISMISSABLE = setOf(ItemRunStatus.FAILED_TO_START, ItemRunStatus.LOST)

/** `ScheduleEventLog.tsx`: newest first, in plain words, times in the Runtime's zone. */
@Composable
private fun EventLog(events: List<ScheduleEventRow>, zone: ZoneId) {
    if (events.isEmpty()) {
        Muted(ScheduleCopy.NO_EVENTS, Modifier.testTag("event-log"))
        return
    }
    Card(Modifier.fillMaxWidth().testTag("event-log")) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            events.forEachIndexed { n, e ->
                if (n > 0) HorizontalDivider()
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(
                        formatInZone(e.at, zone), Modifier.testTag("event-at:${e.id}"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(eventText(e, zone), Modifier.testTag("event-text:${e.id}"), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
