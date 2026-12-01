# Operator app notes (Plan 5)

What the operator app (`:app`) decided, what was ruled during the build, what it can't do yet, and the
results of the manual pass. Plan: `docs/superpowers/plans/2026-11-16-plan-5-operator-app.md`.

## Design calls (P1-P16)

| # | Call | In short |
|---|---|---|
| P1 | Three tabs now | Available, Running and History. Plan 6 adds Schedules (no placeholder until then). Settings opens from a top-bar icon; Resources opens from Settings. |
| P2 | `RunGateway` | The app reaches the engine only through this interface. The real one wraps `EngineRuntime`; UI tests use a fake (`FakeRunGateway`). It mirrors `LibraryGateway`. |
| P3 | Busy instances | Solo answers `INSTANCE_BUSY` where Pilot answers `NOT_RUNNING`. Submit, Back, stop-from-step and force-complete retry it 10 times, 100 ms apart, before showing the busy copy. A collected signature is reused across the retries, so there is no second prompt. |
| P4 | Activation token | Every submit, Back and stop-from-step passes `expectedStepRowId` and `expectedStartedAt`. A stale or doubled answer comes back `STEP_NOT_WAITING` and shows the "step changed" copy. |
| P5 | Decisions | Yes and No submit `buttonOutput` `"yes"` / `"no"`, the only values the engine's signature exemption knows. Buttons with a custom handle stay drawn and disabled; routing them is left to v2 authoring. |
| P6 | Stop and Abort reasons | Optional, up to 500 characters, on Running and on the run screen. Passed to the engine and shown in History. Pause and Resume need no confirmation. |
| P7 | Signer name | Comes from Settings → Your name. With no name, a signature step says `Add your name in Settings before signing.` and its signing buttons stay disabled. |
| P8 | Signatures | BiometricPrompt runs before submit. Allowed: `BIOMETRIC_STRONG or DEVICE_CREDENTIAL` on API 30+, `BIOMETRIC_WEAK or DEVICE_CREDENTIAL` on API 26-29. The method recorded is `biometric` or `device_credential`, or `device_lock` when Android 10 cannot say which unlock was used (R-T10b). The result waits in `DeviceSignatures`, keyed by `(instanceId, stepRowId)`, which the engine's verifier peeks. It is cleared on Accepted, on a non-busy rejection, or after 2 minutes. Refusal codes are fixed: `SIGNATURE_REQUIRED`, `SIGNATURE_CANCELLED`, `SIGNATURE_NO_DEVICE_LOCK`, `SIGNATURE_LOCKOUT`, `SIGNATURE_UNAVAILABLE`. |
| P9 | Drafts | Only the typed values (those that differ from the seed). Written about 300 ms after the last edit, encrypted with an AES-256-GCM Keystore key, to `filesDir/drafts/<sha256(stepRowId)>`. Restored only for the same `(stepRowId, startedAt)`. Deleted on submit, Back or Stop success and whenever the step no longer waits (a sweep runs at start and on every change). A draft that fails to decrypt is deleted silently. Drafts are excluded from backup. |
| P10 | Settings | DataStore Preferences: `signer_name` (text, default empty), `theme` (`system` / `light` / `dark`, default `system`), `text_scale` (0.85, 1.0, 1.15 or 1.3, default 1.0). The runtime label template stays the engine default `RW-{SEQ}`. |
| P11 | No script runner | If `ScriptRunners.create` throws, the runtime still starts with a runner that fails every script with `Scripts can't run on this device: {reason}`. That is a step error, not a crash, and the app shows a banner. |
| P12 | History reads | The engine returns up to the 500 newest summaries for the result and workflow filters. The app applies the text search and the category filter. Above 500 it says `Showing the newest 500 runs.` No date filters. |
| P13 | Starting parameters | Untyped strings, as in XO. Literal defaults are prefilled; property defaults show as `Resolved at start: {default}`. Empty values are left out so the engine applies its default. At most 10,000 characters. A non-`Effective` version shows a warning banner, with no extra confirmation. |
| P14 | Which step the run screen shows | The route's step if it still waits, else the run's oldest waiting user step. The switcher lists every other waiting user step across all live runs as `{stepName} · {runtimeLabel}`. With no user step waiting, the screen shows the run's state: Waiting (timed gates and repeating scripts, with `Continue now`), Working (`Working…`) or Finished (the final state and `View in History`). |
| P15 | `Continue now` | Force-complete, offered only for a GATE in WAITING_GATE and a SCRIPT in WAITING_SCRIPT, with an optional reason. Pilot's waiting list, moved onto the run screen. |
| P16 | Library listing | `lineages` reads summaries without `spec_json`, on a read path that does not take the writer. The full record is loaded only to start a run. |

