package com.trajectorypro.solo.run

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.WhereItem

/**
 * From this width "Where you are" is a side panel beside the form instead of a bottom sheet. FormKit H.9 says
 * 1280 dp, which a 10-inch tablet (about 1280 x 800 dp) never reaches once the system bars are taken off (tablet
 * pass: only the menu showed). Solo uses Material's expanded width, 840 dp: a tablet in landscape gets the panel.
 */
val WHERE_PANEL_MIN_WIDTH: Dp = 840.dp
private val PANEL_WIDTH = 320.dp

/** "Where you are" as a modal bottom sheet (below [WHERE_PANEL_MIN_WIDTH]); it reads only while open. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhereYouAreSheet(vm: RunViewModel, stepRowId: String, runtimeLabel: String, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().testTag("where-sheet")) { WhereYouAreContent(vm, stepRowId, runtimeLabel) }
    }
}

/** "Where you are" as a side panel (at [WHERE_PANEL_MIN_WIDTH] and up). */
@Composable
internal fun WhereYouArePanel(vm: RunViewModel, stepRowId: String, runtimeLabel: String, modifier: Modifier = Modifier) {
    Surface(modifier.width(PANEL_WIDTH).fillMaxHeight().testTag("where-panel"), tonalElevation = 1.dp) {
        Column(Modifier.verticalScroll(rememberScrollState())) { WhereYouAreContent(vm, stepRowId, runtimeLabel) }
    }
}

@Composable
private fun WhereYouAreContent(vm: RunViewModel, stepRowId: String, runtimeLabel: String) {
    val load by remember(vm, stepRowId) { vm.whereYouAre(stepRowId) }.collectAsStateWithLifecycle(WhereLoad.Loading)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(RunCopy.whereTitle(runtimeLabel), Modifier.testTag("where-title"), style = MaterialTheme.typography.titleMedium)
        when (val l = load) {
            WhereLoad.Loading -> Text(
                RunCopy.WHERE_LOADING,
                Modifier.testTag("where-loading").semantics { liveRegion = LiveRegionMode.Polite },
            )
            WhereLoad.Unavailable -> Text(RunCopy.WHERE_FAILED, Modifier.testTag("where-failed"))
            is WhereLoad.Loaded -> l.items.forEach { WhereRow(it) }
        }
    }
}

/** Pilot's icons: ✓ done, ● current, ◐ active, ✕ problem, ○ to do. */
private fun iconOf(item: WhereItem): String = when {
    item.current -> "●"
    item.state == StepState.COMPLETED -> "✓"
    item.state == StepState.ERRORED || item.state == StepState.ABORTED -> "✕"
    item.state == "IDLE" || item.state == StepState.CANCELLED -> "○"
    else -> "◐"
}

@Composable
private fun WhereRow(item: WhereItem) {
    val word = if (item.current) RunCopy.YOU_ARE_HERE else stepStateWord(item.state)
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { if (item.current) stateDescription = RunCopy.YOU_ARE_HERE },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(iconOf(item), color = if (item.current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                Modifier.testTag("where-name:${item.stepOid}"),
                fontWeight = if (item.current) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                word,
                Modifier.testTag("where-state:${item.stepOid}"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
