package com.trajectorypro.solo.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.trajectorypro.solo.R
import com.trajectorypro.solo.SoloApplication
import com.trajectorypro.solo.about.AboutScreen
import com.trajectorypro.solo.about.AppInfo
import com.trajectorypro.solo.about.HelpScreen
import com.trajectorypro.solo.engine.core.isUserWaiting
import com.trajectorypro.solo.history.HistoryRecordScreen
import com.trajectorypro.solo.history.HistoryRecordViewModel
import com.trajectorypro.solo.history.HistoryScreen
import com.trajectorypro.solo.history.HistoryViewModel
import com.trajectorypro.solo.history.ScheduleHistoryRecordScreen
import com.trajectorypro.solo.history.ScheduleHistoryRecordViewModel
import com.trajectorypro.solo.library.LazyLibraryGateway
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.ImportSummaryDialog
import com.trajectorypro.solo.library.ui.LibraryScreen
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.RunScreen
import com.trajectorypro.solo.run.Drafts
import com.trajectorypro.solo.run.SignatureFlow
import com.trajectorypro.solo.run.RunViewModel
import com.trajectorypro.solo.running.RunningScreen
import com.trajectorypro.solo.running.RunningViewModel
import com.trajectorypro.solo.resources.ResourcesScreen
import com.trajectorypro.solo.resources.ResourcesViewModel
import com.trajectorypro.solo.schedule.ScheduleGateway
import com.trajectorypro.solo.schedule.ui.RuntimeDetailScreen
import com.trajectorypro.solo.schedule.ui.RuntimeDetailViewModel
import com.trajectorypro.solo.schedule.ui.ScheduleCopy
import com.trajectorypro.solo.schedule.ui.MasterEditorScreen
import com.trajectorypro.solo.schedule.ui.MasterEditorViewModel
import com.trajectorypro.solo.schedule.ui.SchedulesScreen
import com.trajectorypro.solo.schedule.ui.SchedulesViewModel
import com.trajectorypro.solo.schedule.ui.runLinkOf
import com.trajectorypro.solo.settings.AndroidDeviceStatus
import com.trajectorypro.solo.settings.DeviceStatus
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.SettingsScreen
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.settings.SettingsViewModel
import com.trajectorypro.solo.settings.Theme
import com.trajectorypro.solo.start.StartScreen
import com.trajectorypro.solo.start.StartViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

/** The width from which the tabs sit in a rail instead of a bar. */
private val RAIL_MIN_WIDTH = 600.dp

private val DEFAULT_SETTINGS = Settings(signerName = "", theme = Theme.SYSTEM, textScale = 1.0f)

/** The `Scripts can't run…` banner (shared copy). */
fun scriptsBannerText(reason: String) =
    "Scripts can't run on this device: $reason. Workflows with script steps will stop at those steps."

private class Tab(val route: String, val label: String, val icon: ImageVector)

private val BASE_TABS = listOf(
    Tab(Routes.AVAILABLE, "Available", Icons.AutoMirrored.Filled.List),
    Tab(Routes.RUNNING, "Running", Icons.Default.PlayArrow),
    Tab(Routes.HISTORY, "History", Icons.Default.Check),
)
private val SCHEDULES_TAB = Tab(Routes.SCHEDULES, ScheduleCopy.TAB, Icons.Default.DateRange)

/** The tabs shown: the Schedules tab only with a schedule gateway (UI tests of other screens pass none). */
private fun tabsFor(schedules: ScheduleGateway?): List<Tab> = if (schedules == null) BASE_TABS else BASE_TABS + SCHEDULES_TAB

private class Deps(val runs: RunGateway, val settings: Flow<Settings>, val schedules: ScheduleGateway)

/**
 * The app: theme, text scale and navigation. The engine, library and settings are first touched on an IO thread
 * (their first use opens the database); until they are ready the default theme draws an empty surface.
 * [openRoute] is the route a notification tap asked for; see the shell overload.
 */
