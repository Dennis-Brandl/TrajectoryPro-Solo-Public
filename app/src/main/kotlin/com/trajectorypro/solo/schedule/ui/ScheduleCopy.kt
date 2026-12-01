package com.trajectorypro.solo.schedule.ui

/**
 * Every word the Schedules screens show. The source of each is MissionCommander's / MissionXO's schedule
 * components (named per group), verbatim unless the comment names the Solo change.
 */
object ScheduleCopy {
    // shell
    const val TAB = "Schedules"
    const val NEW_MASTER = "New Master Schedule"

    // SchedulesView.tsx (XO)
    const val RUNTIMES_HEADING = "Runtime Schedules"
    const val MASTERS_HEADING = "Master Schedules"
    const val LOADING = "Loading…"
    /** The app's shared load failure line (RunningScreen, HistoryScreen). */
    const val LOAD_FAILED = "Could not load this screen."

    // Solo (Plan 7, B10): the Schedules tab's banner while exact alarms are off.
    const val EXACT_ALARMS_OFF = "Exact alarms are off. Scheduled starts can be up to an hour late."
    const val ALLOW = "Allow"

    // ScheduleClockNote.tsx (Solo: the one zone is the phone's, S2)
    fun clockNote(zone: String, now: String) = "Times are in $zone, where it is now $now."

    // RuntimeScheduleList.tsx. Solo: "Use Run Once or" is gone (S10).
    const val NO_RUNTIMES = "No Runtime Schedules. Use Enable Schedule on a Master Schedule to start one."
    /** The cards variant's "Next start ({zone})": the zone is named once, in the clock note above. */
    fun nextStart(text: String) = "Next start: $text"
    const val NO_NEXT_START = "—"
    const val MORE_ACTIONS = "More actions"

    // NeedsAttentionPill.tsx
    const val NEEDS_ATTENTION = "Needs attention"

    // ScheduleControls.tsx / RemoveRuntimeSchedule.tsx
    const val PAUSE = "Pause"
    const val RESUME = "Resume"
    const val CANCEL = "Cancel"
    const val REMOVE = "Remove"
    const val PAUSE_FAILED = "Pause failed"
    const val RESUME_FAILED = "Resume failed"
    const val CANCEL_FAILED = "Cancel failed"
    const val REMOVE_FAILED = "Remove failed"

    // CancelDialog.tsx
    fun cancelTitle(label: String, name: String) = "Cancel $label \"$name\""
    const val CANCEL_BODY = "This prevents the next start and all chains that have not started. Runs already going continue."
    const val REASON = "Reason"
    const val BACK = "Back"
    const val CANCEL_CONFIRM = "Cancel Runtime Schedule"
    const val MAX_CANCEL_REASON = 2000

    // RemoveRuntimeSchedule.tsx
    fun removeTitle(label: String, name: String) = "Remove $label \"$name\" from the list?"
    const val REMOVE_BODY = "It will no longer be listed here. The History records of its runs stay."
    const val KEEP_IT = "Keep it"
    const val REMOVE_CONFIRM = "Remove from list"

    // MasterScheduleList.tsx
    const val NO_MASTERS = "No Master Schedules."
    fun masterMeta(revision: Int, recurrence: String) = "Version $revision · $recurrence"
    /** Reference b819fdb7: "Enable Recurrence" is now "Enable Schedule". */
    const val ENABLE_SCHEDULE = "Enable Schedule"
    const val EDIT = "Edit"
    const val DELETE = "Delete"
    fun deleteTitle(name: String) = "Delete \"$name\"?"
    const val DELETE_BODY = "This removes the Master Schedule. Runtime Schedules already enabled from it are not affected."
    const val DELETE_CONFIRM = "Delete Master Schedule"
    const val DELETE_FAILED = "Delete failed"
    /** Under a Master whose copy is on: Enable Schedule replaces it (reference f4066543). */
    fun liveOn(label: String) = "$label is on. Enable Schedule replaces it."

    // EnableDialog.tsx
    fun enableTitle(name: String) = "Enable schedule \"$name\"?"
    const val ENABLE_BODY = "This turns the Master Schedule into a Runtime Schedule that starts its workflows at the times below."
    const val CHECKING = "Checking…"
    const val FIRST_FIRE_TIMES = "First fire times"
    /** Solo: "In the work center's time zone ({zone})." There are no work centers; the zone is the phone's (S2). */
    fun enableZone(zone: String) = "In the phone's time zone ($zone)."
    const val WARNINGS = "Warnings"
    const val CANNOT_ENABLE = "This Master Schedule cannot be enabled yet:"
    fun problem(path: String, message: String) = "$path: $message"
    const val PREVIEW_FAILED = "Previewing Enable failed"
    const val ENABLE_FAILED = "Enable failed"
    /** EnableDialog.tsx (reference e40f542b): a copy that is on is cancelled and replaced in the same step. */
    fun replaceLive(label: String, revision: Int) =
        "$label is on. Enabling cancels it and turns on version $revision. Workflows it already started keep running."
    fun cancelAndEnable(label: String) = "Cancel $label and Enable"

