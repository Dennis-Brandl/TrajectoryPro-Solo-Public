# Scheduling notes (Plan 6)

What Plan 6 (`:scheduling`, the schedule tables in `:data`, the Schedules tab and History passes in `:app`) decided
while it was built, and what to try by hand on a phone. Plan: `docs/superpowers/plans/2026-11-20-plan-6-scheduling.md`.
The full text of each ruling and the ported-test map are in `scheduling/SCHEDULING_CONFORMANCE.md`; this file has
one line per call, with the reason.

## Try on your phone

The emulator suites prove the rules. These are the things to see with your own eyes. Alarms, the run service and
notifications came in Plan 7 (see `BACKGROUND_NOTES.md`, which has its own "Try on your phone"). The
scheduler also runs at once when the app comes back to the foreground (a slot slept through in deep sleep fires
then, late or missed by the tolerance), when the clock is set, and when the time zone changes (the Runtime moves
to the new zone before an old-zone time can fire).

- **A 1-minute interval.** Make a Master with one workflow on `interval` every 1 minute, Enable it, and stay on
  Running: a new `RW-n` should appear each minute, labelled `RS-n / occurrence k`. After a few, History should show one
  `RS-n pass k` row per finished pass among the runs, newest first.
- **A chain.** Give the item a chained workflow on `completed` with a value from the parent (`trigger.output`).
  Finish the parent: the child should start at once, with the value filled in. Open the pass in History: the child
  sits under the parent with `↳`, and its starting values show the value. Abort a parent: the child reads
  `Not triggered`.
- **Pause across a finish.** With a chain, Pause the Runtime while the parent is still running, then finish the
  parent. The child should not start (it is held). Resume: the dialog should offer the held chain, ticked; Confirm
  starts it.
- **The Resume dialog.** Pause a 1-minute interval for 3 minutes, then Resume. The dialog should say how many
  starts were missed and offer all / latest / skip, with no default and Confirm off until you choose.
- **A time-zone change.** Enable a daily at a time a few minutes ahead. In Android Settings, switch the zone (for
  example to one hour west), with the app open or in the background. The Runtime's next start should still read the
  same local time at once, and its log should say `Time zone changed from … to …`; at the old zone's instant
  nothing fires.
- **The app closed past a slot.** Enable a daily a few minutes ahead and close the app (swipe it away).
  - Reopen it within the late tolerance (Settings → Late start tolerance, default 15 minutes): the run starts at
    once, and the pass reads `(started late)`.
  - Do it again, but reopen after the tolerance: nothing starts; the Schedules tab badge and the card say missed
    starts need a decision. Open the Runtime and decide. Reopen the app again: nothing fires twice.
- **History pass detail.** Tap a pass: the header (Schedule, Scheduled, Ran, Result), `Times are in {zone}.`, and
  each workflow with its version, ending, label, times, failure detail and starting values. Tap a run label: it opens
  that run's History record.
- **Typed dates and times in the editor.** Type `630` in a times field: it should become `06:30`. Type `ab`: the
  field keeps it and says `Use HH:mm, for example 06:00.`
- **TalkBack on the Schedules tab and a pass.** Swipe through a Runtime card, the Resume dialog and a pass record.

## Design calls made while building

### Solo rulings (the plan's, S1-S10)

| # | Call | Why |
|---|---|---|
| S1 | An item names its workflow by library lineage `oid` (name frozen for display), resolved at Enable in the S1 state order; Superseded / Obsolete / Needs-v2 refused. | Two lineages may share a `local_id`; the editor picks from the library. |
| S2 | One zone: the phone's, read at each call. A Runtime stores the zone it computed in; the tick moves calendar patterns to a new zone and logs `time_zone_changed`. `once` is frozen to an instant at Enable. | No work centers on a phone; a daily 07:00 must stay 07:00 local after travel. |
| S3 | The actor is `User(signer name or "You")` or `System`. | Single user; the event log still says who acted. |
| S4 | One `ScheduleStore.transaction` per unit; the engine's `createInstance` joins it on the device; no savepoints. | A run and its item-run row commit together or not at all; unique keys keep a retry once-only. |
| S5 | Start order is the engine's `(queuedAt, updatedAt, runtimeNumber)`. | Runs created in one unit share `queuedAt`; creation order breaks the tie. |
| S6 | The tick runs inside `EngineRuntime.settle()` (pump again while it created runs, at most 3 rounds); no polling. | Chains start in the same settle in which their parent ended. |
| S7 | `RS-n` is one app-wide counter, never reused. | Remove keeps the row. |
| S8 | Master `revision` +1 per save that changes content; changes kept in `master_schedule_change`, which outlives a delete. | Replaces the reference's audit-log read. |
| S9 | A scheduled run carries `triggeredBy = "schedule"` and `scheduleLabel = "RS-12 / occurrence 7"`. | Running and History rows say which schedule started a run. |
| S10 | No Run Once and no Manual pattern [user, 2026-11-20]. | A one-off start is done from the Available tab. |

