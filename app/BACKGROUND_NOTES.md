# Background notes (Plan 7)

What Plan 7 (alarms, the run service, notifications, boot re-arm, in `:app` `background/`) decided while it was built,
the text to paste into the Play Console, and what to try by hand on a phone. Plan:
`docs/superpowers/plans/2026-11-22-plan-7-background.md`. Style as `SCHEDULING_NOTES.md`: one line per call, with the reason.

## Design calls (B1-B11)

| # | Call | Why |
|---|---|---|
| B1 | Foreground service type `specialUse`, with the manifest subtype property below. | `shortService` stops after 3 minutes; `dataSync` is capped at 6 h/day on Android 15 and may not start from `BOOT_COMPLETED`. |
| B2 | While the service runs it holds one `PARTIAL_WAKE_LOCK` (`Solo:timed`) with a 10-minute timeout, acquired on each keep or wake command and, while keeping, renewed by the service itself every 5 minutes (a main-thread `Handler` post, cancelled on stop and destroy); released when the service stops. | A foreground service does not keep the CPU awake, and the runtime's timer is a monotonic `delay` that stops in deep sleep. A pure timer gate has one `wake_at` and no coordinator passes, so renewing only on passes let a 30-minute timer lose the lock after 10 (final review C1). This is the battery cost of "strict timing" (spec 8.3). |
| B3 | The service runs exactly while some running run has a gate or script row with a `wake_at` (`engineAt != null`). | A run waiting only on the user needs no service. |
| B4 | One alarm, at the scheduler's next wake; the engine's next wake is added when the service cannot start, and also while it runs when that wake is at least 60 s away (a backstop for long timers). One `PendingIntent` (request code 0), replaced on each pass, cancelled when there is nothing to wake for. | A 1-second gate re-check must not re-arm an exact alarm every second; a long timer must not depend on the wake lock alone (final review C1). |
| B5 | The inexact fallback is `setAndAllowWhileIdle` through the same `WakeReceiver`, not WorkManager (spec 4 names it). | One mechanism, no new dependency, the same Doze behaviour. An inexact alarm does not allow a foreground-service start, so the receiver wakes the runtime under `goAsync`. |
| B6 | An exact alarm or a boot starts `RunService` with `ACTION_WAKE`; the tick runs inside it; the service stops itself unless B3 holds. | Both may start a foreground service from the background (spec 8.3). |
| B7 | Step notifications go to user-waiting steps, keyed by `stepRowId@startedAt`; a step waiting while the app is visible counts as seen and is never notified; one that stops waiting is cancelled. The seen set is in memory. | Do not buzz for what the user is looking at. After process death a still-waiting step may be notified once more. |
| B8 | A tap opens and never answers: step -> `Routes.run(instanceId, stepRowId)`, attention -> Schedules, ongoing -> Running. The route rides in the intent (`EXTRA_ROUTE`) and `AppShell` navigates once. No splash (the action is not `MAIN`). | Answering from a notification would skip the form and the signature. |
| B9 | `POST_NOTIFICATIONS` is asked once on API 33+, after the first splash; `SettingsStore.notificationsAsked` remembers. Settings -> Open settings is the way back. | One ask, no nagging. |
| B10 | The exact-alarm permission is never requested automatically. The Schedules banner shows while it is off and a Runtime is active or paused; `Allow` opens the system page; the grant broadcast re-arms. | It is a special access the user grants on purpose; Play reserves `USE_EXACT_ALARM` for alarm and calendar apps. |
| B11 | Force-stop: Android clears alarms and sends no broadcasts until the user opens the app. The next launch's startup reload ticks and the late / missed rules apply. | Nothing more can be done. |

## Rulings made during the build

