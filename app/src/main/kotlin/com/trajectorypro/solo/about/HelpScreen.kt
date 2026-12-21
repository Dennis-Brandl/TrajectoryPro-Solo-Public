package com.trajectorypro.solo.about

import androidx.compose.runtime.Composable

/** One part of Help: a heading, then short paragraphs and bullets. */
internal class HelpSection(
    val title: String,
    val intro: String? = null,
    val bullets: List<String> = emptyList(),
    /** A button after the bullets: label, address, test tag. */
    val link: Triple<String, String, String>? = null,
)

/** Help's text (Home's ?): the screen layout, the buttons, and loading new workflows. */
internal val HELP = listOf(
    HelpSection(
        "The screen",
        "Mission Solo runs workflows step by step. Across the bottom (at the side on a tablet or a wide screen) are " +
            "the tabs; across the top, the tab's name and these buttons:",
        listOf(
            "?  This help.",
            "ⓘ  About: the version, copyright and licence.",
            "⚙  Settings: your name for signatures, theme, text size, late start tolerance, notifications, " +
                "alarms, storage, Environments and Categories (create, rename or delete the categories you file workflows under).",
            "+  On Schedules only: a new schedule.",
        ),
    ),
    HelpSection(
        "The tabs",
        bullets = listOf(
            "Available: the workflows you have loaded. Search, filter by category, and tap a workflow to open it.",
            "Running: the workflows in progress. The number on the tab counts the steps waiting for you. Tap a " +
                "workflow to go to its step.",
            "History: finished workflows. Tap one for its step log: when each step ran, what went in and out, and " +
                "what you entered. Swipe a row left to delete it, or use Delete older records to remove everything " +
                "in the current search that finished before a date.",
            "Schedules: workflows set to start by themselves at a time or on a repeat. A number on the tab means " +
                "a schedule needs your decision.",
        ),
    ),
    HelpSection(
        "Starting a workflow",
        "Tap a workflow on Available to see its versions and categories. Each version has:",
        listOf(
            "Start: asks for the values the workflow needs (if any), then runs it and opens its first step.",
            "Schedule: sets it to start by itself later or on a repeat (see Schedules).",
            "Delete: removes that version from this device, after asking. Its History stays. A version with " +
                "workflows still running, or with a schedule switched on, cannot be deleted.",
        ),
    ),
    HelpSection(
        "Working through steps",
        "A step shows its instructions and any fields to fill in. The buttons in the bar at the bottom move the " +
            "workflow on:",
        listOf(
            "Continue (or the step's own button names): saves what you entered and goes on.",
            "Back: returns to an earlier step, when the workflow allows it.",
            "Stop: ends the whole workflow after asking; its cleanup steps still run.",
            "A signature box: tap it and confirm with your fingerprint, face or screen lock.",
            "The microphone in a field: dictate instead of typing.",
            "⋯ menu: Where you are (all the steps and which are done), Home, and Stop workflow.",
            "Pull the screen down, or use ⋯ → Diagram, to see the workflow's diagram at any point in a run; swipe up to return.",
            "With several steps waiting, or several workflows running, swipe left or right, or use ‹ › at the top, to move between them.",
            "You can leave a step at any time. What you typed is kept, and a notification tells you when a step " +
                "is waiting.",
        ),
    ),
    HelpSection(
        "Loading new workflows",
        "Workflows are built with TrajectoryPro Mission Designer and arrive as files ending in .WFmasterX, " +
            ".WFmaster or .WFlibX (a library of several). Two ways to load one:",
        listOf(
            "On Available, tap Import and pick the file (from Downloads, Drive, a USB stick and so on).",
            "Or, in Files, email or a chat app, open the file and choose Mission Solo.",
            "A Review window lists what the file contains: new workflows, new versions, and anything that " +
                "would replace a version you already have. Tap Import to load it, or Cancel.",
            "A new version is added beside the older ones, each with its own Start. A workflow already running " +
                "keeps the version it started with.",
            "Some workflows use shared resources (equipment, rooms, counts). They are loaded with the workflow " +
                "and shown under Settings → Environments, grouped by the environment they belong to.",
            "An environment can also carry value properties: values its workflows share and can change. On " +
                "Environments, tap a value to change it. Running workflows that use the environment see the new " +
                "value at their next step, and a waiting gate checks again at once. Loading the workflow again " +
                "keeps your values. Action properties are listed as loaded.",
            "On Environments, Change count…, Change shares… or Change names… sets a resource to match the equipment " +
                "you really have. Waiting workflows get any new room at once. Loading the workflow again keeps " +
                "your change; Mission Designer's value is shown for reference.",
            "A workflow can also have resources of its own. Each running workflow has its own copy of them, " +
                "listed on Environments under Running workflows until it ends. If a workflow is stuck because " +
                "a resource was never given back, Release or Reset frees it, Clear empties a synchronize point, " +
                "and Cancel wait ends one step's wait (that step then fails, and the workflow can catch it).",
            "A Synchronize step can wait for more than two partners: the workflow says how many. They all " +
                "continue together once that many have arrived. If a partner is stopped or aborted, the rest " +
                "keep waiting; Clear on Environments ends their wait.",
            "Mission Designer and the rest of TrajectoryPro are free and open source, at " +
                "${AppInfo.PUBLIC_REPO_URL.removePrefix("https://")}.",
        ),
        link = Triple("Open TrajectoryPro on GitHub", AppInfo.PUBLIC_REPO_URL, "help-designer-link"),
    ),
)

/** Help (Home's ?). */
@Composable
fun HelpScreen(onBack: () -> Unit) {
    InfoPage("Help", "help", onBack) {
        HELP.forEach { s ->
            Heading(s.title)
            s.intro?.let { Para(it) }
            s.bullets.forEach { Bullet(it) }
            s.link?.let { (label, url, tag) -> LinkButton(label, url, tag) }
        }
    }
}