    // SchedulesView.tsx (XO) toast
    fun enabled(label: String) = "Schedule enabled as $label"
    /** SchedulesPane.tsx Save and Enable. */
    fun savedAndEnabled(label: String) = "Saved and enabled as $label"

    // ScheduleControls.tsx: the outage path on an active Runtime
    const val DECIDE_MISSED = "Decide missed starts"
    fun decideMissedFor(label: String) = "Decide missed starts for $label"
    fun pauseFor(label: String) = "Pause $label"
    fun resumeFor(label: String) = "Resume $label"
    fun cancelFor(label: String) = "Cancel $label"
    fun removeFor(label: String) = "Remove $label"

    // RuntimeScheduleDetail.tsx
    const val BACK_TO_RUNTIMES = "Back to Runtime Schedules"
    const val RUNTIME_UNAVAILABLE = "Runtime Schedule unavailable"
    fun runtimeTitle(label: String, name: String) = "$label \"$name\""
    fun recurrenceLine(recurrence: String, zone: String) = "$recurrence · $zone"
    const val MASTER_CHANGED = "Master changed since Enable"
    const val WORKFLOWS = "Workflows"
    const val OCCURRENCES = "Occurrences"
    const val EVENT_LOG = "Event log"
    const val DISABLE_FAILED = "Disable failed"
    const val REENABLE_FAILED = "Re-enable failed"
    /** Solo: a run label whose run is neither live nor in History (the reference draws no link then). */
    const val RUN_NOT_FOUND = "That run is no longer available"

    // ScheduleItemTree.tsx
    const val DISABLE = "Disable"
    const val REENABLE = "Re-enable"
    const val DISABLED = "Disabled"
    const val NEWER_VERSION = "newer version available"
    fun version(v: String) = "v$v"
    fun triggerAfter(on: List<String>) = "after ${on.joinToString(" or ")}"
    fun toggleFor(disabled: Boolean, name: String) = "${if (disabled) REENABLE else DISABLE} $name"

    // OccurrenceList.tsx
    const val NO_OCCURRENCES = "No occurrences yet."
    const val DISMISS = "Dismiss"
    const val DISMISS_ALL = "Dismiss all"
    const val DISMISS_FAILED = "Dismiss failed"
    const val REMOVED_ITEM = "(removed item)"
    fun occurrence(n: Int) = "Occurrence $n"
    fun dismissFor(name: String, status: String) = "Dismiss $name ($status)"
    val RUN_STATUS: Map<String, String> = mapOf(
        "started" to "Started", "finished" to "Finished", "not_triggered" to "Not triggered", "skipped_disabled" to "Skipped (disabled)",
        "held" to "Waiting (held)", "start_requested" to "Start requested", "cancelled" to "Cancelled",
        "skipped_on_resume" to "Skipped on Resume", "failed_to_start" to "Failed to start", "lost" to "Lost",
    )
    val ORIGIN: Map<String, String> = mapOf("on_time" to "On time", "late" to "Late", "resume" to "Catch-up")

    // ScheduleEventLog.tsx
    const val NO_EVENTS = "No events yet."

    // ResumeDialog.tsx
    fun resumeTitle(outage: Boolean, label: String, name: String) = "${if (outage) "Missed starts for" else "Resume"} $label \"$name\""
    fun pausedLine(at: String, by: String?, ago: String) = "Paused $at${by?.let { " by $it" } ?: ""}, $ago ago"
    const val CHOOSE_MISSED = "Choose what happens to the starts that were missed."
    fun missedCount(count: String, range: String) = "Missed scheduled starts: $count$range"
    const val OVER_500 = "over 500"
    fun missedRange(first: String, last: String) = " ($first … $last)"
    const val START_IT = "Start it"
    const val SKIP_IT = "Skip it"
    fun startAll(count: Int, allowed: Boolean) = if (allowed) "Start all $count" else "Start all"
    fun startLatest(last: String?) = "Start only the latest${last?.let { " ($it)" } ?: ""}"
    const val SKIP_ALL = "Skip them all"
    const val START_ALL_OFF = "Start all is unavailable because more than 500 starts were missed."
    fun heldCount(n: Int) = "Chains waiting from runs that ended while paused: $n"
    fun heldFrom(fromLabel: String?, ended: String?) = " (from ${fromLabel ?: "a run"}${ended?.let { ", $it" } ?: ""})"
    fun heldEnded(finalState: String?, at: String) = "${finalState ?: "ended"} $at"
    const val APPLY = "Apply"
    /** :scheduling `resumeRuntimeSchedule`'s refusal when the count moved while the dialog was open. */
    const val COUNT_CHANGED_PREFIX = "The number of missed starts changed"