| Call | Why |
|---|---|
| Every connected test and install runs with `ANDROID_SERIAL=emulator-5554` (R1). | A real phone is attached; its app data must never be touched. |
| The boot test may enable a `once` slot ahead and then advance a controllable clock past it (R2). | `Enable` refuses a past slot; the intent is "the slot passed while off". |
| `AndroidWakeAlarms` writes `EXTRA_EXACT` (false on the fallback). | Without it an exact alarm never took the service path (found in the Task 3 review). |
| The attention notice shows the current count: alert on a rise from nothing, a silent update on a change, cancel at 0. A rise while it is still shown updates silently. | The brief's `lastPosted` rule left a stale count; the user already has an unread notice. |
| Posting a step group summary never cancels its children; one alert per notice. The route is in the intent data. | Review: a summary change killed the children and re-alerted every pass; intents need a distinct identity. |
| The coordinator tracks `kept` and stops when it kept the service; a `running` flip never stops it. serviceUp = keep succeeded or the service is running; a keep exception is logged and counts as down. `kept` is cleared only by a stop that returned true; a refused stop is asked again on the next pass. | A start still on its way must be stopped; a refusal must not leave an exact alarm every second (final review T7). |
| The coordinator calls `keep` only when it has not kept the service, the running text changed or the service is not running. | A keep on every pass re-posted the notification and started the service every second during gate re-checks; the service renews its own lock (final review M6). |
| `EngineRuntime.wakes` is `null` until the startup reload's first arm; the coordinator skips `null`. | The first pass otherwise saw "nothing to wake for" and cancelled the stored alarm on every cold start (final review I3). |
| A wake path waits for the next alarm: after `wakeFor`, the receivers' `goAsync` path and the service's wake call `BackgroundCoordinator.awaitApplied` (through `SoloApplication.awaitBackgroundApplied`, at most 5 s; skipped when no coordinator runs for that runtime) before `finish()` / stopping. It returns once a pass set the alarm for the runtime's targets. | Otherwise a frozen or killed process could consume the alarm that just fired with nothing re-armed (final review I2). |
| A receiver treats any exception from the service start as "not started" and wakes under `goAsync`; a wake the service cannot run in the foreground still runs, best effort, the same way. | A non-refusal exception crashed the receiver; a refused `startForeground` dropped a wake the receiver thought was handled (final review M4, M5). |
| During the scheduler backoff, `wakes.schedulerAt` keeps the due instant it first reported while that is still in the future; the in-process timer still waits the backoff. | The alarm plan changed on every settle (final review M7). |
| The seen step set is pruned on each pass to the keys still waiting. | It grew without bound (final review M10). |
| A launch from recents (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) ignores `EXTRA_ROUTE`. | Android replays the task's first intent, so an old tap would navigate again (final review M9). |
| Notices disabled: the coordinator calls `next()` only while the app is visible (seen bookkeeping) and never `apply`. | Do not record a step as posted when nothing was posted. |
| `RunService` owns its lifetime (`keeping` flag plus `wakesInFlight`, `stopSelf` when neither). `ServiceControl.stop()` hands the stop to the live in-process service directly (posted to the main thread); only when none is live does it send `ACTION_STOP` through `startForegroundService`, and a refused send is logged and returns false. Never `stopService`. Each keep carries a sequence number and a stop supersedes every keep sent before it, so a keep still on its way when the stop lands does not keep. The coordinator stops only what it kept. | `stopService` raced a pending `startForeground` and could cut off a wake; the direct path needs no start, so a background refusal does not matter while the service lives (final review T7). |

## Known limitations

- The seen / notified set is in memory: after process death a still-waiting step may be notified once more (B7).
- At most 20 step notifications at once; the cap keeps the newest `startedAt` first, so older keys that were already posted may be the ones dropped from the count line.
- ~~The notification status icon is the launcher mipmap.~~ Since Plan 8 it is `ic_stat_solo` (the TrajectoryPro shield, white on transparent, 24-96 px by density).
- A sticky null-intent restart of the service may be refused on Android 12+; the wake is lost until the next alarm or launch.
- A stop refused while no service is live (a keep still on its way, before `onCreate`) is retried on the next coordinator pass; if no pass follows, that keep is superseded anyway and the service stops itself once it starts.
- The ongoing text stays at the workflow count while a wake started before a direct stop finishes; it reads `Checking schedules` only for a service started for a wake.
- `awaitApplied` gives up after 5 s (a pass that keeps failing, for example); the wake then lets go as before, logged.
- `AndroidNotices` does not reconcile its group memory with swipes: a summary may outlive its children, a whole-group swipe leaves the summary flag stale, and a dismissed attention notice that falls and rises re-alerts.
- The app's coordinator also runs during instrumentation tests over the real `solo.db`; latent flakiness (an off switch is a candidate).
- Turning the exact-alarm permission off (system page or `appops deny`) makes Android kill the app and clear its alarms; no broadcast reaches us. Starts do not fire until the app is next opened, when the inexact fallback is armed (seen on the emulator, check 4).
- Granting the notification permission while a run is already waiting posts nothing until the next coordinator pass (a state change, or the app being backgrounded).
- Rotation briefly reads as not visible; negligible.
- The emulator suites cannot show real Doze after hours, vendor battery optimisers or real battery use (see "Try on your phone").

## Copy added by the final review

- Ongoing notification of a service started only for a wake (an alarm, a boot): `Checking schedules` (M8).

## Play Console text

Check each against current Play policy before release.

**Foreground service type: `specialUse`.** Subtype (also the manifest property `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`):

> Runs the user's own timed workflow steps (timers, condition checks) on time while the phone sleeps.

Longer explanation for the form:

> Mission Solo runs workflows the user has imported and started. A workflow can contain a timer or a condition check
> that must complete at a precise time, for example "wait 20 minutes, then continue". While at least one such step is
> waiting, the app shows an ongoing notification ("N workflows running") and keeps the device awake just long enough to
> run the step on time. The service stops as soon as no timed step is waiting. No other foreground service type
> fits: a short service is limited to 3 minutes, and data sync is capped at 6 hours a day.

**Exact alarms (`SCHEDULE_EXACT_ALARM`):**

> Users schedule their own workflows to start at a set time; the start must happen at that time.

The app does not declare `USE_EXACT_ALARM`. It never asks for the permission itself: a banner on the Schedules tab
opens the system page, and without it starts can be up to an hour late (the schedule still starts within 60 minutes).

**Notifications (`POST_NOTIFICATIONS`):**

