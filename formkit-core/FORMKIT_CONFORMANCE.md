# FormKit conformance (Plan 3)

How `:formkit-core` (JVM, `com.trajectorypro.solo.formkit`) and `:formkit` (Compose,
`com.trajectorypro.solo.formkit.ui`) meet the FormKit spec (`MISSION_FORMKIT_SPEC.md`), Appendix C.
Where the spec and the code disagree, the code wins and the difference is listed below.

Pixel equality with the web goldens is not expected; **structural** equality is: same tier, rows,
blocks per grid line, spans, visibility, labels and enabled states.

## Appendix C checklist -> tests

JVM tests live in `formkit-core/src/test/kotlin/com/trajectorypro/solo/formkit/`; device tests in
`formkit/src/androidTest/kotlin/com/trajectorypro/solo/formkit/ui/` (run on the emulator). Items 13-14 are
host behaviour, tested in `app/src/androidTest/kotlin/com/trajectorypro/solo/`.

| # | Item | Tests |
|---|---|---|
| 1 | Tier from container width, edges 599/600 and 1023/1024 | `TierTest`; `AppendixCChecklistTest.item01_*`; `TierLayoutTest` |
| 2 | Cascade phone -> tablet -> base (span, order, visible, size, scale, rows) | `CascadeTest`; `AppendixCChecklistTest.item02_*` |
| 3 | `rowsAt` resolution (unknown ids, repeats, empty rows, leftovers) | `RowsAtTest`, `RowsAtGoldenTest` (reference goldens); `AppendixCChecklistTest.item03_*` |
| 4 | Grid wrapping, hidden blocks, order 0 rule, `minHeight` / `maxWidth` | `GridTest`; `AppendixCChecklistTest.item04_*`; `RowGrid` cases in `TierLayoutTest` |
| 5 | Footer: sticky on a legacy step; flows above an opaque fixed row; row at the bottom under a short form | `AppendixCChecklistTest.item05_*`; `StepFormTest`; `ViewportTest` |
| 6 | Number filtering, `Enter a number`, spaces only | `NumberTextTest`; `InputBlocksTest`; `AppendixCChecklistTest.item06_*` |
| 7 | Checkbox values in option order | `ChoiceBlocksTest`; `AppendixCChecklistTest.item07_*` |
| 8 | Gate (required, number, `blockDone` timer, e-signature; host recompute) | `GateTest`, `GateGoldenTest` (reference goldens); `AppendixCChecklistTest.item08_*` |
| 9 | Timers: wall clock, settle, Stop, restart per step instance, rotation | `StepFormStateTest`; `TimerBlockTest`; `AppendixCChecklistTest.item09_*` |
| 10 | `withStepButtons` byte-for-byte equal to the reference | `StepButtonsGoldenTest` (JVM, every corpus document); `AppendixCChecklistTest.item10_*` (same goldens, on device) |
| 11 | Fixed row: labels, `Sign & ...`, guarded colours, opaque, Back/Stop exactly once | `StepButtonBarTest`; `AppendixCChecklistTest.item11_*` |
| 12 | Contrast guard numbers | `ContrastGuardTest`, `ContrastGuardGoldenTest`; `AppendixCChecklistTest.item12_*` |
| 13 | Submit bodies and error handling (§H.6-H.8) | Done in Plan 5 (app device tests): `RunViewModelTest.aContinueWithoutAFormSendsAPlainSubmit`, `.yesSendsYesAndNoSendsNoWithoutASignatureRequest` (signature never in `values`, never asked on No), `.stepNotWaitingShowsTheChangedCopyAndReloads`, `.instanceBusyShowsTheBusyCopy`, `.anEngineErrorKeepsTheTypedValueAndShowsTheGenericCopy`, `.aThrowingSubmitKeepsTheValuesAndReadsKeepWorking`, `.aRefusedSignatureStaysWithItsCopy`; `SignatureFlowTest`; `RunGatewayTest.aSubmitWithAStaleStartedAtIsStepNotWaiting` |
| 14 | Drafts (same step instance only; cleared on success and sign-out) | Done in Plan 5 (app device tests): `DraftStoreTest` (`aDifferentStartedAtGivesNull`, `theFileBytesDoNotContainThePlaintext`, `aCorruptedFileGivesNullAndIsDeleted`, `sweepKeepsOnlyTheListedRows`); `DraftRestoreTest` (`typingSurvivesTheProcessIsDeletedWhenAnsweredAndANewPassStartsEmpty`, `aDraftOfAnEarlierActivationIsNotShown`, `theSweepDeletesTheDraftOfAStepThatNoLongerWaits`); `RunViewModelTest.typedValuesAreSavedAsADraftAndRestoredForTheSameActivation`. Solo has no sign-out: a draft is deleted when its step is answered or stops waiting. |