    // MasterScheduleEditor.tsx
    fun editTitle(name: String) = "Edit Master Schedule: $name"
    fun versionLine(revision: Int) = "Version $revision. Saving a change makes version ${revision + 1}."
    const val NOT_SAVED = "This Master Schedule was not saved:"
    const val SAVE_WARNINGS = "Warnings. You can still save; Enable will refuse these until they are fixed:"
    const val NAME = "Name"
    const val DESCRIPTION = "Description"
    const val RECURRENCE = "Recurrence"
    const val WORKFLOWS_TO_START = "Workflows to start"
    const val ADD_WORKFLOW = "Add workflow"
    const val SAVE = "Save"
    const val DISCARD_ASK = "Discard your changes to this Master Schedule?"
    /** Solo: the reference asks with `window.confirm` (OK / Cancel); the phone's dialog names its two choices. */
    const val DISCARD = "Discard"
    const val KEEP_EDITING = "Keep editing"
    fun savedWithWarnings(n: Int) = "Saved with $n warning${if (n == 1) "" else "s"}. Enable will refuse what they describe."
    const val SAVE_FAILED = "Saving the Master Schedule failed"
    /** Solo: "Loading the work center workflows failed"; the picker reads the library. */
    const val OPTIONS_FAILED = "Loading the library workflows failed"
    /** SchedulesPane.tsx's toast after a save. */
    fun saved(name: String) = "Saved \"$name\""
    /** MasterScheduleEditor.tsx (reference e40f542b): saves (asking why, as Save does), then enables. */
    const val SAVE_AND_ENABLE = "Save and Enable"

    // ChangeReasonDialog.tsx
    fun saveVersion(v: Int) = "Save version $v"
    const val REASON_BODY = "Say why. The reason is kept in the change history with the time and your name."
    const val REASON_LABEL = "Reason for the change"
    const val BACK_TO_EDITING = "Back to editing"

    // RecurrenceForm.tsx (Solo: no Manual pattern, S10)
    val PATTERNS: List<Pair<String, String>> = listOf(
        "once" to "Once", "interval" to "Fixed delay", "daily" to "Daily", "weekly" to "Weekly", "monthly" to "Monthly", "yearly" to "Yearly",
    )
    val WEEKDAYS: List<Pair<String, String>> = listOf(
        "mon" to "Mon", "tue" to "Tue", "wed" to "Wed", "thu" to "Thu", "fri" to "Fri", "sat" to "Sat", "sun" to "Sun",
    )
    val ORDINALS: List<Pair<String, String>> = listOf("first", "second", "third", "fourth", "last").map { it to it }
    val DAY_NAMES: List<Pair<String, String>> = listOf(
        "mon" to "Monday", "tue" to "Tuesday", "wed" to "Wednesday", "thu" to "Thursday", "fri" to "Friday", "sat" to "Saturday",
        "sun" to "Sunday", "day" to "day", "weekday" to "weekday", "weekendDay" to "weekend day",
    )
    val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    const val PATTERN = "Pattern"
    /** Solo: the reference's one "Date and time" (datetime-local) is a date field and a time field on the phone. */
    const val DATE_AND_TIME = "Date and time"
    const val DATE = "Date"
    const val TIME = "Time"
    const val PICK_DATE = "Pick a date"
    const val PICK_TIME = "Pick a time"
    const val OK = "OK"
    const val DATE_HINT = "2026-11-09"
    const val TIME_HINT = "06:00"
    const val EVERY = "Every"
    const val UNIT = "Unit"
    const val MINUTES = "Minutes"
    const val HOURS = "Hours"
    const val START_AT = "Start at"
    const val EVERY_N_DAYS = "Every N days"
    const val NUMBER_OF_DAYS = "Number of days"
    const val EVERY_WEEKDAY = "Every weekday"
    const val RECUR_EVERY = "Recur every"
    const val WEEKS_BETWEEN = "Weeks between"
    const val WEEKS_ON = "week(s) on"
    const val MONTHS_BETWEEN = "Months between"
    const val YEARS_BETWEEN = "Years between"
    const val MONTH_UNIT = "month(s)"
    const val YEAR_UNIT = "year(s)"
    const val MONTH = "Month"
    const val ON_DAY = "On day"
    const val DAY_OF_MONTH = "Day of month"
    const val ON_THE = "On the"
    const val ORDINAL = "Ordinal"
    const val WEEKDAY = "Weekday"
    const val TIMES = "Times"
    const val NEW_TIME = "New time"
    const val ADD_TIME = "Add time"
    /** Solo (R16): the reference's time input cannot hold a bad time, so it has no message for one. */
    const val TIME_FORMAT = "Use HH:mm, for example 06:00."
    fun removeTime(t: String) = "Remove $t"
    const val RANGE = "Range"
    const val START_DATE = "Start date"
    const val NO_END = "No end"
    const val END_AFTER = "End after"
    const val NUMBER_OF_OCCURRENCES = "Number of occurrences"
    const val OCCURRENCES_UNIT = "occurrences"
    const val END_BY = "End by"
    const val END_DATE = "End date"
    /** Solo: the reference's "Next fire times" is the plan's "Next starts" (spec §8.1's wording for a start). */
    const val NEXT_STARTS = "Next starts"
    const val NO_PREVIEW = "No preview yet"
    fun noUpcoming(zone: String) = "No upcoming times: they have already passed in $zone."
    // (the zone line under the preview is [enableZone]: "In the phone's time zone ({zone}).")