## Rulings made during the build

Each ruling says what was decided, why, and what it costs if it turns out wrong.

| # | Ruling | Why | Cost if wrong |
|---|---|---|---|
| R-P1 | Task 4 registered every route with a title-only placeholder screen; later tasks replaced them. | The navigation tests need every route to exist from the start. | None. |
| R-P2 | Task 7's rotation and state tests used a test-only host (the form plus the run ViewModel in a test activity). The full run screen tests came in Task 8. | The run screen did not exist yet in Task 7. | None. |
| R-T7a | After a pause and resume, the same step keeps its form state while it stays waiting or paused. A loop that re-activates the step gets a fresh form. | Typed values should survive a pause; a new pass of a loop is new work. | Small. In practice the engine does not shift `startedAt` on resume (see R-T9). |
| R-T7b | Prefill values are mapped by what each block draws: a number input gets text, a radio gets the single text value, a scalar checkbox gets a one-item list. This overrides the plan's "number → Num". | FormKit draws number inputs as text, so a number prefill would be invisible yet still submitted. | None: v1 producers already send these shapes. |
| R-T7c | Switcher targets in other runs navigate to that run's route. The ViewModel's `select()` only switches between steps of the same run. | One mechanism, and the route is never stale. | Small. |
| R-T8 | Task 8's full-suite run was carried to Task 9. | Host memory pressure killed two full runs (443/444, flakes from starvation, both fixed). The covering test classes passed. | A regression would show one task later. Task 9's full run was green (456/0). |
| R-T9 | Drafts stay keyed by `(stepRowId, startedAt)`. | The engine never writes `pausedAt`, and pausing a run leaves waiting user steps untouched, so a resume never shifts a user step's `startedAt`. | If a future engine change writes `pausedAt`, drafts are lost across a pause plus an app kill. See Known limitations. |
| R-T10a | Task 10 was committed on its covering tests, with the full suite carried to the next device run. | The host's memory reaper had killed the emulator. | A regression would show later. The deferred full run was green (464/464). |
| R-T10b | (Revised in the final fix wave; replaces "record it as `biometric`".) On Android 10 (API 29) an unknown authentication type is recorded as a third method, `device_lock`; History shows `fingerprint, face or screen lock`. On API 30+ the method stays `biometric` or `device_credential`. | The user chose `device_lock` for Android 10 because the phone can't say which unlock was used, and an audit row must not claim a method it does not know. The engine stores the method as given, so nothing else changed. | None known. |
| R-T13 | Storage in Settings is split as: "Workflows and images" = the library blob files; "Runs and history" = the `solo.db*` files. | The library's rows live in the same database file, and splitting the file is not worth it. | Label wording only. |
| R-F1 | (Final review fix wave.) The shell consumes its system-bar padding, so a non-tab screen's own `TopAppBar` adds no second status-bar inset; the shell content takes `imePadding()` and the activity is `adjustResize`. Below 480 dp of height the run screen's header (top bar, banners, switcher) scrolls away with the form (`enterAlways`) and is fully out while the keyboard is up. | Manual-pass item 1: the landscape form had about 70 dp. | In a short window with the keyboard up, Back and the ⋯ menu are hidden until the keyboard closes. |
| R-F2 | The YouTube embed loads with `Referer: https://{packageName}` (`loadUrl(url, headers)`). The WebView also gets a `WebChromeClient`, and when the host stops it pauses every `<video>` in the page by script before `WebView.onPause()` (which does not stop media). | YouTube refuses embeds with no referrer (Error 153) and asks WebView apps to identify themselves with an https origin naming the app. A header keeps the main frame on the embed URL, so the navigation allow-list is unchanged (an HTML wrapper via `loadDataWithBaseURL` would not). | If YouTube tightens the rule further, switch to an iframe wrapper. |
| R-F3 | `POST_NOTIFICATIONS` is declared now, with no runtime request (Plans 6 and 7 ask for it). Settings → Notifications → Open settings opens the app's notification page (`ACTION_APP_NOTIFICATION_SETTINGS`); the line is re-read on resume. Exact alarms are unchanged (still not declared). | Controller ruling on final-review M2: without the declaration the line could never read Allowed. | None. |
| R-F4 | Voice: while listening the mic is tinted on a filled circle (description `Listening`) and a second tap stops it. Errors 12 / 13 show `Voice input isn't available on this device.`; errors 6 / 7 (and an empty result) show the new copy `Didn't catch that — try again.`; network errors keep the needs-network copy. | Controller ruling on final-review M3 (manual-pass item 10). | Copy only. |