Corpus and goldens: `formkit-core/src/testFixtures/resources/formkit/` (`index.txt` lists them),
generated from the reference by `tools/gen-formkit-goldens.sh`, which bundles
`tools/formkit-goldens/entry.ts` with the reference's esbuild. The same run writes the debug preview's
copy of the kitchen sink to `app/src/debug/assets/kitchen-sink.json`.

## Design calls (D1-D9)

- **D1 - two modules.** `:formkit-core` (JVM) and `:formkit` (Compose), so about 80 % of the
  conformance surface runs as fast JVM tests. The spec's single `:formkit` module is left to the
  builder (spec §12).
- **D2 - JSON for transforms, typed model for drawing.** Document transforms run on kotlinx
  `JsonObject`, which keeps key order, so the §K.4 byte-for-byte output is natural. Drawing and the gate
  use a typed `FormDocument` parsed leniently from that JSON.
- **D3 - continuous gate.** The gate is derived continuously from (document, values, settled timers,
  signature mode), which §V.4 allows. Events are still emitted in the §V.2 order for hosts that listen.
- **D4 - e-signature in Solo (spec §7.6, user decision).** The block draws its heading, meaning, the
  host's hint and the host's error, with no login or password fields and no `Sign as: <role>` line,
  because `roleName` is not enforced. The phone's screen lock is collected when the button is pressed
  (Plan 5), so the gate is fed a fixed "complete" draft (`SignatureMode.DeviceLock`) and the
  e-signature never blocks it. `computeValidation` itself stays an exact port. Since the phone pass the
  host can also make the block a button (`FormHost.onSign`): a tap collects the screen lock at once, and
  `FormHost.signatureDone` shows a check before the hint.
- **D5 - timers live in the step form state, not in the composition.** They start when the state is
  created (step entry), so a hidden timer still runs (§P.1). Redrawing after a rotation or tier change
  cannot restart them. One form-level ticker drives them from the wall clock.
- **D6 - decimal comma.** A number field turns every typed `,` into `.` before the §R.3.1 filter,
  because some Android keyboards only offer a comma. The stored value only ever holds what the
  reference accepts.
- **D7 - no voice yet.** Voice input gets a slot only: `FormHost.fieldTrailing` on `textInput` and
  `textarea`, filled by Plan 5.
- **D8 - media.** Images: `http(s)` URLs go through Coil, `data:` URIs are decoded by the renderer, and
  anything else goes to a host `ImageResolver` (Plan 4 supplies package images); "none" draws the
  placeholder box. Direct video shows a poster (an `http(s)` `posterUrl` goes through Coil, any other goes to the host
  `ImageResolver`; none draws no image, the play button still shows) and play button and creates the Media3 player only when
  tapped. YouTube plays in a WebView with the nocookie embed URL and never autoplays.
- **D9 - engine form delivery.** The engine's form delivery (§H.2) was a Plan 1 gap (`Cascade.kt`
  "Task 9: formSources" TODO); it is fixed in Task 7 so the renderer gets the forms the engine ships.
- **D10 - number fields while typing (phone pass).** The §R.3.1 error waits while the field has focus and
  its text can still become a number (`-`, `-1.`, `.`); leaving the field shows it. `NumberText.showsError`
  itself is unchanged. A number field also has a `±` button (description `Change sign`) that adds or removes
  the leading minus and focuses the field: the Samsung keyboard's number pad has no minus key, and Compose
  cannot ask for a signed number pad.
- **D11 - password visibility (phone pass).** A password field has an eye button (`Show password` /
  `Hide password`) that turns the masking off and on. The stored value is the same either way.
- **D12 - YouTube minimum size (phone pass).** YouTube shows no picture in a player smaller than 200 x 200
  (its Required Minimum Functionality), so a half-width YouTube block on a phone in portrait played sound
  only. A YouTube block whose cell is under 200 dp wide takes the whole row (`widenCells`: span 12, the row's
  lines wrapped again in order), and its player is at least 200 dp tall (the picture is letterboxed).
  Direct video and every other block keep the authored layout.

## Rulings made during execution

- **R1 - legacy footer (Task 12).** `withStepButtons` turns the job-less `ks-button` of the kitchen
  sink into the job Continue, so nothing is added there; the test asserts the converted button stays in
  the sticky footer while scrolling. A button is *added* only when the step lacks the job: a document
  without buttons gets `pilot-step-button-3` (Continue), and `edge-buttons-continue.json` on a Yes/No
  step gets `pilot-step-button-3` and `-4` (Yes, No). On a Continue step that same document converts all
  three of its buttons and adds none. Spec §K.4 wins over the plan text.
- **R2 - instrumented runs use only the emulator** (`emulator-5554`, API 37), never a physical phone.
- **R4 - `FormHost.fieldTrailing`** is `@Composable (fieldName: String, insert: (String) -> Unit) -> Unit`.
  Text passed to `insert` goes through the same edit filter as typed text; a refused insert emits nothing.
