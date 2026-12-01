package com.trajectorypro.solo.running

import com.trajectorypro.solo.run.ControlVerb

/** XO `runtime-status.ts` words (Global Constraints), verbatim. An unknown status shows as itself. */
fun statusWord(status: String): String = when (status) {
    "pending" -> "Waiting"
    "queued" -> "Starting"
    "running" -> "Started"
    "pausing" -> "Pausing…"
    "resuming" -> "Resuming…"
    "stopping" -> "Stopping…"
    "aborting" -> "Aborting…"
    "paused" -> "Paused"
    "completed" -> "Completed"
    "aborted" -> "Aborted"
    "errored" -> "Errored"
    "stopped" -> "Stopped"
    "stopping_cleanup" -> "Stopping (running cleanup)"
    "aborting_cleanup" -> "Aborting (running cleanup)"
    else -> status
}

/** `Not started` | `just started` (under 1 min) | `{m} min` | `{h} h {m} min` | `{d} d {h} h` (XO RuntimeRow). */
fun elapsedText(startedAt: Long?, now: Long): String {
    if (startedAt == null) return "Not started"
    val minutes = ((now - startedAt) / 60_000L).coerceAtLeast(0)
    val hours = minutes / 60
    val days = hours / 24
    return when {
        minutes < 1 -> "just started"
        hours < 1 -> "$minutes min"
        days < 1 -> "$hours h ${minutes % 60} min"
        else -> "$days d ${hours % 24} h"
    }
}

/** A row-menu entry: [label] is the menu text, [verb] what it does. */
enum class RunControl(val verb: ControlVerb, val label: String, val toastWord: String, val failName: String) {
    PAUSE(ControlVerb.PAUSE, "Pause", "pausing", "Pause"),
    RESUME(ControlVerb.RESUME, "Resume", "resuming", "Resume"),
    STOP(ControlVerb.STOP, "Stop…", "stopping", "Stop"),
    ABORT(ControlVerb.ABORT, "Abort…", "aborting", "Abort"),
    STOP_NOW(ControlVerb.STOP_NOW, "Stop now", "stopping", "Stop now"),
    ABORT_NOW(ControlVerb.ABORT_NOW, "Abort now", "aborting", "Abort now");

    /** Pause and Resume act at once; the others confirm first. */
    val confirms: Boolean get() = verb != ControlVerb.PAUSE && verb != ControlVerb.RESUME

    /** Stop and Abort carry an optional reason. */
    val takesReason: Boolean get() = verb == ControlVerb.STOP || verb == ControlVerb.ABORT
}

/** The menu items a run in [status] offers (XO `runtime-status.ts`), in menu order. */
fun availableControls(status: String, hasStopCleanup: Boolean, hasAbortCleanup: Boolean): List<RunControl> = buildList {
    if (status == "running") add(RunControl.PAUSE)
    if (status == "paused") add(RunControl.RESUME)
    if (status in setOf("running", "paused", "pausing")) add(RunControl.STOP)
    if (status in setOf("queued", "running", "pausing", "paused", "resuming", "stopping", "stopping_cleanup")) add(RunControl.ABORT)
    if (status == "stopping_cleanup" || (status == "stopping" && hasStopCleanup)) add(RunControl.STOP_NOW)
    if (status == "aborting_cleanup" || (status == "aborting" && hasAbortCleanup)) add(RunControl.ABORT_NOW)
}