@Composable
fun AppShell(app: SoloApplication, openRoute: StateFlow<String?>? = null, onRouteOpened: () -> Unit = {}) {
    val deps by produceState<Deps?>(null) { value = withContext(Dispatchers.IO) { Deps(app.runs, app.settings.settings, app.schedules) } }
    val importFlow: ImportFlow = viewModel(factory = ImportFlow.Factory(app))
    val library = remember(app) { LazyLibraryGateway { app.library } }
    val device = remember(app) { AndroidDeviceStatus(app) }
    val d = deps
    if (d == null) {
        SoloTheme(DEFAULT_SETTINGS) { Surface(Modifier.fillMaxSize()) {} }
    } else {
        val settings by d.settings.collectAsStateWithLifecycle(DEFAULT_SETTINGS)
        AppShell(
            d.runs, library, importFlow, settings,
            drafts = app.drafts, signatures = app.signaturePrompt, settingsStore = app.settings, device = device,
            schedules = d.schedules, openRoute = openRoute, onRouteOpened = onRouteOpened,
            exactAlarmsAllowed = app.exactAlarms.allowed,
        )
    }
}

/**
 * The shell over any gateways (UI tests pass fakes). Settings writes to [settingsStore] and reads [device]; without
 * them it uses the app's own settings file and this device. [schedules] adds the Schedules tab.
 *
 * [openRoute] holds the route a notification tap asked for (B8): once the graph is ready, a tab route opens that
 * tab, a `run/…` route opens that run on top of the Running tab (Back returns to Running), anything else is
 * ignored; then [onRouteOpened] is called so the holder clears it and it is never opened twice.
 *
 * [exactAlarmsAllowed] feeds the Schedules tab's exact-alarm banner (B10); without it no banner shows.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell(
    runs: RunGateway,
    library: LibraryGateway,
    importFlow: ImportFlow,
    settings: Settings,
    nav: NavHostController = rememberNavController(),
    drafts: Drafts? = null,
    signatures: SignatureFlow? = null,
    settingsStore: SettingsStore? = null,
    device: DeviceStatus? = null,
    schedules: ScheduleGateway? = null,
    openRoute: StateFlow<String?>? = null,
    onRouteOpened: () -> Unit = {},
    exactAlarmsAllowed: StateFlow<Boolean>? = null,
) {
    val tabs = remember(schedules) { tabsFor(schedules) }
    SoloTheme(settings) {
        val entry by nav.currentBackStackEntryAsState()
        val route = entry?.destination?.route
        val requested = openRoute?.collectAsState()?.value
        // The first back-stack entry exists once the NavHost has set the graph.
        LaunchedEffect(requested, entry != null) {
            if (requested != null && entry != null) {
                openRequested(nav, requested)
                onRouteOpened()
            }
        }
        val isTab = route in Routes.TABS
        val waiting by produceState(0, runs) {
            try {
                runs.changes.onStart { emit(Unit) }.collect {
                    try {
                        value = runs.liveRuns().sumOf { r -> r.activeSteps.count { it.isUserWaiting } }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep the last count; the Running tab shows the real error.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The change feed itself failed: keep the last count.
            }
        }

        val attention by produceState(0, schedules) {
            val gateway = schedules ?: return@produceState
            try {
                gateway.changes.onStart { emit(Unit) }.collect {
                    try {
                        value = gateway.needsAttentionCount()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep the last count; the Schedules tab shows the real error.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The change feed itself failed: keep the last count.
            }
        }
        val badges = mapOf(Routes.RUNNING to waiting, Routes.SCHEDULES to attention)

        ImportSummaryDialog(importFlow) // above the nav graph: a VIEW intent shows its Review on any route
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val rail = maxWidth >= RAIL_MIN_WIDTH
            Scaffold(
                topBar = {
                    if (isTab) Column {
                        TopAppBar(
                            title = {
                                // The app's icon (the launcher's shield) left of the tab's name; the name says where you are.
                                // The picture has its own white backdrop, so it gets the launcher's rounded corners.
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Image(
                                        painterResource(R.drawable.ic_launcher_image), contentDescription = null,
                                        modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).testTag("title-icon"),
                                    )
                                    Text(tabs.first { it.route == route }.label, Modifier.testTag("title"))
                                }
                            },
                            actions = {
                                if (route == Routes.SCHEDULES) {
                                    IconButton(
                                        onClick = { nav.navigate(Routes.scheduleMaster(Routes.NEW_MASTER)) },
                                        modifier = Modifier.testTag("schedules-new"),
                                    ) { Icon(Icons.Default.Add, contentDescription = ScheduleCopy.NEW_MASTER) }
                                }
                                IconButton(onClick = { nav.navigate(Routes.HELP) }, modifier = Modifier.testTag("open-help")) {
                                    Icon(painterResource(R.drawable.ic_help), contentDescription = "Help")
                                }
                                IconButton(onClick = { nav.navigate(Routes.ABOUT) }, modifier = Modifier.testTag("open-about")) {
                                    Icon(Icons.Default.Info, contentDescription = "About")
                                }
                                IconButton(onClick = { nav.navigate(Routes.SETTINGS) }) {
                                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                                }
                            },
                        )
                        runs.scriptsUnavailable?.let { reason ->
                            Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    scriptsBannerText(reason),
                                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("scripts-banner"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                },
                bottomBar = {
                    if (isTab && !rail) NavigationBar(Modifier.testTag("nav:bar")) {
                        tabs.forEach { t -> BarItem(t, route, badges[t.route] ?: 0) { goTab(nav, t.route) } }
                    }
                },
            ) { padding ->
                // The shell pads for the system bars (and its own bars) and CONSUMES that padding, so a screen's own
                // TopAppBar on a non-tab route adds no second status-bar inset (I1). The IME inset left over (the
                // keyboard minus what is already padded) shrinks the content, so a focused field and a step's
                // fixed row stay above the keyboard (the activity is adjustResize).
                Row(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
                    if (isTab && rail) NavigationRail(Modifier.testTag("nav:rail")) {
                        tabs.forEach { t -> RailItem(t, route, badges[t.route] ?: 0) { goTab(nav, t.route) } }
                    }
                    Graph(
                        nav, runs, library, importFlow, drafts, signatures, settingsStore, device, schedules, exactAlarmsAllowed,
                        Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** The only routes a notification may open: a tab, or a run (optionally on one step). */