    // ScheduleItemEditor.tsx
    const val NOT_CHOSEN = "(not chosen)"
    const val NEW_WORKFLOW = "New workflow"
    fun workflowItem(name: String) = "Workflow $name"
    fun moveUp(name: String) = "Move $name up"
    fun moveDown(name: String) = "Move $name down"
    fun removeItem(name: String) = "Remove $name"
    const val UP = "Up"
    const val DOWN = "Down"
    const val WORKFLOW = "Workflow"
    const val CHOOSE_WORKFLOW = "Choose a workflow"
    const val FILTER_WORKFLOWS = "Type to filter…"
    /** Solo: "No workflows in this work center". */
    const val NO_WORKFLOWS = "No workflows in the library"
    /** :scheduling Enable's WORKFLOW_NEEDS_V2 message (S1): why a Needs-v2 workflow cannot be chosen. */
    fun needsV2(name: String) = "\"$name\" needs Mission Solo version 2."
    const val VERSION = "Version"
    const val RESOLVE_AT_ENABLE = "Resolve at Enable (recommended)"
    fun versionOption(version: String, state: String) = "$version ($state)"
    fun versionNotFound(version: String) = "$version (not found)"
    fun pinnedNotFound(version: String, name: String) =
        "Version $version of \"$name\" was not found. Enable will refuse it until it is added again."
    fun pinnedUnusable(version: String, name: String, state: String) = "Version $version of \"$name\" is $state. Enable will refuse it."
    const val ENDS_AS = "Start this when the earlier workflow ends as"
    const val STARTING_VALUES = "Starting values"
    const val ADD_CHAINED = "Add chained workflow"
    fun addChainedTo(name: String) = "Add chained workflow to $name"

    // ValueSourceField.tsx
    val KIND_LABEL: List<Pair<String, String>> = listOf(
        "value" to "Fixed value", "trigger" to "From triggering run", "occurrence.date" to "Scheduled date",
        "occurrence.datetime" to "Scheduled date and time", "occurrence.number" to "Slot number", "template" to "Template",
    )
    fun sourceFor(id: String) = "Source for $id"
    fun valueFor(id: String) = "Value for $id"
    fun triggerValueFor(id: String) = "Triggering run value for $id"
    fun templateFor(id: String) = "Template for $id"
    fun fallbackFor(id: String) = "Fallback for $id"
    fun removeValueFor(id: String) = "Remove value for $id"
    const val CHOOSE_VALUE = "Choose a value"
    const val STARTING_VALUES_GROUP = "Starting values"
    const val OUTPUTS_GROUP = "Outputs"
    const val PROPERTY_PLACEHOLDER = "Resolved when the run starts"
    const val TEMPLATE_PLACEHOLDER = "B-{occurrence.date}-{occurrence.number}"
    const val FALLBACK_PLACEHOLDER = "Fallback if empty"
    const val NOT_A_PARAMETER = "Not a parameter of this workflow."
}