> The app notifies the user when a running workflow reaches a step that needs them (a form, a confirmation, a
> signature), when schedules need a decision after missed starts, and while workflows are running in the background.
> Tapping a notification opens the app at that step; it never answers a step.

**Other declared permissions:** `RECEIVE_BOOT_COMPLETED` (re-arm schedules after a restart or an app update),
`WAKE_LOCK` (keep the CPU awake while a timed step runs), `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SPECIAL_USE`.

## Emulator pass

Emulator: AVD Pixel_10, API 37, cold-booted with `-gpu swiftshader_indirect`. Debug build of branch
`plan-7-background` at `285e3f5`. Test workflow `BG Test` (a package written for this pass, not committed):
START, a 120-second timer GATE, a USER_INTERACTION step `Ask`, END. Exact alarms were off by default on this image, so
checks 1-3 first granted them with `appops set ... SCHEDULE_EXACT_ALARM allow` (the grant re-armed the alarm at once
as an exact one: `exactAllowReason=permission`, window 0, and the banner went away).

| # | Check | Result |
|---|---|---|
| 1 | Closed-app alarm | Pass. `once` at 14:41 enabled, app swiped from recents and the process killed (`am kill`). `dumpsys alarm` showed one exact `RTC_WAKEUP` alarm. At 14:41:00 the app process started from `WakeReceiver`, `Background started FGS: Allowed ... ALARM_MANAGER_WHILE_IDLE`, and `dumpsys activity services` showed `RunService` foreground (`types=0x40000000`, ongoing `running` notification). The run started at 14:41:00. The first step was a timer gate, not a screen, so no step notification was due here; the notification is in check 6. The service stopped itself at 14:43:00 when the gate ended. |
| 2 | Doze | Pass. `deviceidle force-idle` at 14:41:08 (deep state IDLE), waited to 14:43:38, then `unforce`. History step times: Wait 14:41:00 to 14:43:00 (exactly 2 min), Ask from 14:43:00. The run reached its user step during forced Doze. |
| 3 | Reboot | Pass, with a caveat. `once` at 14:56 enabled, `adb reboot` at about 14:54. The boot finished by 14:55:09, before the slot, so "a slot passed while off" was not driven here (the Plan 7 unit and instrumented tests cover it with a controllable clock). After boot the app process was up and `dumpsys alarm` showed the re-armed alarm for 14:56. At about 14:57 Running showed one run, `RS-3 / occurrence 1` as `RW-4`, and no second one. |
| 4 | Exact alarms off | Pass. `appops set ... SCHEDULE_EXACT_ALARM deny` killed the app and cleared its alarm (system reason `exact_alarm_permission_revoked`). On the next launch the Schedules tab showed `Exact alarms are off. Scheduled starts can be up to an hour late.` with `Allow`; Settings showed `Without exact alarms, a start up to 60 minutes late still starts.` under Exact alarms; `dumpsys alarm` showed the alarm for Mon 06:00 with `window=+1h0m0s0ms` (inexact, `setAndAllowWhileIdle`). |
| 5 | Notifications revoked | Pass. `pm revoke ... POST_NOTIFICATIONS`, the crash log cleared, then a manual run with the 2-minute gate (app sent to the background). The gate completed on time, the run reached `Ask`, the service stopped. `logcat -b crash` held no line for the app (its other lines are system processes: UWB and RenderThread crashes of the emulator image). Not looked at: the ongoing notification itself while revoked. |
| 6 | Tap | Pass. With the permission granted, a manual run in the background posted `BG Test / Ask / RW-2` at 14:47:28. Tapping it opened the run on `Ask`. With a run's gate waiting, tapping the ongoing `1 workflow running` notification opened MainActivity on the Running tab. |

## Try on your phone

The emulator suites and the pass above prove the rules. These need a real phone.

- **A real overnight schedule.** Enable a daily at a time in the morning (for example 06:00), leave the phone idle on the charger and look at it the next morning: the run should have started at that time, the pass should read as on time, and a `steps` notification should wait if its first step is a screen.
- **A timer step with the screen off for 30 minutes.** Start a workflow with a 30-minute timer, lock the phone and leave it. The gate should end on time. Afterwards open Android Settings -> Battery and note what the app used; the wake lock (B2) is the cost.
- **Force-stop then reopen (B11).** With a schedule a few minutes ahead, force-stop the app from App info. Nothing fires. Reopen it within the late tolerance: the run starts at once and reads `(started late)`; after the tolerance a missed start needs a decision.
- **A Samsung / Xiaomi battery optimiser.** Put the app under "Sleeping apps" / battery restrictions (or the vendor's equivalent) and run a timer and a schedule: these may kill the service or drop the alarm despite the rules above. Note what you saw (phone, setting, outcome); the fix is to ask the user to exempt the app.
- **Exact alarms off on a real phone.** Switch the permission off in the system page: the app is killed and its alarms cleared; open the app and check the banner and that a start up to 60 minutes late still starts.
- **Notifications.** Deny the permission when asked, then use Settings -> Open settings to allow it. Check that a step notification opens that step, that an answered step's notification disappears and that two steps group under `{n} steps need you`.