private val RUN_ROUTE = Regex("""run/[^/?#]+(\?${Routes.ARG_STEP}=[^&#]*)?""")

/** Open [route] from a notification tap; a route of any other shape is ignored (the extra is not trusted). */
private fun openRequested(nav: NavHostController, route: String) {
    when {
        route in Routes.TABS -> goTab(nav, route)
        RUN_ROUTE.matches(route) -> {
            goTab(nav, Routes.RUNNING) // so Back returns to Running
            nav.popBackStack(Routes.RUNNING, inclusive = false) // a run already open (or restored) must not stay below
            nav.navigate(route)
        }
    }
}

/**
 * Switch tabs, keeping each tab's own stack. Available (the start destination) never restores one: a non-inclusive
 * `popUpTo(start) { saveState = true }` also files the popped stack under the start destination the first time, so
 * after a run left to Running ([Available, Running]) the next tab tap filed Running under Available, and Available
 * then reopened Running until the app restarted (phone pass).
 */
private fun goTab(nav: NavHostController, route: String) {
    val start = nav.graph.findStartDestination()
    nav.navigate(route) {
        popUpTo(start.id) { saveState = true }
        launchSingleTop = true
        restoreState = route != start.route
    }
}

/**
 * The run screen's ⋯ Home: the Available tab with everything above it popped (nothing saved, so no tab reopens the
 * run screen by itself). The run goes on; the Running tab lists it.
 */
internal fun goHome(nav: NavHostController) {
    nav.navigate(Routes.AVAILABLE) {
        popUpTo(nav.graph.findStartDestination().id)
        launchSingleTop = true
    }
}

/**
 * The run screen's way out: back to the Running tab, never through `goTab` (its save/restore of the tab's stack
 * would put the run screen straight back). From Running → run it pops to Running; from Start → run (the stack is
 * [Available, run]) it replaces the run entry with Running, so Back again reaches Available.
 */
internal fun leaveToRunning(nav: NavHostController) {
    if (nav.popBackStack(Routes.RUNNING, inclusive = false)) return
    nav.navigate(Routes.RUNNING) {
        popUpTo(Routes.RUN) { inclusive = true }
        launchSingleTop = true
    }
}

/** The Running badge counts steps waiting for the user (tag `badge`); the Schedules badge, Runtimes that need attention. */
@Composable
private fun TabIcon(t: Tab, count: Int) {
    if (count > 0) {
        val tag = if (t.route == Routes.RUNNING) "badge" else "badge:${t.route}"
        BadgedBox(badge = { Badge { Text("$count", Modifier.testTag(tag)) } }) { Icon(t.icon, contentDescription = null) }
    } else {
        Icon(t.icon, contentDescription = null)
    }
}

