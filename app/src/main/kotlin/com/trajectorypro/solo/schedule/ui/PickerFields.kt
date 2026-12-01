// Solo (Plan 8): Material date and time pickers for the Master Schedule editor. Each typed date or time field keeps
// its text entry (R16) and gains a trailing button that opens the picker; the picker writes the same wire text the
// field holds (`yyyy-MM-dd`, `HH:mm`).

package com.trajectorypro.solo.schedule.ui

import android.text.format.DateFormat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Locale

/** A typed `yyyy-MM-dd` as a date, or null when it is not one yet. */
fun parseTypedDate(typed: String): LocalDate? = runCatching { LocalDate.parse(typed.trim()) }.getOrNull()

/** The DatePicker's selection (UTC midnight millis) for [date]. */
fun pickerMillis(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

/** The DatePicker's selection (UTC midnight millis) as `yyyy-MM-dd`. */
fun pickedDate(millis: Long): String = java.time.Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()

/** A time as the editor's `HH:mm`. */
fun pickedTime(hour: Int, minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", hour, minute)

/** Material's "schedule" clock (the core icon set has no clock). */
private val ClockIcon: ImageVector by lazy {
    ImageVector.Builder("Clock", 24.dp, 24.dp, 24f, 24f).addPath(
        addPathNodes(
            "M11.99,2C6.47,2 2,6.48 2,12s4.47,10 9.99,10C17.52,22 22,17.52 22,12S17.52,2 11.99,2zM12,20c-4.42,0 -8,-3.58 " +
                "-8,-8s3.58,-8 8,-8 8,3.58 8,8 -3.58,8 -8,8zM12.5,7H11v6l5.25,3.15 0.75,-1.23 -4.5,-2.67z",
        ),
        fill = SolidColor(Color.Black),
    ).build()
}

/**
 * A field's trailing calendar button: opens a date picker on [date] (today when it is not a date yet) and gives
 * the picked day as `yyyy-MM-dd`. Tagged [tag]; the dialog is `date-picker`, its buttons `date-picker-ok` / `-cancel`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DatePickButton(date: String, today: LocalDate, onPick: (String) -> Unit, tag: String, enabled: Boolean = true) {
    var open by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag(tag)) {
        Icon(Icons.Filled.DateRange, contentDescription = ScheduleCopy.PICK_DATE)
    }
    if (!open) return
    val state = rememberDatePickerState(initialSelectedDateMillis = pickerMillis(parseTypedDate(date) ?: today))
    DatePickerDialog(
        onDismissRequest = { open = false },
        confirmButton = {
            TextButton(
                onClick = { open = false; state.selectedDateMillis?.let { onPick(pickedDate(it)) } },
                enabled = state.selectedDateMillis != null, modifier = Modifier.testTag("date-picker-ok"),
            ) { Text(ScheduleCopy.OK) }
        },
        dismissButton = {
            TextButton(onClick = { open = false }, modifier = Modifier.testTag("date-picker-cancel")) { Text(ScheduleCopy.CANCEL) }
        },
    ) {
        DatePicker(state, Modifier.testTag("date-picker"))
    }
}

/**
 * A field's trailing clock button: opens a time picker on [time] (06:00 when it is not a time yet) in the phone's
 * 12/24-hour setting, and gives the picked time as `HH:mm`. Tagged [tag]; the dialog is `time-picker`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimePickButton(time: String, onPick: (String) -> Unit, tag: String, enabled: Boolean = true) {
    var open by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag(tag)) {
        Icon(ClockIcon, contentDescription = ScheduleCopy.PICK_TIME)
    }
    if (!open) return
    val start = normaliseTime(time)?.let { LocalTime.parse(it) } ?: LocalTime.of(6, 0)
    val state = rememberTimePickerState(start.hour, start.minute, is24Hour = DateFormat.is24HourFormat(LocalContext.current))
    AlertDialog(
        onDismissRequest = { open = false },
        confirmButton = {
            TextButton(onClick = { open = false; onPick(pickedTime(state.hour, state.minute)) }, modifier = Modifier.testTag("time-picker-ok")) {
                Text(ScheduleCopy.OK)
            }
        },
        dismissButton = {
            TextButton(onClick = { open = false }, modifier = Modifier.testTag("time-picker-cancel")) { Text(ScheduleCopy.CANCEL) }
        },
        text = { TimePicker(state, Modifier.testTag("time-picker")) },
    )
}
