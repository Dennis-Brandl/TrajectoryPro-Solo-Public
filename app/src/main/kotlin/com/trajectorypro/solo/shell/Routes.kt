package com.trajectorypro.solo.shell

import android.net.Uri

/** Every navigation route of the app. Later tasks replace the placeholder behind a route; the route stays. */
object Routes {
    const val AVAILABLE = "available"
    const val RUNNING = "running"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
    const val RESOURCES = "resources"
    const val SCHEDULES = "schedules"
    const val HELP = "help"
    const val ABOUT = "about"

    const val ARG_MASTER_ID = "masterId"
    const val ARG_INSTANCE_ID = "instanceId"
    const val ARG_STEP = "step"
    const val ARG_HISTORY_ID = "historyId"
    const val ARG_PASS_ID = "passId"
    const val ARG_RUNTIME_ID = "runtimeId"
    const val ARG_RESUME = "resume"
    const val ARG_SCHEDULE_MASTER_ID = "masterId"
    const val ARG_WORKFLOW = "workflow"
    /** [SCHEDULE_MASTER]'s id for a Master not yet saved. */
    const val NEW_MASTER = "new"

    const val START = "start/{$ARG_MASTER_ID}"
    const val RUN = "run/{$ARG_INSTANCE_ID}?$ARG_STEP={$ARG_STEP}"
    const val HISTORY_DETAIL = "history/{$ARG_HISTORY_ID}"
    /** A completed schedule pass from History (design 2026-11-08 §12c). */
    const val HISTORY_PASS = "history-pass/{$ARG_PASS_ID}"
    /** A Runtime's detail; `?resume=true` opens its Resume dialog (the list sent a Resume that needs a decision). */
    const val SCHEDULE_RUNTIME = "schedules/runtime/{$ARG_RUNTIME_ID}?$ARG_RESUME={$ARG_RESUME}"
    /** A Master's editor; [NEW_MASTER] for a new one, `?workflow={oid}` to prefill its first item. */
    const val SCHEDULE_MASTER = "schedules/master/{$ARG_SCHEDULE_MASTER_ID}?$ARG_WORKFLOW={$ARG_WORKFLOW}"

    /** The tabs, in display order. */
    val TABS = listOf(AVAILABLE, RUNNING, HISTORY, SCHEDULES)

    fun start(masterId: Long): String = "start/$masterId"

    /** The run screen of [instanceId]; [stepRowId] asks for that step first (a notification or the switcher). */
    fun run(instanceId: String, stepRowId: String? = null): String =
        "run/${Uri.encode(instanceId)}" + (stepRowId?.let { "?$ARG_STEP=${Uri.encode(it)}" } ?: "")

    fun history(historyId: String): String = "history/${Uri.encode(historyId)}"

    fun historyPass(passId: String): String = "history-pass/${Uri.encode(passId)}"

    fun scheduleRuntime(runtimeId: String, resume: Boolean = false): String =
        "schedules/runtime/${Uri.encode(runtimeId)}" + if (resume) "?$ARG_RESUME=true" else ""

    /** The editor of Master [masterId] ([NEW_MASTER] for a new one), its first item [workflowOid] when given. */
    fun scheduleMaster(masterId: String, workflowOid: String? = null): String =
        "schedules/master/${Uri.encode(masterId)}" + (workflowOid?.let { "?$ARG_WORKFLOW=${Uri.encode(it)}" } ?: "")
}