### Controller rulings (R1-R16)

| # | Call | Why |
|---|---|---|
| R1 | A frozen `once` is stored as `{"type":"onceAt","at":…}`; only `parseStoredRecurrence` reads it. | A frozen Runtime must round-trip; a definition must not contain one. |
| R2 | The Enable dialog was built in Task 12 and reused in Task 14. | Its test lived in Task 12. |
| R3 | A local time in a fall-back overlap takes the earlier offset, `once` included. | "A time that happens twice fires only the first time" (reference design §4.3), as the calendar patterns do. |
| R4 | A calendar time in a spring-forward gap fires at the gap's end. | The reference test pins it. |
| R5 | Master names are unique under an ASCII-only case fold. | Matches SQLite `NOCASE`, so both stores agree. |
| R6 | A zone change moves only calendar patterns; `interval` stays in its Enable zone, `onceAt` is an instant. | S2: once / interval local times are read at Enable and not moved. |
| R7 | Enable refuses a fixed value over 10,000 characters (`PARAM_INVALID`). | Design call P13's cap, the reference's validation rule. |
| R8 | A missed window ends at the tick's `now`. | The reference code and its test; later slots of the window would be lost otherwise. |
| R9 | The zone step skips a Runtime with a due slot, a catch-up, no next slot or a pause, and never refires a day already fired. | Protects once-only. |
| R10 | Slots skipped by flying east are recorded on the `time_zone_changed` event (count, first, last). | Not silent, without opening a zone-bound missed window. |
| R11 | `nextWakeAt` also wakes for the second look at a lost run. | A lost run is confirmed with nothing else going on. |
| R12 | Resume and its preview read the Runtime's stored zone. | Consistent with R6 / R9: the window is read in the zone it was opened in. |
| R13 | A pass records each run's real engine start (`RunEnding.startedAt`). | A held chain resumed later must not show the time it was held. |
| R14 | The library delete guard asks `scheduleUsing(masterId)` for a label. | The refusal copy names the schedule (`Schedule {label} uses this version…`). |
| R15 | The editor uses typed `yyyy-MM-dd` / `HH:mm` fields, offers the lineage representative version only, saves a new Master without a reason, and enables only with no unsaved edits. | Covers the common case now; polish (pickers, other versions) later. |
| R16 | Times accept `HH:mm`, `H:mm`, `HHmm`, `Hmm` on a text keyboard; a bad time stays with `Use HH:mm…`; the editor draft survives process death. | Review: the Number keyboard had no `:` and edits were lost on process death. |

### Port rulings (`:scheduling`, T1-T11)