## Known limitations

- **Android 10 signatures.** On API 29, BiometricPrompt cannot report how the user unlocked. The user chose
  `device_lock` for Android 10 because the phone can't say which unlock was used; History shows
  "fingerprint, face or screen lock". (R-T10b)
- **Drafts and pause.** Drafts are keyed by `(stepRowId, startedAt)`. The engine never writes `pausedAt` today,
  so pause and resume never re-key a draft. If that ever changes, drafts must re-key on resume (re-save under the
  new activation, or use an activation id that a pause does not change). (R-T9)
- **Storage labels.** "Workflows and images" is the library blob folder. "Runs and history" is `solo.db*`, and the
  library's rows in that database count under runs. (R-T13)
- **Notifications and alarms.** `POST_NOTIFICATIONS` is declared but never requested at runtime until Plans 6 and
  7 (R-F3): on Android 13+ the line reads "Not allowed" until the user allows notifications on the system page that
  "Open settings" shows. The exact-alarm permission is not declared until Plan 7, so its "Open settings" button may
  do nothing.

## Manual pass (R9 plus this plan), 2026-11-17

Done on the emulator only (`emulator-5554`, Pixel 10 AVD, Android API 37, 1080 x 2424 at 420 dpi, Gboard), with
the debug build, driven through adb. The `Workflow Test Library` package was imported with the Import button
(the system file picker). Runs used: Test Of User Input Elements (RW-1), Test of E-Signatures (RW-2) and
Spaghetti Bolognese Dinner (RW-3).