- **R5 - test APK target SDK.** The library modules' test APKs default to `targetSdk = minSdk` (26),
  which makes API 37 show a "built for an older version of Android" dialog. `formkit`, `data` and
  `script-android` set `testOptions { targetSdk = 36 }` (`compileSdk` is 36).
- **R7 - the gate feeds the buttons.** When `FormHost.jobs` is empty, `StepForm` derives the job states from
  `buttonStates(kind, state.gate, signatureField, locked, ...)` and hands the same map to the button bar, the
  in-form job buttons and Ctrl+Enter. `StepForm` takes `locked: Boolean = false`. A host that passes `jobs`
  wins.
- **R8 - cleartext http for media.** The app's `network_security_config.xml` sets
  `<base-config cleartextTrafficPermitted="true">`. Spec §7.4 says http(s) media load as authored, and plant
  servers are often plain http. No script runs in images or ExoPlayer, and the YouTube WebView stays
  confined to the https nocookie embed.
- **R9 - keep `KeyboardType.Decimal`** for number fields; the minus key on OEM keyboards is a Plan 5 manual
  check (see below).
- **WebView confinement (Task 11).** The YouTube WebView is confined to the nocookie `/embed/` URLs
  (`isAllowedEmbedNavigation`); any other navigation is refused.
- **Image decoding (Task 11).** `DefaultImageResolver` decodes `data:` URIs with a strict base64
  decoder.

## Known deviations from the reference

- **R3 - header weight.** A header with `fontWeight: normal` is drawn not bold, following FormKit spec
  R.1's explicit text. The reference renderer draws `<h2>` bold anyway (no CSS resets the browser's h2
  weight), which is a reference defect.

## What Plan 5 must do

All done in Plan 5 except the phone half of the R9 manual pass. App tests are in
`app/src/androidTest/kotlin/com/trajectorypro/solo/`; the manual pass is in `app/OPERATOR_APP_NOTES.md`.

| Item | Status and tests |
|---|---|
| Submit bodies and error handling as §H.6-H.8; the signature never in `values`, never on No | Done. Item 13 above. |
| Drafts: restore only for the same step instance; clear on success and on sign-out | Done (no sign-out in Solo). Item 14 above. |
| New `StepFormState` when `stepInstanceId` changes, kept across configuration changes | Done. `RunViewModelTest.theFormStateAndItsTimerStartSurviveRecreation`, `.theFormStateAndItsTimerStartSurviveANewViewModelOverTheSameSavedState`, `.aResumeShiftKeepsTheFormAndTheSubmitCarriesTheNewStart` |
| Seed with `seedValues(document, prefill)` plus the draft | Done (`newFormSlot`). `RunViewModelTest.backShowsTheReactivatedEarlierStepWithItsPrefill`, `.typedValuesAreSavedAsADraftAndRestoredForTheSameActivation` |
| Build the document with `prepareStepDocument(...)` | Done (`newFormSlot`). Covered by `RunEndToEndTest.oneRunFromStartToFinished` |
| Cap the form column at 1088 dp | Done (`RunScreen.FORM_MAX_WIDTH`, `widthIn(max = 1088.dp)`). No dedicated test; checked by code reading |
| `FormHost.fieldTrailing` with voice input, same edit filter (R4) | Done. `VoiceInputTest.readyAppendsTheDictatedTextToATextField`, `.aNumberFieldRefusesDictationWithLetters`, `.aNumberFieldTakesDigitsFromDictation` |
| BiometricPrompt before submit; outcome via `signatureHint` / `signatureError`; `SignatureMode.DeviceLock` | Done. `SignatureFlowTest` (8 tests) |
| `compact` from the top bar's width; Back and Stop exactly once | Done. `RunScreenTest.at400dpBackIsInTheTopBarAndStopInTheMenu`, `.at900dpBackAndStopAreInTheRowOnly`, `.withoutAllowStopThereIsNoStopAt400dp`, `.withoutAllowStopThereIsNoStopAt900dp` |
| `locked = true` while a submit is in flight | Done. `RunViewModelTest.aDoublePressSendsOneSubmit`, `.aDoubleTapOnAnAcceptedStepSendsOneSubmit` |
| Manual phone and tablet pass (R9) | Emulator half done in Plan 5 Task 14 (see `app/OPERATOR_APP_NOTES.md`). The phone items (Samsung keyboard minus key, real fingerprint, real dictation, video after a real screen lock, a tablet) are still open. |

The R9 checklist, for reference:
  - landscape with a tall sticky footer (the scroll region can starve);
  - the minus key in number fields on a Samsung keyboard (`KeyboardType.Decimal`); add a ± affordance if missing;
  - TalkBack labels, including a possible double label on inputs;
  - dark mode with the Material components;
  - video after the screen locks (the player pauses on stop and is not resumed);
  - a visual look at the debug preview (Form Preview launcher icon in debug builds).

Plan 4 supplies an `ImageResolver` for package images, and video `posterUrl` must go through it too.
