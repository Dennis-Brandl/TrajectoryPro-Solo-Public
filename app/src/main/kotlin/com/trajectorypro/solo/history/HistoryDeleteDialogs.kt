package com.trajectorypro.solo.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// History's delete dialogs (design 2026-12-19): confirm one record, "Delete older records", and the failure message.

const val DELETE_ONE = "Delete this record? This cannot be undone."
const val DELETE_OLDER = "Delete older records"
const val DELETE_FAILED = "Could not delete. Nothing was removed."
const val DELETE_PARTLY_FAILED = "Could not delete everything. Some records were removed."
const val COUNT_FAILED = "Could not count the records."

/** How far back "Delete older records" starts: records finished before today minus this many days. */
const val OLDER_DEFAULT_DAYS = 30L

private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy")

/** `1 Nov 2026`. */
fun olderDayText(day: LocalDate): String = DAY.format(day)

/** The date dialog's line for [count] matching records finished before [day]. */
fun olderCountText(count: Int, day: LocalDate): String = when (count) {
    0 -> "No records finished before ${olderDayText(day)} match the current search."
    1 -> "Delete 1 record finished before ${olderDayText(day)}? This cannot be undone."
    else -> "Delete $count records finished before ${olderDayText(day)}? This cannot be undone."
}

/** Asks before one record is deleted. [busy]: the delete is running. */
@Composable
internal fun DeleteRecordDialog(busy: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        modifier = Modifier.testTag("delete-dialog"),
        title = { Text("Delete record") },
        text = { Text(DELETE_ONE) },
        confirmButton = { TextButton(onClick = onConfirm, enabled = !busy, modifier = Modifier.testTag("delete-confirm")) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("delete-cancel")) { Text("Cancel") } },
    )
}

@Composable
internal fun DeleteErrorDialog(message: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Not deleted") },
        text = { Text(message, Modifier.testTag("delete-error")) },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("delete-error-ok")) { Text("OK") } },
    )
}

/**
 * "Delete older records": the day (changed in a date picker, never in the future), then how many records of the
 * current search finished before it. [searchKey] changes when the search does, so the count is taken again.
 * [count] returns null when the records could not be read.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeleteOlderDialog(
    today: LocalDate,
    searchKey: Any,
    busy: Boolean,
    count: suspend (LocalDate) -> Int?,
    onConfirm: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    var epochDay by rememberSaveable { mutableStateOf(today.minusDays(OLDER_DEFAULT_DAYS).toEpochDay()) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val day = LocalDate.ofEpochDay(epochDay)
    // null: still counting; -1: the read failed.
    val counted by produceState<Int?>(null, epochDay, searchKey) {
        value = null
        value = count(day) ?: -1
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        modifier = Modifier.testTag("older-dialog"),
        title = { Text(DELETE_OLDER) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Finished before", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(olderDayText(day), Modifier.testTag("older-date"), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { picking = true }, enabled = !busy, modifier = Modifier.testTag("older-change-date")) { Text("Change date") }
                Text(
                    when (val c = counted) {
                        null -> "Counting…"
                        -1 -> COUNT_FAILED
                        else -> olderCountText(c, day)
                    },
                    Modifier.testTag("older-count"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(day) }, enabled = !busy && (counted ?: 0) > 0, modifier = Modifier.testTag("older-confirm"),
            ) { Text("Delete") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("older-cancel")) { Text("Cancel") } },
    )
    if (picking) {
        // The picker works in UTC days.
        val lastMs = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= lastMs
                override fun isSelectableYear(year: Int) = year <= today.year
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        picker.selectedDateMillis?.let { epochDay = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay() }
                        picking = false
                    },
                    modifier = Modifier.testTag("older-date-ok"),
                ) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) { DatePicker(picker) }
    }
}