@Composable
private fun RowScope.BarItem(t: Tab, current: String?, waiting: Int, onClick: () -> Unit) =
    NavigationBarItem(
        selected = current == t.route, onClick = onClick, icon = { TabIcon(t, waiting) }, label = { Text(t.label) },
        modifier = Modifier.testTag("tab:${t.route}"),
    )

@Composable
private fun RailItem(t: Tab, current: String?, waiting: Int, onClick: () -> Unit) =
    NavigationRailItem(
        selected = current == t.route, onClick = onClick, icon = { TabIcon(t, waiting) }, label = { Text(t.label) },
        modifier = Modifier.testTag("tab:${t.route}"),
    )

/** The nav graph: every route of [Routes]. */
@Composable
private fun Graph(
    nav: NavHostController,
    runs: RunGateway,
    library: LibraryGateway,
    importFlow: ImportFlow,
    drafts: Drafts?,
    signatures: SignatureFlow?,
    settingsStore: SettingsStore?,
    device: DeviceStatus?,
    schedules: ScheduleGateway?,
    exactAlarmsAllowed: StateFlow<Boolean>?,
    modifier: Modifier,
) {
    NavHost(nav, startDestination = Routes.AVAILABLE, modifier = modifier) {
        composable(Routes.AVAILABLE) {
            LibraryScreen(
                library, importFlow, onStart = { nav.navigate(Routes.start(it)) },
                onSchedule = schedules?.let { { oid -> nav.navigate(Routes.scheduleMaster(Routes.NEW_MASTER, oid)) } },
            )
        }
        composable(Routes.RUNNING) {
            val vm: RunningViewModel = viewModel(factory = RunningViewModel.Factory(runs))
            RunningScreen(vm, onOpen = { nav.navigate(Routes.run(it)) })
        }
        composable(Routes.HISTORY) {
            val vm: HistoryViewModel = viewModel(factory = HistoryViewModel.Factory(runs, library, schedules))
            HistoryScreen(vm, onOpen = { nav.navigate(Routes.history(it)) }, onOpenPass = { nav.navigate(Routes.historyPass(it)) })
        }
        if (schedules != null) {
            composable(Routes.HISTORY_PASS, listOf(navArgument(Routes.ARG_PASS_ID) { type = NavType.StringType })) { e ->
                val passId = e.arg(Routes.ARG_PASS_ID).orEmpty()
                val vm: ScheduleHistoryRecordViewModel = viewModel(
                    factory = ScheduleHistoryRecordViewModel.Factory(schedules, passId, runLink = { runLinkOf(runs, it) }),
                )
                ScheduleHistoryRecordScreen(
                    vm,
                    onBack = { nav.popBackStack() },
                    onOpenRun = { nav.navigate(Routes.run(it)) },
                    onOpenHistory = { nav.navigate(Routes.history(it)) },
                )
            }
            composable(Routes.SCHEDULES) {
                val vm: SchedulesViewModel = viewModel(
                    factory = exactAlarmsAllowed?.let { SchedulesViewModel.Factory(schedules, it) } ?: SchedulesViewModel.Factory(schedules),
                )
                SchedulesScreen(
                    vm,
                    onOpenRuntime = { nav.navigate(Routes.scheduleRuntime(it)) },
                    onEditMaster = { nav.navigate(Routes.scheduleMaster(it)) },
                    onResumeRuntime = { nav.navigate(Routes.scheduleRuntime(it, resume = true)) },
                )
            }
            composable(
                Routes.SCHEDULE_RUNTIME,
                listOf(
                    navArgument(Routes.ARG_RUNTIME_ID) { type = NavType.StringType },
                    navArgument(Routes.ARG_RESUME) { type = NavType.BoolType; defaultValue = false },
                ),
            ) { e ->
                val runtimeId = e.arg(Routes.ARG_RUNTIME_ID).orEmpty()
                val askResume = e.arguments?.getBoolean(Routes.ARG_RESUME) ?: false
                val vm: RuntimeDetailViewModel = viewModel(
                    factory = RuntimeDetailViewModel.Factory(schedules, runtimeId, askResume, runLink = { runLinkOf(runs, it) }),
                )
                RuntimeDetailScreen(
                    vm,
                    onBack = { nav.popBackStack() },
                    onOpenRun = { nav.navigate(Routes.run(it)) },
                    onOpenHistory = { nav.navigate(Routes.history(it)) },
                )
            }
            composable(
                Routes.SCHEDULE_MASTER,
                listOf(
                    navArgument(Routes.ARG_SCHEDULE_MASTER_ID) { type = NavType.StringType },
                    navArgument(Routes.ARG_WORKFLOW) { type = NavType.StringType; nullable = true; defaultValue = null },
                ),
            ) { e ->
                val id = e.arg(Routes.ARG_SCHEDULE_MASTER_ID)?.takeIf { it != Routes.NEW_MASTER }
                val vm: MasterEditorViewModel = viewModel(factory = MasterEditorViewModel.Factory(schedules, id, e.arg(Routes.ARG_WORKFLOW)))
                MasterEditorScreen(vm, onBack = { nav.popBackStack() }, onDone = { nav.popBackStack() })
            }
        }
        composable(Routes.SETTINGS) {
            val context = LocalContext.current
            val store = settingsStore ?: remember(context) { SettingsStore(context) }
            val status = device ?: remember(context) { AndroidDeviceStatus(context) }
            val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory(store, status))
            SettingsScreen(vm, onResources = { nav.navigate(Routes.RESOURCES) }, onBack = { nav.popBackStack() }, library = library)
        }
        composable(Routes.HELP) { HelpScreen(onBack = { nav.popBackStack() }) }
        composable(Routes.ABOUT) { AboutScreen(AppInfo.versionLine(), onBack = { nav.popBackStack() }) }
        composable(Routes.RESOURCES) {
            val vm: ResourcesViewModel = viewModel(factory = ResourcesViewModel.Factory(runs))
            ResourcesScreen(vm, onBack = { nav.popBackStack() })
        }
        composable(Routes.START, listOf(navArgument(Routes.ARG_MASTER_ID) { type = NavType.StringType })) { e ->
            val masterId = e.arg(Routes.ARG_MASTER_ID)?.toLongOrNull() ?: -1L
            val vm: StartViewModel = viewModel(factory = StartViewModel.Factory(runs, library, masterId))
            StartScreen(
                vm,
                onStarted = { id -> nav.navigate(Routes.run(id)) { popUpTo(Routes.START) { inclusive = true } } },
                onBack = { nav.popBackStack() },
            )
        }
        runRoute(nav, runs, library, onLeave = { leaveToRunning(nav) }, drafts = drafts, signatures = signatures, onHome = { goHome(nav) })
        composable(Routes.HISTORY_DETAIL, listOf(navArgument(Routes.ARG_HISTORY_ID) { type = NavType.StringType })) { e ->
            val historyId = e.arg(Routes.ARG_HISTORY_ID).orEmpty()
            val vm: HistoryRecordViewModel = viewModel(factory = HistoryRecordViewModel.Factory(runs, library, historyId))
            HistoryRecordScreen(vm, onBack = { nav.popBackStack() })
        }
    }
}