| # | Item | What was done | Result |
|---|---|---|---|
| 1 | Landscape with a sticky footer | **Re-done in the final fix wave** (R-F1): RW-1 Test of User Text Entry Types, rotated to landscape, scrolled the form, then tapped Number Only (Gboard number pad up), typed `42`, closed the keyboard. | **Pass.** Screenshots: the step title now sits right under the status bar (no empty band, also in portrait and on Settings). At first the header (title, switcher chips) shows and the form has about 140 dp above the fixed row; a drag up slides the header away and the form gets about 258 dp plus the fixed row. With the keyboard up the header is out: the focused field and the Continue row stay visible above the keyboard (only about one field of form is left, because Gboard's landscape pad takes about half the height). Closing the keyboard brings the header back. Test: `ShortWindowTest`. *First pass (before the fix): **Fail.** The footer stays visible and the form scrolls, but the scroll area is only about 185 px (about 70 dp) of the 1080 px height: one field at a time. The top of the screen takes about 45% of the height: an empty band of about 230 px above the title, the title, and the switcher chips. With the keyboard up nothing of the form would be left. Likely cause (not confirmed): on the run screen the shell's `Scaffold` already pads for the status bar and the run screen's own `TopAppBar` pads for it again, so the status-bar space is counted twice. The same empty band shows in portrait (smaller effect). To reproduce: start any run with a form, open its step, rotate to landscape.* |
| 2 | Minus key in number fields | Tapped "Number Only". Gboard showed its number pad with a minus key. Tapped minus, then 1 and 2. Also typed `-12.5abc` with adb. | **Pass (Gboard).** The pad has a minus key and `-12` is accepted; letters are refused (`-12.5abc` became `-12.5`). The Samsung keyboard is on the phone list. |
| 3 | TalkBack labels on inputs | TalkBack 17 is on the image and was turned on, but adb-injected swipes do not move TalkBack's focus, so what it speaks could not be heard or logged. Checked the accessibility tree with `uiautomator dump` instead. | **Not testable on the emulator (partly checked).** Every input has a content description equal to its label, with `, required` added for required fields (`Any Text, required`); the mic buttons are `Dictate`; dropdowns and radio / checkbox groups carry their label. The visible label is also a separate text node above each field, so TalkBack will probably read the label twice (once as text, once on the field). On the phone list. |
| 4 | Dark mode | `cmd uimode night yes`, then looked at screenshots of three run screens (a text form, an open dropdown, the signature block and the timers). | **Pass.** Text, fields, the dropdown menu, the mic icons, the signature block, the timers and the buttons are all readable; no white-on-white or black-on-black. Running, History and Settings were used in dark mode but not screenshotted. |
| 5 | Video after the screen locks | **Re-done in the final fix wave** (R-F2). Steps: import `Workflow Test Library(1.0.0).WFlibX`, start Test Of User Input Elements, open its step Test of Timers etc (the switcher chip); the YouTube block is under the two timers. Tapped the player, then the power key, waited about 20 s, pressed power again and dismissed the keyguard (no PIN set). The player state was read through WebView remote debugging. | **Pass.** No Error 153: the embed shows the clip's title, channel and thumbnail, and the page's `document.referrer` is `https://com.trajectorypro.solo/`. After the tap the player state was playing (`currentTime` advancing; the emulator's screenshot shows the video area black, a screencap limit). After the power key the clip kept playing while the emulator dozed (about 15 s) until Android paused and stopped the activity; then it paused, and after unlocking it stayed paused at the same position (no auto-resume). Note: this block is only about 181 x 88 dp, so YouTube draws its tiny-mode player, whose empty action bar lies over the centre play icon; a tap beside the icon starts it. *First pass (before the fix): **Not testable, and a separate Fail.** The YouTube embed never plays: it shows `Video player configuration error · Error 153` before any lock. YouTube returns error 153 when an embed has no HTTP referrer, and `VideoBlock.YouTubeEmbed` (`:formkit`) calls `loadUrl(embedUrl)` with no referrer. This is likely to happen on phones too. After lock and unlock the screen, the switcher and the two timers (which kept their wall-clock run) were all intact.* |
| 6 | Two runs at once with the switcher | RW-1 and RW-2 live together. Tapped a RW-1 chip on RW-2's screen and the RW-2 chip on RW-1's screen. | **Pass.** Each chip opened the other run's step; Running listed both runs with their waiting steps. |
| 7 | Kill the app mid-step and reopen it | Typed `draft kept` and `-12` into RW-1's first step, waited 2 s, `am force-stop`, relaunched, opened the run from Running. | **Pass.** Both values came back. After Continue the draft was gone (Settings → Storage → Drafts showed 0 B). |
| 8 | Sign with no screen lock | No lock set; Settings name empty, then set to `Test Operator`. | **Pass.** With no name: `Add your name in Settings before signing.`, Sign & Continue disabled. With a name and no lock: `Set a screen lock on this device to sign.`, button disabled. |
| 9 | Sign with a PIN set | `locksettings set-pin 1234`, left the app and came back, pressed Sign & Continue, cancelled once, then entered the PIN. Aborted the run with the reason `manual pass` and opened its History record. | **Pass.** The blocked message cleared on return. The system prompt read `Sign "Anyone Can Sign"`. Cancel showed `The signature was cancelled.` and kept the step. The PIN signed and the run moved on. History shows `Signed by Test Operator · 14:42:07 · screen lock` and `Abort requested — reason: manual pass`. Note: the lock state is re-read only when the app resumes, not while it stays in front. |
| 10 | Voice dictation into a text field | **Re-done in the final fix wave** (R-F4): tapped the mic on "Any Text" with the microphone allowed. | **Pass.** The recognizer still fails with error 13 (no language pack), and the app now shows `Voice input isn't available on this device.` above the form and inserts nothing. The listening tint and tap-to-stop could not be seen here (error 13 arrives within about 200 ms); `VoiceInputTest` covers them, and the no-match copy `Didn't catch that — try again.` (errors 6 / 7). *First pass (before the fix): **Fail (minor).** The emulator has a recognizer (Google), but its language pack is missing: the recognizer fails with error 13 (`ERROR_LANGUAGE_UNAVAILABLE`). The app logs `speech recognition error 13`, inserts nothing, and shows **no message**: the mic just greys for a moment. Only network errors get a message; errors 12 and 13 (language not supported / unavailable) are silent. To reproduce: on a device without the offline language pack, tap a field's mic. Real dictation is on the phone list.* |
| 11 | Import with "Open with" from a `file://` path | `am start -a VIEW -d file:///sdcard/Download/...WFlibX`. | **Note, not a bug.** The import dialog said `The package could not be read. It may be damaged.`: the app has no storage permission for a raw `file://` path from the shell. Real "Open with" uses `content://` URIs; the Import button worked. |

Totals after the final fix wave: 9 Pass (items 1, 2, 4, 5, 6, 7, 8, 9, 10), 1 not testable on the emulator
(item 3, TalkBack speech), plus one note (item 11): 11 items. The first pass counted 6 Pass, 3 Fail (items 1, 5,
10) and 2 not testable (items 3 and 5); item 5 was counted twice there (as a Fail and as not testable).

Emulator state was restored afterwards: night mode off, auto-rotate on (rotation 0), PIN cleared, TalkBack off,
`show_ime_with_hard_keyboard` back to 0, the pushed package deleted. The app stays installed with its test runs.

Final fix wave re-check (items 1, 5 and 10, 2026-11-17): rotation restored to auto-rotate (rotation 0), night mode
off, screen awake with no lock, notifications and microphone permissions revoked again, the pushed package deleted.
The full test run afterwards uninstalls the app, so its test runs are gone.

## Phone and tablet pass (the user's devices), 2026-11-18

Run by the user on a Google Pixel, a Samsung phone and a tablet with the debug build.

| # | What the user saw | Outcome |
|---|---|---|
| 1 | After a run, then History, the Available tab stopped working until the app restarted. | **Fixed.** A run left to Running put Running on the Available tab's stack, and the next tab tap filed that stack under Available (Navigation's non-inclusive `popUpTo(start) { saveState = true }` maps it to the start destination the first time). Available now never restores a saved stack. Tests: `AppShellTest.afterARunAndItsHistoryRecordAvailableStillWorks`, `afterARunLeftToRunningThenHistoryAvailableStillWorks`. |
| 2 | Switch the run screen's two top lines. | **Done.** The workflow line (`RW-1 · Master`) is on top in the title font, the step name under it in the small font. Test: `RunScreenTest.at400dpBackIsInTheTopBarAndStopInTheMenu`. |
| 3 | Use Mission Designer's browser-tab icon as the app icon. | **Done.** An adaptive icon: white backdrop, Designer's `public/ic_launcher_round.png` in the 72 dp centre. The source is 48 x 48 px, so it is scaled up (soft on high-density screens); a larger original would sharpen it. |
| 4 | Samsung keyboard: no minus key in a number field (voice works). | **Fixed** with a `±` button in number fields (FormKit D10). Tests: `InputBlocksTest.theSignButtonTogglesAMinusAndKeepsTheFieldFocused`. |
| 5 | Pixel: typing `-` shows "Enter a number" until the rest of `-12.5` is typed. | **Fixed.** The error waits while the field has focus and the text can still become a number (D10). Tests: `InputBlocksTest.lonelyMinusWaitsWhileTypingThenShowsErrorWithSemantics`, `aNegativeDecimalShowsNoErrorAtAnyPointWhileTyped`. |
| 6 | A password field needs a show/hide button. | **Done** (D11). Test: `InputBlocksTest.theEyeButtonShowsAndHidesThePassword`. |
| 7 | TalkBack works. | Pass. |
| 8 | E-signature: nothing happens when the field is tapped. | **Changed (user decision: tap to sign).** A tap on the block asks for the screen lock and holds the signature (`✓ Signed as {name}.`); the step's button then submits without asking again and reads its plain label. Signing never answers the step, so Yes/No still work. The hint now reads `Tap here to sign as {name} with this device's screen lock.` Tests: `SignatureFlowTest.aTapOnTheBlockSignsAndContinueThenSubmitsWithoutAskingAgain`, `aRefusedTapShowsItsCopyAndTheBlockCanBeTappedAgain`, `withNoNameTheBlockIsNotTappable`, `ESignatureBlockTest`. |
| 9 | Dictation only works with the network on. | Accepted by the user. |
| 10 | YouTube plays sound only, no picture (phone). | **Fixed (user decision).** The test library's block is half width at 474:230, about 180 x 88 dp in portrait, under YouTube's 200 x 200 minimum. A too-narrow YouTube block now takes the whole row and is at least 200 dp tall (D12). Tests: `VideoBlockTest.aYouTubePlayerTooNarrowForYouTubeTakesTheWholeRowAndIsAtLeast200Tall`, `aYouTubePlayerWideEnoughKeepsItsCell`, `aNarrowDirectVideoKeepsItsCellAndItsRatio`. |
| 11 | The video restarts after a lock. | Accepted by the user. |
| 12 | The video shows only in landscape on the phone, both ways on the tablet. | Same cause and fix as item 10. |
| 13 | Landscape on the phone: limited but usable. | Pass. |
| 14 | Tablet: no side panel, only the ⋯ menu. | **Fixed.** The panel needed 1280 dp (FormKit H.9), which a 10-inch tablet never reaches once the system bars are off. It now shows from 840 dp (Material's expanded width), so a tablet in landscape gets it; portrait keeps the sheet. Tests: `RunScreenTest.atTabletLandscapeWidthWhereYouAreIsASidePanel`, `atTabletPortraitWidthWhereYouAreIsStillASheet`. |

## Second phone pass requests, 2026-11-18

| # | Request | Outcome |
|---|---|---|
| 1 | The ⋯ menu needs a way back to the main screen; a started workflow traps the user (system Back steps back through the workflow when the step offers Back). | **Done.** ⋯ → `Home` opens the Available tab with everything above it popped (user decision: Available, not Running); the run goes on. Test: `AppShellTest.homeInTheRunMenuGoesToAvailableAndTheTabsStillWork`. |
| 2 | A diagram of the workflow, from ⋯ or by pulling down, and a swipe up back to the step. | **Done (user decision: both).** ⋯ → `Diagram`, or drag the form down past its top (`Pull down to see the diagram` / `Release to see the diagram`). The diagram draws the (sub-)workflow holding the step at Designer's positions and box sizes, with arrows, the current step outlined and marked `You are here`, done steps tinted with a ✓, active ones coloured, errors red, the rest outlined (every state is spoken by TalkBack). Pinch zooms; zoomed in, one finger pans; not zoomed, a swipe up returns, as do the handle, the close button and Back. It re-reads while it shows. Tests: `RunScreenTest.theMenuOpensTheDiagramWithTheCurrentStepMarkedAndCloseReturns`, `pullingTheFormDownOpensTheDiagramAndASwipeUpReturns`, `aShortPullDoesNotOpenTheDiagram`, `anUnreadableDiagramSaysSo`; engine `DiagramTest`. |
| 3 | Swipe left / right between step screens, like the tabs. | **Done (user decision: every waiting step).** Left opens the next waiting step and right the previous one, in the switcher's order (oldest run first), no wrap-around; the form follows the finger and springs back on a short drag. Tests: `RunScreenTest.aSwipeLeftOpensTheNextWaitingStepAndRightComesBack`, `aSwipeMovesBetweenStepsOfTheSameRunInPlace`, `aShortDragOrALoneStepStaysPut`. |
| 4 | Waiting for a resource shows `Working…`. | **Done.** A run with no user step whose steps are queued for resources reads `Waiting for {names}` (both environment and workflow resources, from the engine's `blockedOnResources` records). Tests: `RunScreenTest.aRunQueuedForAResourceSaysWhatItWaitsFor`; engine `ResourceWaitsTest`. |
| 5 | A start-up splash with `Mission Solo.png`, about 2.5 s. | **Done.** On a launch from the home screen only (not "Open with", not a rotation), over the app, which loads underneath; it takes every touch while it shows. Tests: `SplashTest`. |

## Third phone pass requests, 2026-11-20

| # | Request | Outcome |
|---|---|---|
| 1 | The diagram should draw its lines the way Mission Pilot does: vertical and horizontal lines between connection points. | **Done.** A port of Pilot's `WorkflowGraph.tsx` geometry and `calculatePathPoints`: each step in its editor slot (rect 120 x 50 drawn 102 wide, gateways 60 x 60 diamonds, START / END 30 circles, CATCH / RETURN trapezoids), lines from the bottom centre (YES_NO `yes` at 40, `no` at 80) to the top centre, turning at the midpoint (moved by Designer's first waypoint), a line back up looping round the right; BPMN left to right between the sides. The engine's diagram now carries each connection's handle and waypoints and the workflow's `display_style`. Names under diamonds and circles sit on a page-coloured plate so the outgoing line does not cross them, and a small arrowhead marks each line's end (both small additions to Pilot). Tests: `DiagramRoutingTest`; engine `DiagramTest.edgesCarryTheirHandleAndWaypointsAndTheDiagramItsNotation`, `noDisplayStyleIsAFlowchart`. A bug found on the way: an arrowhead's `Path.close()` resolved to the diagram's own close callback and shut the diagram as soon as it drew; `RunScreenTest.theMenuOpensTheDiagramWithTheCurrentStepMarkedAndCloseReturns` now checks it stays open. |
| 2 | With parallel steps the switcher row of other steps' names was confusing (it looked like the step's own name). Always show the current step, with small arrows for the others. | **Done.** The row now shows `‹  {step} · {RW-n}  n of m  ›`: the step on screen, its place among the waiting steps and arrows to the one before and after. A tap on the middle lists every waiting step (the current one checked) to jump to one. Hidden while only one step waits. Tests: `RunScreenTest.theSwitcherListsEveryWaitingStepAndAnotherRunsNavigatesToIt`, `theSwitcherArrowsWrapRoundTheWaitingSteps`, `noSwitcherWithoutOtherSteps`. |
| 3 | A swipe should wrap round the active step list. | **Done.** Swipes and the switcher's arrows wrap both ways: left past the last step comes to the first, right before the first comes to the last. Tests: `RunScreenTest.aSwipeMovesBetweenStepsOfTheSameRunInPlace`, `aShortDragStaysPutAndASwipeRightFromTheFirstWrapsToTheLast`, `aLoneStepDoesNotSwipe`, `theSwitcherArrowsWrapRoundTheWaitingSteps`. |

## Try on your phone

Things the emulator can't prove. Claude did not install anything on the phone.

- **The `±` button on the Samsung.** In a number field, tap `±`, then type `12.5`: the field should read `-12.5`
  with no error, and the keyboard should stay up.
- **TalkBack.** Turn TalkBack on and swipe through a form. Listen for each label being read twice (the label text,
  then the field). Check that `required` is spoken and the mic is read as `Dictate`.
- **Real fingerprint or face.** Sign a step with a fingerprint; History should show `fingerprint or face`. Sign with
  the PIN; History should show `screen lock`. On an Android 10 phone either one shows `fingerprint, face or screen lock`.
- **Real dictation.** Tap a field's mic and speak; the words should appear in the field. In a number field, say a
  number. Also try with the network off.
- **Video after a real screen lock.** Play a YouTube clip (see item 5), lock the phone, unlock: the player should be
  paused, not playing. Note how long it keeps playing after the lock before Android stops the app (about 15 s on the
  emulator).
- **Landscape on the phone.** Check how much of the form is visible in landscape, with and without the keyboard.
- **The tablet in landscape:** the side panel for Where you are, and Back and Stop shown once in the button row.
- **Tap to sign** on a real fingerprint: tap the e-signature box, sign, then press Continue (no second prompt).
- **YouTube in portrait on the phone:** the test library's clip should now show its picture, full width.
- **The diagram by hand:** pull the form down to open it, pinch to zoom and pan, swipe up to return.
- **Swiping between steps** with two workflows waiting: left and right should feel like the tabs, and wrap round.
- **The switcher** with parallel steps: the row shows the step on screen with ‹ ›; tap the middle for the list.
- **The debug preview.** Open the Form Preview launcher icon (debug builds) and look over the kitchen sink.
