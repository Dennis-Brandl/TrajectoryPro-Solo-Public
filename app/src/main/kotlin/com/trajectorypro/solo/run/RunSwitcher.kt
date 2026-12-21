package com.trajectorypro.solo.run

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** In a test tag, the step-row part of a run entry (a run with no waiting user step). */
internal const val RUN_ENTRY = "run"

/** A switcher entry's words: `{stepName} · {runtimeLabel}` (design call P14). */
fun switchLabel(t: SwitchTarget): String = "${t.stepName} · ${t.runtimeLabel}"

/**
 * The switcher (second phone pass): always the place on screen (a waiting step, or a run with none: [stepRowId]
 * null), `‹` and `›` either side for the place before and after it in [waiting] (wrapping round, the same as a
 * swipe), and `n of m`. A tap on the middle lists every place to jump to one. Draws nothing while this is the only
 * place.
 *
 * [onSelect] decides what an entry does: a step of the same run is selected in place, another run's is navigated to
 * (Task 7 ruling — the route stays the source of the run).
 */
@Composable
internal fun RunSwitcher(
    waiting: List<SwitchTarget>,
    instanceId: String,
    stepRowId: String?,
    previous: SwitchTarget?,
    next: SwitchTarget?,
    onSelect: (SwitchTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val index = waiting.indexOfFirst { it.instanceId == instanceId && it.stepRowId == stepRowId }
    if (waiting.size < 2 || index < 0) return
    val current = waiting[index]
    var open by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("switcher"), verticalAlignment = Alignment.CenterVertically) {
        SwitchArrow(previous, Icons.AutoMirrored.Filled.KeyboardArrowLeft, RunCopy.SWITCH_PREVIOUS, "switch-previous", onSelect)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            TextButton(
                onClick = { open = true },
                modifier = Modifier.testTag("switcher-current").semantics {
                    contentDescription = RunCopy.switcherDescription(switchLabel(current), index + 1, waiting.size)
                },
            ) {
                Text(
                    switchLabel(current), Modifier.weight(1f, fill = false).testTag("switcher-current-label"),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    RunCopy.switcherPosition(index + 1, waiting.size),
                    Modifier.padding(start = 8.dp).testTag("switcher-position"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (t in waiting) {
                    val here = t === current
                    DropdownMenuItem(
                        text = { Text(switchLabel(t), Modifier.testTag("switch-label:${t.instanceId}:${t.stepRowId ?: RUN_ENTRY}"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { open = false; if (!here) onSelect(t) },
                        leadingIcon = { if (here) Icon(Icons.Default.Check, contentDescription = RunCopy.YOU_ARE_HERE) else Box(Modifier.size(24.dp)) },
                        modifier = Modifier.testTag("switch:${t.instanceId}:${t.stepRowId ?: RUN_ENTRY}"),
                    )
                }
            }
        }
        SwitchArrow(next, Icons.AutoMirrored.Filled.KeyboardArrowRight, RunCopy.SWITCH_NEXT, "switch-next", onSelect)
    }
}

@Composable
private fun SwitchArrow(
    target: SwitchTarget?,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    tag: String,
    onSelect: (SwitchTarget) -> Unit,
) {
    IconButton(onClick = { target?.let(onSelect) }, enabled = target != null, modifier = Modifier.size(32.dp).testTag(tag)) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(20.dp))
    }
}