| # | Call | Why |
|---|---|---|
| T1-1 | The unknown-type message drops `manual` (and lists `onceAt` for stored recurrences). | S10, R1. |
| T1-4 | An unknown zone is refused where its `ZoneId` is made. | `java.time` throws `DateTimeException`, not `RangeError`. |
| T1-5 | `range.endAfter` at most 2147483647. | Slot numbers are `Int`. |
| T1-6 | Recurrences are typed values; `toJson` writes a canonical form (`24:00` as next day `00:00`, sorted times). | `java.time` types; one stored shape. |
| T1-7 | Instants are compared through their ceiling millisecond. | Slots fall on whole milliseconds; strict after / before stay exact. |
| T1-8 | `describeRecurrence(OnceAt)` reads as the `once` it came from. | Run Once wording is gone (S10). |
| T2-1 | `workflow` is `{oid, name, version?}`; a missing `oid` is `DEFINITION_INVALID`. | S1. |
| T2-2 | Empty `params` / `chain` are left out of `toJson`. | Absent, `{}` and `[]` are the same value. |
| T2-4 | Lone surrogates are found by a loop, not a regex. | Java regex reads surrogate pairs as code points. |
| T4-1 | "Changed" compares the canonical `toJson()`. | No `definition_hash` in Solo. |
| T4-2 | A create with no reason records `Initial version`; a replace needs one. | Design §12d. |
| T4-4 | The name conflict keeps the reference message ("…already exists here"). | Verbatim port; "here" is now the phone. |
| T5-1 | Resolution via `ScheduleCatalog.versions(oid)`; "in force" = `Effective`; newest by `compareVersions`. | No `effective_from` in the library. |
| T5-2 | "in that work center" reads "in the library". | No work centers. |
| T5-5 | No locks and no re-read in Enable. | Single writer on the engine thread. |
| T5-6 | The preview gives 3 first starts. | Fits the phone dialog. |
| T5-8 | Enable freezes the phone zone, a `once` as `onceAt`, each item's spec and filled-in literal defaults. | Review Focus 3: a reload or delete does not change a live Runtime. |
| T6-2 | The tolerance comes from Settings (5 / 15 / 30 / 60, default 15). | Spec §8.3; no system setting table. |
| T6-3 | No `FOR UPDATE SKIP LOCKED`; each due Runtime gets its own unit, re-checked inside. | Single writer (S4). |
| T6-4 | Every `failed_to_start` reason is found before `createRun`; any other exception rolls the slot back for a retry. | No savepoints (S4). |
| T6-8 | Item-run ids are UUIDs made before `createRun`; events carry ISO instants with milliseconds. | The run carries its item-run id; text matches JS `toISOString()`. |
| T6-9 | One `TickContext` for the app's lifetime. | Its log-once memory and lost-scan clock live there. |
| T7-1 | A run's ending comes from `ScheduleEngine.ending(instanceId)`. | No join on `runtime_history` across modules. |
| T7-2 | A lost run takes two looks (`lostSeenAt`), at most one scan a minute. | Replaces "row over a minute old" without trusting a clock that moved. |
| T7-3 | The zone step runs before and after firing. | A due slot fires in the zone it was due in, and the Runtime still moves in the same tick. |
| T7-4 | `nextWakeAt`: `now` while work is pending, else the earliest next slot (and the lost-run look). | The app arms its wake from it (S6). |
| T8-2 | Held chains on Resume are `startHeld` / `skipHeld` sets; an unnamed one starts. | The reference default is start. |
| T8-3 | Missed windows and catch-up read the stored zone. | R12. |
| T8-5 | One added store read, `occurrenceTimes`. | The reference's two range queries. |
| T8-6 | Catch-up: chains first, then slots, interleaved by cursor; 50 / 20 / 100 per call. | Reference limits, single writer. |
| T9-1 | A pass's `firedAt` holds its start (the earliest workflow start). | The reference's `startedAt`. |
| T9-2 | No History delete or purge of passes. | Solo History has no delete. |
| T9-4 | `masterChanged` compares `revision`; `newerVersion` uses Enable's own pick. | No `definition_hash`; one rule for "newest". |
| T9-5 | A Runtime detail shows the newest 50 occurrences and 50 events. | Bounded reads on a phone. |
| T9-6 | Event text is event-text.ts verbatim, plus `Time zone changed from … to …`. | S2. |
| T11-1 | The tolerance is read at each fire from Settings. | A Settings change must reach the one `TickContext`. |
| T11-3 | A wake that is already due waits 1 s, doubling to 60 s while the tick does nothing. | No spin on a catch-up or chain that keeps failing. |
| T11-4 | A library version is not deleted while an active or paused Runtime uses it. | Review Focus 3. |

### App rulings (Tasks 11-15)

| # | Call | Why |
|---|---|---|
| A1 | Reference copy wins over the plan's draft copy (clock note, next start, version line). | The port rule. |
| A2 | The clock note reads `Times are in {zone}, where it is now {time}.`; the Enable dialog says `In the phone's time zone ({zone}).` | No work centers (S2). |
| A3 | The empty Runtime list drops "Run Once or". | S10. |
| A4 | Needs-attention words and the disabled-Enable reason show as visible lines, not tooltips. | A phone has no hover. |
| A5 | "Decide missed starts" is in the Runtime detail's ⋯ menu for an active Runtime with a missed window. | The reference's outage control. |
| A6 | Disable is a Disable / Re-enable button, not a switch. | The reference. |
| A7 | Runtime times show in its stored zone, else the phone's. | The reference's `view.timeZone`. |
| A8 | Late start tolerance sits in Settings with the help line "A scheduled start this late or less still starts; a later one needs your decision." | §8.3 setting; the reference has no copy. |
| A9 | Test method names are camelCase, not back-ticked sentences, in `:app` device tests. | minSdk 26 DEX refuses spaces in method names. |
| A10 | History lists passes with runs, newest finished first, the newest 500 of both together. | Design §12c: one list. |
| A11 | A Result chip shows workflow runs only; only the All category chip shows passes. | §12c (state filter); a pass can start workflows of several categories. |
| A12 | A pass row is MissionXO's: `Schedule {name}`, Done / Problems, `RS-n pass k · {outcome} · finished HH:mm · {duration}`. | The phone layout of the reference. |
| A13 | The pass record is `history-pass/{id}`, read once; times are in the phone's zone (`Times are in {zone}.`). | A pass never changes; Solo passes store no zone (T9-1, S2). |
| A14 | The pass record has no Delete and no Work center line; a run label opens the run (live) or its History record. | Solo History has no delete; no work centers. |

## Deferred

- ~~Material date and time pickers in the editor (R15).~~ Done after Plan 7: each date and time field keeps its typed
  entry and gains a picker button (`PickerFields.kt`); the New time picker adds its time at once.
- ~~Pinning a version other than the lineage's representative in the editor (R15).~~ Done after Plan 7: the Version
  menu lists every stored version newest first (`ScheduleGateway.workflowVersions`); Superseded, Obsolete and Needs-v2
  versions are listed but cannot be chosen; a pinned item shows that version's parameters and is warned about when
  the version is gone or retired.
- Alarms, the foreground service and the 60-minute inexact tolerance (Plan 7; see the roadmap).