private fun NavBackStackEntry.arg(name: String): String? = arguments?.getString(name)

/**
 * The run screen's route ([Routes.RUN]), one [RunViewModel] per back-stack entry (its `SavedStateHandle` holds the
 * route's `instanceId` and `step`). A switcher chip of another run REPLACES this entry (Task 7 ruling: the route
 * is the source of the run), so system Back still leads to [onLeave], never to the previous run.
 */
fun NavGraphBuilder.runRoute(
    nav: NavHostController,
    runs: RunGateway,
    library: LibraryGateway,
    onLeave: () -> Unit,
    drafts: Drafts? = null,
    signatures: SignatureFlow? = null,
    onHome: (() -> Unit)? = null,
) {
    composable(
        Routes.RUN,
        listOf(
            navArgument(Routes.ARG_INSTANCE_ID) { type = NavType.StringType },
            navArgument(Routes.ARG_STEP) { type = NavType.StringType; nullable = true; defaultValue = null },
        ),
    ) {
        val vm: RunViewModel = viewModel(factory = RunViewModel.Factory(runs, library, drafts, signatures))
        RunScreen(
            vm,
            scriptsUnavailable = runs.scriptsUnavailable,
            onOpenRun = { id, step -> nav.navigate(Routes.run(id, step)) { popUpTo(Routes.RUN) { inclusive = true } } },
            onHistory = { nav.navigate(Routes.history(it)) },
            onLeave = onLeave,
            onHome = onHome,
        )
    }
}
