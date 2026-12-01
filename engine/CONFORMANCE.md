# Engine conformance report (Plan 1)

`:engine` is a behavioural port of the reference Mission Engine (spec: `docs/MISSION_ENGINE_SPEC.md`).
This report records what was run against it, what was skipped and why, where Solo deliberately
differs, and which Appendix X quirks the port reproduces.

Result of `./gradlew :engine:test :script-graal:test :app:assembleDebug` with
`ExecutionConformanceTest.ENABLED = [".*"]`: BUILD SUCCESSFUL.
`:engine` 601 tests, 0 failures, 0 errors, 0 skipped (`:script-graal` suites also green).

## 1. Fixture counts

Vendored fixtures live in `engine/src/test/resources/conformance/` (see `PROVENANCE.md`).
There are 94 fixture files: execution 37, parameters 8, resources 13, validation 36
(PROVENANCE's manifest of 82 predates the local additions to execution and validation).
The three `res-validation-*` fixtures sit in `resources/` and run in the validation suite.

| Category | Files | Run | Passing | Skipped |
|---|---|---|---|---|
| validation (36 + 3 `res-validation-*`) | 39 | 39 | 39 | 0 |
| execution | 37 | 33 | 33 | 4 |
| parameters | 8 | 8 | 8 | 0 |
| resources (non-validation) | 10 | 10 | 10 | 0 |
| **Total** | **94** | **90** | **90** | **4** |

Suite sizes: `ValidationConformanceTest` 43 tests (39 fixtures plus 4 extras); `ExecutionConformanceTest`
52 tests (33 + 8 + 10 = 51 fixtures plus the pattern-sanity test).

Every fixture that is not in `KnownSkips` passes. Exactly 4 are skipped, nothing else.

## 2. Skip list (`KnownSkips`)

| Fixture | Set | Reason |
|---|---|---|
| `exec-child-001` | `referenceFailures` | Fails in the reference runner itself: `Trace length mismatch: expected 4, got 6`. |
| `exec-child-002` | `referenceFailures` | Fails in the reference runner: `Workflow state: expected "COMPLETED", got "RUNNING"`. |
| `exec-child-003` | `referenceFailures` | Fails in the reference runner: `Validation failed: MISSING_REQUIRED_FIELD`. |
| `exec-action-proxy-001` | `deferredToV2` | Needs ACTION PROXY execution against an action server (v2). |

The three reference failures are fixture defects at the vendored commit (`fcec3987`). Child-workflow
behaviour is instead covered by the ported `ChildWorkflowsTest` (all 17 cases of child-workflows.test.ts).

`val-struct-002` is the one deliberate divergence from the reference baseline. The reference
runner fails it (`UNBOUND_FORM_INPUT` is fatal at the vendored commit). The engine downgraded that code
to a non-fatal warning on 2026-08-10 (PROVENANCE ruling), so Solo passes it. Since 2026-11-23 Solo raises
no `UNBOUND_FORM_INPUT` at all (binding a form input is the author's decision; user ruling), which
`ValidationConformanceTest` asserts.

`KnownSkips.deferredToV2Tests` lists reference test files not ported at all (Action-Property bindings,
v2): `gate-bindings.test.ts`, `gate-property-events.test.ts`, `script-bindings.test.ts`.

## 3. Reference test files: ported and skipped

Skip reasons: DB = needs the SQL layer or work-center DAOs; HTTP = needs the Hono API; AS = needs an action
server or broker (v2); MU = multi-user (claims, roles, work centers; not in standalone Solo).
Ported tests are in `engine/src/test/kotlin/com/trajectorypro/solo/engine/ported/` unless noted.

| Reference file | Ported | Skipped (reason) |
|---|---|---|
| validator / validation fixtures | `ValidationConformanceTest`, `CapabilityCheckTest` | none |
| routing.test.ts | 10 of 10 (`RoutingTest`) | "I1" was deferred from Task 8 (needs Send/Receive) and is present in `RoutingTest` |
| properties.test.ts | 25 of 26 (`PropertiesTest`) | `applyInputOverlay` case (AS, v2) |
| shared-properties.test.ts | 18 of 18 (`SharedPropertiesTest`) | none |
| input-bindings.test.ts | 0 of 9 | all 9: Action-Property bindings / `WAITING_PROPERTIES` (AS, v2) |
| script-repeat | `ScriptRepeatTest`, incl. TRY, GOTO-fresh-state, child, pause/stop/abort carry-forwards | none known |
| gate-execution, gate-timed, gate-timer, step-handlers (gate/repeat helpers) | `GateExecutionTest`, `GateTimedTest`, `GateTimingHelpersTest`, `RepeatingRunnerTest` | sandbox-hardening cases (covered in `:script-graal`) |
| gate-armed | `GateArmedTest` (no-action-server cases) | STOP sent, gate-initiated STOPPED terminal, STOP unsupported, action-failure teardown, RETRY re-arm, GOTO sweeps, STOP retry, timed armed gate with STOP (AS, v2) |
| gate-bindings, gate-property-events, script-bindings | none | whole files (AS, v2) |
| try-catch.test.ts | `TryCatchTest` (4) plus the fixture loop | none |
| workflow-try-fallback.test.ts | `WorkflowTryFallbackTest` (8 own cases + 9 child-escalation cases, ported in Task 13) | none |
| resources.test.ts | `ResourceManagerTest` | `getSnapshot()` equality (strings come from mission-control-db; compared via `toJson()` instead) |
| resource-amount-property.test.ts | 25 of 25 | none |
| sync-partners.test.ts, sync-partners-env.test.ts, resources.test.ts "Synchronize with N partners" (2026-11-27) | all, in `SyncPartnersTest` (27) | none (the env cases seed the registry with `importEnv`; Abort and Clear sync go through `MissionEngine.abort` / `clearSync`) |
| registry-verbs.test.ts | 13 of 13 | none |
| env-cross-workflow-release.test.ts | 6 | retention sweep (C.8.4; not in the engine core) |
| env-resources-cancel.test.ts | 12 of 12 | none |
| controls.test.ts | 18 (+7 child cases in Task 13) | every action-backed pause/stop/resume case, Critical 2/4, I2 heartbeat, M2, Important 2 timeout, "stop with a live child action" (AS) |
| operator-stop-cleanup.test.ts | 10 (+ child case in Task 13); "parked WAIT ALL without a row: unchanged" is ported with its assertion intentionally inverted (Solo settles `stopped`, section 4) | "RETURN with a parallel live action" (AS) |
| operator-abort-cleanup.test.ts | 8 | no-row ABORT+DELETE, confirm wait/timeout, C13 skip during halt, commands after commit, status-check confirm (AS) |
| operator-cleanup-edges.test.ts | 10 | skip with live cleanup action, second Stop during halting, pending aborts surviving restart, finalizeOrphanedActions scan race (AS) |
| operator-cleanup-gates.test.ts | 7 | "action invoked in aborting_cleanup" (AS) |
| operator-cleanup-nested-return.test.ts | 10 (last two without the live action) | pendingAborts / ABORT-DELETE assertions (AS) |
| operator-try-validation.test.ts | 6 of 6 | none |
| go-back.test.ts | 8 (+1 Solo case) | NOT_CLAIMANT, role-offer, after-commit claim failure, claim assertions (MU) |
| back-target.test.ts | 7 + sub-workflow boundary (Task 13) | none |
| force-complete.test.ts | 7 | internal route and Pilot route (HTTP); armed gate with running action (AS) |
| submit.test.ts | 13 + 2 Solo stopFromStep tests | 4 claim-guard cases (MU); HTTP route cases |
| child-workflows.test.ts | 17 of 17 | none |
| esignature.test.ts | 11 (ruled replacements, section 4) | "non-claimant" (MU), `SIGNATURE_NOT_MEMBER` (no work centers) |
| step-runs.test.ts | 18 of 18 | none (claimant becomes `submit(actor=)`) |
| history.test.ts | 8 | starting user, falls back to created_by, no starter leaves nulls (no user accounts or `started_by`) |
| DB, HTTP, work-center, broker, SSE, auth and presence tests | none | DB / HTTP / MU: not part of the standalone engine |

Solo-only tests: `SettleTest`, `OrderingTest`, `ReloadTest` (USER_INTERACTION, timer GATE, repeating
SCRIPT, child), `EnvResourceSharingTest`, `EnvRegistrySerializabilityContract`, `InMemoryEngineStoreTest`,
`RoutingOutgoingTest`, `ScriptStepTest`, `DueWorkApiTest`, `DueWorkFixRound1Test`, `JsValuesTest`,
`JsonbOrderTest`, `SpecParseTest`, `WrappedScriptRunnerTest`, `SampleWorkflowsTest` (every sample `.WFmaster`: validity,
warnings and capability verdict pinned), `PumpFairnessTest`, `StartFailureTest`, `BusyInstanceTest`,
`SubmitActivationGuardTest`, and from Plan 5 Task 1 `ReadModelsTest`, `WhereYouAreTest`, `EngineErrorMappingTest`.

## 4. Deliberate divergences from the reference

Conformance harness
- The harness converts non-string starting-parameter and `setup.initialProperties` values (numbers, booleans) with
  `JsValues.stringOf` (JS `String(v)`) before handing them to the engine, whose `createInstance` and
  `harnessInitialProperties` take string maps (the reference accepts raw JSON values there).

Legacy forms (after Plan 7)
- `SpecJson.parseElement` gives a step with a v1 `form_layout_config` and no `form_document` a derived
  `form_document` (`LegacyForms`, a port of FormKit's v1 -> v2 converter and Mission Designer's layout hydration),
  as Mission Designer does when it imports a 4.0 package (JSON_SCHEMA.md §1.12.2). Before, Solo's FormKit renderer
  had no document to draw and a 4.0 step showed only its Continue button. Ids are `{stepOid}-v1-{n}`; an element of
  unknown type is skipped; a dropped locked Yes/No footer fills unset `yes_no_config` labels. Value capture still reads
  `form_layout_config` (same `fieldName` / `outputParameter`).
- Countable resource commands (`LegacyResourceCommands.kt`): Mission Designer exported Acquire/Release on a
  `"countable use with pool limits"` resource as plain `Acquire` / `Release` with an `amount` until 2026-08-10; the
  reference rejects those with `INVALID_RESOURCE_COMMAND` ("Acquire not compatible with resource type ...").
  Solo reads them as `Acquire Pool Amount` / `Release Pool Amount` (same amount), in the validator and the parser,
  as Designer's importer does.

Validation (Task 3)
- `UNBOUND_FORM_INPUT` is not raised (see section 2); `ESIGNATURE_MULTIPLE_BLOCKS` still is.
- Phase B uses a small built-in evaluator (`SchemaCheck.kt`) for the keywords `workflow-schema.json` uses,
  instead of ajv. Error order follows ajv `allErrors`; unusual multi-error documents could differ.
- A non-object root or wrong-typed `steps`/`connections` returns `MISSING_REQUIRED_FIELD` instead of throwing.
- The v1 capability check (NeedsV2) also counts a GATE's `gate_config.action_property_bindings`.

Execution core (Task 7 and later)
- Scheduling order is deterministic: `(updatedAt, runtimeNumber)` for instances, `(createdAt, seq)` for rows
  (reference: unspecified / random uuid). `StepRow.seq` is store-assigned on first upsert.
- Runtime-ID `now` is the engine clock. Submit, Back and forceComplete on a busy instance (the per-instance lock is
  held by another unit of work) return `INSTANCE_BUSY` instead of waiting; `NOT_RUNNING` means the run truly is not
  running. Control requests do wait for the lock (E.8.5). Codes are listed on `SubmitOutcome`.
- A unit-of-work family (start queued, advance READY, control pass) whose first lockable candidate does no work (a
  resource-blocked run that only rotates, a `stopping` run with nothing to drain) tries the next candidate instead of
  ending the cycle, as the due-work unit already did. The reference claims exactly one instance per unit and relies on
  its worker's idle re-poll; with the host's `pumpUntilQuiet` that would stall a ready run behind an idle one.
- Any throw out of the start transaction (not only `StartRecoveryFailedError`, loop.ts:725-732) goes through
  `recoverFailedStart` (count `startAttempts`, rotate `queued_at`, settle `errored` at 3), so a poisoned queued run
  cannot stay queued-oldest and block every later start. Accepted trade-off: a transient store failure during start
  also counts, so three in a row settle the run `errored`. The local store makes these rare, and a run stuck queued
  forever is worse.
- `submit` takes an optional activation token (`expectedStepRowId`, `expectedStartedAt`, from `WaitingStep`). A cycle
  re-entry reuses the row id with a new `started_at`; a submit whose token no longer matches is rejected
  `STEP_NOT_WAITING` and writes nothing. Without a token behaviour is unchanged.
- The engine's public reads (`instance`, `properties`, `waitingSteps`, `nextWakeAt`, `resourceRegistry`) and the
  pre-lock checks of submit / forceComplete go through `EngineStore.read` (committed state, no wait for a writer).
- `STEP_NOT_FOUND` / `STEP_NOT_WAITING` rejection codes are Solo additions around the reference's plain errors.
- Retention sweep (`sweepFinished`, port of sweep.ts `runSweep`): one device-wide work center, so no round-robin and
  the retention is a parameter (default 3600 s, the reference's `finished_retention_secs` default) instead of a
  work-center column. Registry waiters of deleted instances are removed from the registry document in the batch's
  transaction (reference: FK cascade). A candidate whose instance lock is busy is skipped and the batch comes back
  short, ending the run (reference SKIP LOCKED substitutes other rows inside the LIMIT); the next tick continues.
- `EnvResourceRegistry.log` keeps the newest `REGISTRY_LOG_RETAIN` (500) entries; the reference's log is unbounded.
- `formValues`: `null` means "not given", `{}` means "given" (the reference conflates them).
- Join tracking uses expected-order lists (reference: SQL order, unobservable).
- Gates with bindings, and repeating scripts with step-level bindings, fail loudly with
  `... bindings require a dispatching action invoker` (v1 has no action client).
- `SharedPropertyTier.takeDirty` sorts ordinally (reference: `localeCompare`); it only affects DB lock order.

Resources (Task 11)
- One device-wide `EnvResourceRegistry` document replaces the work-center registry tables. The env resource
  key is `<envOid>:<name>` wherever the reference uses the bare name (managers, waiters, holders, `envHolds`).
  Ported assertions read e.g. `env-slots:Slots`.
- Environment resources must be imported first (`importEnvironmentDefinition`); nothing auto-imports.
  An unregistered key errors with a Solo-worded message.
- Registry verbs write `OPERATOR` trace lines plus a registry `log` entry (not a control event; E.2.8 restricts
  that table to stop/abort). After each env write-back the snapshot is re-read, so a second `persist()` in one
  transaction is idempotent (the reference would re-insert own waiter rows). Behaviour is identical otherwise.
- Not ported: the legacy pre-Phase-2a env fold, harness `setup.resources`, workflow-tier instance verbs. The
  untracked `release` verb is exposed since Plan 9 as `MissionEngine.releaseUntracked`, with the public read
  `EnvResourceRegistry.untrackedCapacity(key)` (Resources screen).

Controls (Task 12)
- Stop over a step-level-paused screen (non-proxy PAUSED/WAITING_ACTION row, no action instance) cancels the row
  like WAITING_USER (run `stopped`, `CANCELLED`, `wake_at` null). The reference leaves it, and the run hangs in `stopping`.
- Stop over a parked WAIT ALL (EXECUTING, no action) cancels the join (run `stopped`, `wake_at` null) whether or not
  the root has an `OPERATOR_STOP` row, so the run settles `stopped`. The reference cancels it only with a row
  (control.ts:480-483, 529-541) and otherwise hangs in `stopping` until an abort (Appendix X.C 10). No v1 action can feed
  the join once the drain has cancelled its branches. A run must never hang on a phone.
- Resume of such a row restores WAITING_USER with no wake (it stays in `waitingSteps()`). The reference sets
  WAITING_ACTION due now (Appendix X.C 26). Proxy rows keep the reference behaviour.
- No action client: PAUSE/RESUME/STOP/ABORT commands, capability cache, unreachable-server waits and the
  send-failure undo are omitted, so pause settles at once and a confirmed abort never waits.
  `finalizeOrphanedActions` is not ported (the `pendingAborts` queue is written faithfully).
- `stop`/`abort` take an optional `reason` (new nullable `ControlEventRow.reason`, kept out of traces and history).
  Requests record `actorKind = "user"` with the actor string; traces use `[by <actor>]` / `(by system)`.
- `skipCleanup` and `forceComplete` are exposed; `forceComplete` returns `SubmitOutcome` (the summary is the OPERATOR
  trace line). `setInstanceValueProperty` is not ported.

Sub-workflows and e-signatures (Task 13, design 7.6)
- Signatures go through a `SignatureVerifier` (default `NoSignatureVerifier` refuses `SIGNATURE_REQUIRED`).
  Password codes become verifier refusals (audited `failed` row, step stays open); `SIGNATURE_SAME_USER` becomes
  success with `differentUserEnforced=false`; `ROLE_UNKNOWN` / `ROLE_MISSING` become success with
  `roleEnforced=false`; missing credentials become `Refused(SIGNATURE_REQUIRED)` with no row.
- The SIGNED trace detail is `<signer> as member` (never `<login> as <role>`). Signer login and display name are both
  the verifier's name; a failed row has an empty login.
- The gate lives in `MissionEngine.submit` (the reference gates only in the operator route). It applies to submit,
  button_press and yes; YES_NO `no`, fail, pause and resume are exempt. It fails closed on an unreadable spec and is
  re-checked under the lock. No conformance fixture contains an esignature block.
- `createdByStepInstanceId` / `createdByStepStartedAt` and `DuplicateChildCreationException` (E.2.1) are reserved:
  v1 children are step rows of the same instance and no v1 action creates a run, so nothing sets the columns and the
  in-memory uniqueness check cannot fire. They are kept for a later action-backed creation path.
- A verified signature is bound to the activation it was given for (step row id + `started_at`); submitCore re-checks
  it under the lock and rejects `SIGNATURE_REQUIRED` when the step re-parked or re-activated in between.
- Not ported: starter/user accounts, claims, work-center membership.

## 5. Appendix X quirks

Status key: reproduced (T) = faithful port plus a test or fixture asserting it; reproduced (C) = faithful code
port, no dedicated assertion located; changed = deliberate divergence; n/a = HTTP, Pilot, Designer or
multi-user behaviour outside `:engine`; not verified = no evidence located in code or tests.

X.A (Workflow JSON)
- 1 USER_INTERACTION conditions only via `button_press`: reproduced (C) (`Routing.kt` button `conditionValue` path).
- 2 Unmatched SELECT 1 routes all: reproduced (C) (`handleSelect1` stores no routing context when none matches).
- 3 SELECT 1 `<`/`>` are string comparisons: reproduced (C) (Kotlin `String.compareTo` = JS UTF-16 order).
- 4 YES_NO with no matching edge strands; unconditional edges do not fire on yes/no: reproduced (C) (`Routing.kt`).
- 5 Starting params leak into inputs only in the start transaction: not verified.
- 6 Script/GATE input ids must be JS identifiers: not verified.
- 7 `form_layout_config: []` disables form capture: reproduced (C) (`StepHandlers.getFormElements`, an empty array yields no elements).
- 8 Validation ignores children: not verified.
- 9 Child outputs read by id, not target: reproduced (T) (`ChildWorkflowsTest`; `completeChildWorkflow` reads by output id).
- 10 Schema type errors reported as `MISSING_REQUIRED_FIELD` with a bare ajv message: reproduced (T) (struct phase-B fixtures).
- 11 Warning codes lost in WARNING trace rows: reproduced (C).
- 12 `validate(null)` throws: changed (returns `MISSING_REQUIRED_FIELD`).
- 13 ACTION PROXY rule uses the raw `step_type`: not verified.
- 14 CATCH without `catch_id` fails as `ORPHANED_STEP`: reproduced (C) (`Validator.kt`; validation fixtures pass).
- 15 `release_on_catch` defaults true: reproduced (T) (`TryCatch.kt` `releaseOnCatch != false`; `WorkflowTryFallbackTest` release_on_catch cases).
- 16 (Resolved 2026-11-14) `resolveDefault` has a production caller via form sources: not verified (out of Plan 1 scope).
- 17 Last `is_default` option wins: reproduced (C) (`ScriptStep.kt` overwrites `defaultOption`).
- 18 Empty `resource_source_oid` not defaulted: reproduced (C) (`ResourceRules.kt`).
- 19 Environment resource shape unchecked: not verified.
- 20 Missing form geometry is `MISSING_REQUIRED_FIELD`: reproduced (T) (struct phase-B fixtures).
- 21 Designer exports `api_key`: n/a (the engine never reads it).

X.C (Execution semantics)
- 1 USER_INTERACTION routing unreachable via REST: n/a (REST); engine side is A.1.
- 2 WAIT ANY re-fires on every arrival: reproduced (T) (`RoutingTest` WAIT ANY re-fire).
- 3 SELECT 1 no match routes all, lexicographic: reproduced (C) (see A.2, A.3).
- 4 Zero routed connections strands the instance: reproduced (C).
- 5 Child ABANDON / malformed RETURN never completes, parent stays `WAITING_ACTION`: reproduced (C) (`ChildWorkflows.kt`; only an uncaught failure escalates).
- 6 Starting params in input maps only during start: not verified (see A.5).
- 7 Output snapshot keys differ by step type: reproduced (T) (`SettleTest`, `ScriptStepTest` snapshot assertions).
- 8 Step oid uniqueness across children assumed: reproduced (C) (behaviour undefined, not tested).
- 9 `started_at` at acquire uses the SQL clock: changed (engine clock; there is no SQL clock).
- 10 Stop without an `OPERATOR_STOP` row never drains a parked WAIT ALL: changed (Solo cancels the join and settles `stopped`; `OperatorStopCleanupTest` WAIT ALL with and without a row, section 4).
- 11 Paused submit accepts `resuming`; `fail` refused `NOT_RUNNING`; `stopping` refuses all: reproduced (T) (`SubmitTest`).
- 12 Back requires status exactly `running`: reproduced (T) (`GoBack.kt` check; `GoBackTest`).
- 13 `yes_no_config` never read by the engine: reproduced (C) (parsed in `SpecModel`, not consulted at runtime).
- 14 Runtime canonicalization maps only `SELECT_1`: reproduced (C) (`Cascade.canonical`; "not yet supported" throw).
- 15 `resolveDefaultValue` has no runtime caller: reproduced (C) (no engine path calls it in v1).
- 16 MATH auto-completes with no effect: reproduced (C) (`Cascade.kt`).
- 17 RETURN with no active catch dispatches with no context: reproduced (C) (`dispatchReturn`).
- 18 WAIT ALL never re-fires in a cycle; arrival on ERRORED/ABORTED/CANCELLED rows ignored: reproduced (C) (`materializeAndActivate` ignores live rows; `waitAllArrival`).
- 19 YES_NO submitted without `button_output` routes all: reproduced (C).
- 20 Pilot `backAvailable` looser than the engine: n/a (Pilot).
- 21 `step_run.step_instance_id` NULL for some `completed` runs: reproduced (C) (trace-before-row ordering).
- 22 `settleFailedInstance` leaves `wake_at` set: not verified.
- 23 Repeating-script and timed-gate deadlines keep running while paused: reproduced (T) (`GateTimedTest` pause-past-deadline).
- 24 SCRIPT error strings are V8-specific: changed (GraalJS wording).
- 25 `pending` instances never touched; Abort not legal from `pending`: reproduced (T) (`OperatorAbortCleanupTest` rules check).
- 26 Resume turns every PAUSED row into WAITING_ACTION: changed (non-proxy step-paused screens restored to WAITING_USER; section 4).

X.B (HTTP): n/a, the section describes the engine's HTTP/Pilot API. Exceptions: item 15 (signer name injected into
`form_values` under the block's `fieldName`) is reproduced (T) in `ESignatureTest`; item 8 (Back needs `running`) is
X.C 12; item 10 (`continue` discards the summary) is changed, since `forceComplete` returns `SubmitOutcome`.

X.D (Outbound calls, resources, signatures)
- 1-5, 11-14: n/a (action server, broker, trust policy; v2).
- 6 Starting parameters go to every SCRIPT/GATE as locals: not verified (see A.5).
- 7, 8, 9, 15, 19: n/a (presence, claims, health, broker config, dispatch).
- 10, 17 SCRIPT runs inside the claim transaction and holds the lock: reproduced (C) (the script runs inside the unit-of-work transaction; no pool).
- 16 Malformed password hash gives a 500: n/a (replaced by `SignatureVerifier`).
- 18 Scripts read the wall clock: not verified.
- 20 Resource command order is locale collation: reproduced (T) (`java.text.Collator(Locale.US)`; `ResourceManagerTest.localeCompareIsEnUsCollationNotCodeUnitOrder` pins `a < A < b < B < e < é < f < Z`).

X.E (Persistence)
- 1, 2, 9, 10, 12: n/a (columns, triggers and SQL; the Room schema is Plan 2).
- 3 No unique `(instance, step_oid)`: reproduced (C) (one-row-per-step invariant lives in code).
- 4 Reset deletes the row, `step_run` keeps a dangling `step_instance_id`: reproduced (C).
- 5 Invoke overwrites `started_at`: n/a (no invoke in v1).
- 6 Clock mixing: changed (engine clock everywhere).
- 7 `startAttempts` written by `recoverFailedStart`, dropped on load: reproduced (C) (`Instance.kt` / `MissionEngine.kt` raw read and write; cap 3).
- 8 `cleanup_skip` never cleared: reproduced (C) (`Control.kt` `skip ?: cur.cleanupSkip`).
- 11 Operator trace rows via `max(order_index)+1`: reproduced (C) (`RegistryVerbs.kt`).
- 13 Pause/resume accepts only `running -> pausing`, `paused -> resuming`: reproduced (C) (`Control.kt` request rules).
- 14 Holder rows re-inserted at each persist: reproduced (C) (holder rows re-stamped on persist, Task 11 note).
- 15 Terminal settle leaves active rows: reproduced (C) (only `cancelled` runs recorded).
- 16 and later items: not verified.

## 6. Contracts for later plans

Library import (Plan 4) parses an environment with `SpecJson.parseEnvironment` and calls `importEnvironmentDefinition` (L8);
`MissionEngine.liveInstances()` lists non-terminal instances for the library's in-use checks.

What a store must honour (also stated in the `EngineStore` / `StoreTx` KDoc). Plan 2 status: every item below is
met by `RoomEngineStore` (`:data`, `SoloDatabase` schema v1 in WAL mode, indexes on `instance_id` for step / trace
rows and on `(status, ended_at)` for instances) and checked on the device by `StoreContract.cases`,
`EnvRegistrySerializabilityContract` and the conformance suite (`DeviceConformanceTest`, `QuickJsConformanceTest`).
- Transactions MUST be serializable with respect to each other across all instances (single-writer or exclusive
  transaction). The env-tier registry and the runtime-ID counters are read-modify-written by every unit of work.
  Run `EnvRegistrySerializabilityContract.assertSerializable(store)` against the Room store. *Met:* the outermost
  `transaction` on a thread opens Room's `runInTransaction` (`BEGIN IMMEDIATE` under WAL: one writer at a time).
- List reads are unordered (`instancesByStatus`, `steps`, `stepRuns`, `signatures`, `controlEvents`). The engine
  sorts explicitly; only `trace` (orderIndex, id) and `dueWakeups` promise an order. `StepRow.seq` must be assigned
  on the first upsert of an id and kept on later upserts.
- `read { }` must serve committed state only (never another transaction's uncommitted writes) and should not wait for
  a writer: serve it from a WAL reader connection. Writes inside `read` are an error. *Ruling (Plan 2):* `read { }`
  is per-query committed, not a snapshot: outside a transaction each query runs on its own on a WAL reader
  connection and sees the latest commit, so two queries in one `read` may straddle a commit. The engine's read paths
  tolerate this (each reads a single row or is re-checked under the instance lock). On a thread already inside
  `transaction`, `read` joins that transaction.
- A store transaction may be held for script execution: scripts run inside the unit-of-work transaction, up to the
  script runner's timeout (`GraalScriptRunner.timeoutMs`, 5 s = reference `SCRIPT_TIMEOUT_MS`) per script, and one
  cascade may run many scripts. *Met on the device:* both Android runners extend `WrappedScriptRunner` and enforce
  the caps themselves (5 s, `Error: Script execution timed out after 5000ms`; 64 MB heap, `Script ran out of
  memory`; a fresh realm per run): `SandboxScriptRunner` (JavaScriptSandbox / V8, one process-wide sandbox
  connection shared by every runner, ruling R7) and its fallback `QuickJsScriptRunner` (embedded QuickJS, used when
  the WebView lacks JavaScriptSandbox; `ScriptRunners.create` picks). `ENV_SHIM` makes a realm that follows the host
  zone / locale behave as the reference realm, UTC / `en-US` (ruling R5: the target is Node/V8 with `TZ=UTC`; ruling
  R6: `formatToParts` / `formatRange` whitespace is the device ICU text, not Node's). QuickJS has no `Intl`: every
  `Date` API is still UTC (the shim formats the default `toLocale*String` from UTC fields), but other locale
  formatting is QuickJS's own (`(1234.5).toLocaleString()` is `1234.5`, `Intl` is undefined) and error texts are
  QuickJS's (D.3.2: no fixture compares them). Without `Intl`, `Date.prototype.toLocale*String` ignore their locales
  and options (an explicit `timeZone` included) and always give the en-US default text in UTC; QuickJS's stack limit
  is 256 KB, so recursion runs out sooner than on V8.
- jsonb key order is significant: persist JSON through `JsonbOrder` wherever the reference stores `jsonb`, so a
  reload sees the same property and snapshot key order. `JsonbRows.instance / step / history / stepRun` apply it to
  every JSON column; both stores use them. `ReadOnlyStoreTx` is the shared `read { }` view (refuses every write).
- `finishedInstances(statuses, endedBefore, limit)`: status in the set, non-null `endedAt < endedBefore` (strict),
  oldest `endedAt` first, at most `limit`. Back it with an index on `(status, endedAt)`.
- `deleteInstance(id)`: deletes the instance and its `step_instance` and `trace_entry` rows only (the reference's FK
  cascades). History, step runs, signatures and control events survive, so the label stays taken via history.
- Run every case of `StoreContract.cases { newStore() }` (JUnit-free test kit) against the store; each case builds
  its own fresh store. It includes `caughtInnerThrowDoesNotRollBack`: a nested transaction JOINS the outer one (no
  savepoint), so a throw the outer block catches rolls nothing back (unless it is a store failure, below). Room's nested `runInTransaction` marks the whole
  transaction failed in that case; a Room store must join nested calls itself. *Met:* `RoomEngineStore` counts the
  nesting depth in a `ThreadLocal` and runs nested blocks directly inside the outer transaction.
- Store failures poison the transaction (case `storeFailurePoisonsTransaction`). Room's DAO writes open their own
  nested framework transaction, so a failed statement marks the outer one failed, and SQLite may already have rolled it
  back (FULL / IOERR / NOMEM). A caught store failure must therefore never let the block go on writing. *Met:*
  `RoomEngineStore` records the first `android.database.SQLException` per thread; every later `StoreTx` call throws
  `StoreTransactionPoisonedException`, and the outermost `transaction` rolls back and throws
  `StoreTransactionFailedException` (cause = the first failure, a ROLLBACK error suppressed). `InMemoryEngineStore` does
  the same for its duplicate id / label checks. The engine recovers in a NEW transaction: the start path's bounded retry
  (`MAX_START_ATTEMPTS`) and `settleFailedInstance` for running units.
- History reads (Plan 5): `historySummaries(finalStates, masterOids, limit)` returns `HistorySummary` rows (no JSON
  column is read) with `finalState` / `masterOid` in the given sets (a null set = any, an empty set = none), NEWEST
  `finishedAt` first, then id, at most `limit`; `historyById(id)` is the full row by its own history id;
  `historyByInstance(instanceId)` is that instance's summary. *Met:* `RoomEngineStore` runs one `@Query` with a flag per
  nullable set; schema v3 (`AutoMigration(2, 3)`, `schemas/3.json`) adds indexes on `runtime_history(finished_at)`,
  `(final_state, finished_at)` and `(history_id)`. Cases `historySummariesOrderAndFilters`, `historyByIdAndByInstance`.
- Row-size guard: `RoomEngineStore` refuses an instance / step row whose JSON columns exceed `MAX_ROW_JSON_BYTES`
  (1 MiB UTF-8) before writing it (`RowTooLargeException`, which does not poison the transaction), because a row over
  Android's ~2 MB CursorWindow would be written but then fail every candidate scan. History rows are fitted since
  Plan 9 (see "History size (Plan 9)").

What a host (app) must do:
- Never call the engine on the main / UI thread. Any call that writes can wait behind a transaction running scripts
  (seconds per script), and `pumpUntilQuiet` runs whole cascades. Run the engine on a background dispatcher.
- Call `pumpUntilQuiet()` after every control request (pause, resume, stop, abort, skipCleanup, forceComplete);
  requests only flip status and the control pass does the work.
- Wire `onWake` to a timer and re-read `nextWakeAt()` when it fires. Paused instances are excluded from `nextWakeAt`;
  resume re-arms due work and fires `onWake`. `onWake` may fire spuriously.
- Library import must call `importEnvironmentDefinition` for every environment in a package before starting
  instances that use environment resources, and surface the returned `warnings` and `conflicts`.
- A YES_NO step is answered by submitting `buttonOutput` `"yes"` or `"no"` (a plain submit routes all edges, X.C 19).
- Provide a `SignatureVerifier` (the default refuses). Retry `submit` / `back` / `forceComplete` on `INSTANCE_BUSY` with
  a bounded wait, since that rejection discards an already-verified signature. Pass the `WaitingStep`'s `stepRowId` and
  `startedAt` to `submit` so a stale or doubled answer cannot complete the next iteration of a loop. A non-rejection
  exception comes back as `Rejected(ENGINE_ERROR)` (below), so the host handles one outcome type.
- Call `sweepFinished()` (C.8.4 retention sweep: defaults retention 3 600 000 ms, batches of 500, at most 10 deleting
  batches) outside any unit of work, never from inside the work loop. It deletes terminal instances whose `endedAt`
  is older than the retention window, oldest first, skipping instances that still own an environment holder and
  instances whose lock is busy; each batch is one transaction that also removes the deleted instances' registry
  waiters. `runtime_history` survives. The reference runs it on its own timer (first run after 5 s, then every 30 s,
  skipping overlapping ticks). *Ruling R8 (Plan 2):* Solo's `EngineRuntime` piggy-backs the sweep on `settle()`
  instead: after the startup reload and after a write or wake, at most once every 30 s, on the engine thread (so it
  never overlaps a unit of work). An idle app therefore sweeps on its next write, wake or restart; Plan 7 may add a
  dedicated tick.
- The engine caps `EnvResourceRegistry.log` at `REGISTRY_LOG_RETAIN` (500) newest entries (Solo addition, done in
  Plan 2; the reference's log table is unbounded). Export it first if a longer audit trail is needed.
- Re-import keeps the count and names (reference `78c5cb9b`): an existing resource re-imported with the same type keeps
  its `useLimit`, `poolNames`, `availableNames` and `capacitySetAt`; only the description follows the import. A
  different count or roster is not a conflict; a changed description is, and its text leaves the count and names out.
  A type change takes the whole imported definition, clears `capacitySetAt`, and its warning ends "Its type changed,
  so its count, shares and names were reset to the values in the imported definition." `EnvDefinition` always stores
  the latest imported spec. `EnvResourceSharingTest.reImportWithTheSameType*`, `aDescriptionChange*`, `aTypeChange*`.
- `setResourceCapacity` (reference `set-capacity`, `435b2445` / `b512e2fa`; `SetCapacity.kt`): binary shared and
  countable resources take a whole number of at least 1, named pools 1..500 names (trimmed, non-blank, unique, at most
  200 characters); binary exclusive and sync are `NOT_SUPPORTED`; the wrong field or a bad value is `VALIDATION`; a
  refusal writes nothing. The changed row is written with `capacitySetAt`, then a grant pass runs on it, so a raised
  count or a new name goes to the waiting runs at once (FIFO) as operator handoffs. Holders are never touched: a lower
  number lets current holds finish; a removed held name is retired. Logged as `set-capacity` with the reference's
  summary text (the key in place of the bare name). Solo keeps only the time, not "set by" (one user).
  `SetCapacityTest`; app `CapacityTest`, `ResourcesScreenTest.change*`.
- Synchronize with N partners (reference spec 2026-11-27, `368c472d` / `a2be3f84` / `99af7892`, D.4.2b): a
  Synchronize command may carry `partners` (whole number ≥ 2) or `partners_property` (a key read at the step's fresh
  attempt; wins); both omitted = 2. The head waiter's count is the group's; when that many wait, all are granted in
  arrival order and the next arrival opens a new group. A bad property value or a count that differs from the waiting
  group fails the step `ERROR` before it queues (TRY-catchable), with the reference's messages. `ResState.Sync.partners`
  is saved in `engine_state.resources` (absent in older state = 2); an environment waiter row keeps the count in
  `amount` (null = 2), so no migration. The reference's `foldOutLegacyEnvResources` change has no Solo counterpart (Solo
  never had that layout). `SyncPartnersTest`.
- Named pools on a type change (reference `b512e2fa`, `freeNamesAfter`): surviving names keep their state, brand-new
  names join free, except a name a holder row or an unused grant still holds. A held name dropped by one import and
  added back by a later one stays held and is not handed out twice. `HeldNameReimportTest`.
- Form delivery (FormKit spec H.2 / X.3, Plan 3 Task 7): at step activation the engine resolves a form's property- and
  input-sourced defaults and every placeholder source into `stepSnapshots[stepOid].formSources` (`{defaults,
  placeholders}` by block id, written right after `inputParameters`, only when non-empty). A host reads the shipped form
  through `MissionEngine.deliveredForm(instanceId, stepRowId)` (`FormDelivery.substitute` underneath): `{{Name}}` tokens
  in text / header blocks are HTML-escaped and replaced in one pass (`FormDelivery.substitute` keeps the reference's `String(null)` branch, but it is
  unreachable through the engine: `inputsJson` drops null inputs when the snapshot is written, so a token whose input is
  null is left as the literal `{{Name}}`), input-sourced lists fill dropdown / combo / checkbox / radio (first of each value), resolved defaults
  become a `static` `defaultSource`, resolved placeholders become `placeholder` with `placeholderSource` removed. Null
  when the step has no `form_document`; the document verbatim when the step has no snapshot.

Operator reads, `ENGINE_ERROR` and the signature codes (Plan 5 Task 1):
- Reads on `MissionEngine` (all through `EngineStore.read`, committed state, no instance lock; implementations in
  `core/OperatorReads.kt` and `core/WhereYouAre.kt`):
  - `liveRuns(): List<LiveRun>`: every non-terminal run, oldest `queuedAt` first (never-queued last), with
    `hasStopCleanup` / `hasAbortCleanup` (the root spec has an `OPERATOR_STOP` / `OPERATOR_ABORT` try row) and its
    `activeSteps`.
  - `activeSteps(instanceId): List<ActiveStep>`: rows in READY, EXECUTING, any WAITING_* or PAUSED, oldest `startedAt`
    first; `stepName` = `local_id`, else the oid; `wakeAt` for timed gates and repeating scripts.
    `ActiveStep.isUserWaiting` (USER_INTERACTION or YES_NO in WAITING_USER or PAUSED) is the one definition of "waits
    for the user".
  - `stepView(instanceId, stepRowId): StepView?`: non-null only for a USER_INTERACTION / YES_NO row in WAITING_USER or
    PAUSED. Fields follow mission-control-db `inbox.ts`: `formDocument` = `deliveredForm`, raw `buttonBar`,
    `allowStop` = fixed bar && `allow_stop`, `backAvailable` = fixed bar && `allow_back` && `backFrom[stepOid]` is a
    string, `prefill` = `backPrefill[stepOid]`, `continueLabel` = the `Button` UI parameter else a legacy form's continue
    label, `yesLabel` / `noLabel` from `yes_no_config`, `workflowPath` = sub-workflow names root to step (blank =
    `Sub-workflow`), `paused` = row PAUSED.
  - `whereYouAre(instanceId, stepRowId): List<WhereItem>`: port of MissionPilot `where.ts`. The steps of the
    (sub-)workflow owning the row (its `node_oid`), a breadth-first walk from START along connections, then unreached
    steps by position (`y`, then `x`; steps without a position last, in spec order); START / END left out; a step with
    no row is `IDLE`; `current` marks the row's step. Empty when the instance or row is gone.
  - Solo additions (phone pass, no reference counterpart; read-only): `diagram(instanceId, stepRowId):
    WorkflowDiagram?` is the same owner workflow with every step (START and END too, START never has a row so it is
    `IDLE`), its Designer `position`, canonical type and row state, plus the connections (each with its
    `source_handle_id` and `waypoints`, for Mission Pilot's line routing) and the workflow's `display_style` as
    `notation` (`flowchart`, `bpmn` or `isa88`; anything else is `flowchart`); null when the instance or row is gone. `resourceWaits(instanceId): List<String>` is every `blockedOnResources` record's `blockedOn.resource_name`
    at any workflow level of the run's engine state, distinct, first seen first.
  - `history(HistoryQuery)`, `historyRecord(historyId)` (row + step runs, signatures, control events with their Stop /
    Abort `reason`, each in time order) and `historyOfInstance(instanceId)`. History is built on `runtime_history`, which
    survives the retention sweep; text search and categories are the app's (design call P12).
- `ENGINE_ERROR` (Solo addition): `submit`, `back`, `stopFromStep`, `forceComplete` and the control verbs (`pause`,
  `resume`, `stop`, `abort`, `skipCleanup`) return `Rejected(ENGINE_ERROR, e.message ?: className)` for any `Exception`
  that is not a rejection, after the rejection handling and after the store transaction rolled back (a store failure
  arrives as the rolled-back `StoreTransactionFailedException`). The exception is logged at WARNING. An `Error`
  propagates. `skipCleanup`'s `require(kind)` argument check still throws `IllegalArgumentException` (a caller bug,
  before any work). The reference propagates these exceptions (HTTP 500).
- Signature refusal codes are fixed (`SignatureCodes`, design call P8): `SIGNATURE_REQUIRED` (not audited; the old
  top-level `SIGNATURE_REQUIRED` constant is an alias), `SIGNATURE_CANCELLED`, `SIGNATURE_NO_DEVICE_LOCK`,
  `SIGNATURE_LOCKOUT`, `SIGNATURE_UNAVAILABLE` (each audited as a `failed` step_signature row). `SignatureCodes.ALL` is
  the set; a verifier refuses with these only.

Tests for the Plan 5 Task 1 additions (JVM `:engine` tests in `engine/src/test/kotlin/com/trajectorypro/solo/engine/core/`,
store cases in `StoreContract`, run on both stores; app device tests in `app/src/androidTest`):

| Addition | Tests |
|---|---|
| `liveRuns` (oldest queued first, cleanup flags, active steps) | `ReadModelsTest.liveRunsOldestQueuedFirst`, `ReadModelsTest.liveRunsShowTheWaitingStepThenItsPausedState`; device: `RunGatewayTest.aStartedRunIsLiveAndItsWaitingStepHasAView` |
| `activeSteps` (WAITING_* / PAUSED, `wakeAt`, `isUserWaiting`) | `ReadModelsTest.aTimerGateShowsInActiveStepsWithItsWakeAt`, `ReadModelsTest.liveRunsShowTheWaitingStepThenItsPausedState` |
| `stepView` (labels, `allowStop`, `backAvailable`, `prefill`, `paused`) | `ReadModelsTest.stepViewOfAYesNoScreenWithBackAndStop`; device: `RunViewModelTest.backShowsTheReactivatedEarlierStepWithItsPrefill` |
| `whereYouAre` (walk order, child workflow, unreached by position) | `WhereYouAreTest.linearRunWithADoneStepAndTheCurrentOne`, `WhereYouAreTest.aStepInsideAChildWorkflowListsTheChildsStepsOnly`, `WhereYouAreTest.unreachedStepsComeAfterTheWalkByPositionThenSpecOrder` |
| `diagram`, `resourceWaits` (Solo additions) | `DiagramTest.theDiagramHasEveryStepWithItsPositionStateAndTheCurrentOne`, `DiagramTest.aGoneRunOrRowHasNoDiagram`, `DiagramTest.edgesCarryTheirHandleAndWaypointsAndTheDiagramItsNotation`, `DiagramTest.noDisplayStyleIsAFlowchart`, `ResourceWaitsTest.aStepQueuedForAResourceNamesIt`, `ResourceWaitsTest.nothingWaitsOrTheRunIsGone`; device: `RunScreenTest.theMenuOpensTheDiagramWithTheCurrentStepMarkedAndCloseReturns`, `RunScreenTest.aRunQueuedForAResourceSaysWhatItWaitsFor` |
| `history`, `historyRecord`, `historyOfInstance` (filters, newest first, record parts) | `ReadModelsTest.historyNewestFirstWithFiltersAndRecords`; store: `StoreContract.historySummariesOrderAndFilters`, `StoreContract.historyByIdAndByInstance`; device: `RunGatewayTest.aStopReasonReachesTheHistoryRecord`, `HistoryScreenTest` |
| `ENGINE_ERROR` mapping (submit, Back, stop-from-step, force complete, control verbs; nothing written; an `Error` propagates) | `EngineErrorMappingTest.aThrowInsideSubmitIsEngineErrorAndWritesNothing`, `EngineErrorMappingTest.aMessagelessExceptionReportsItsClassName`, `EngineErrorMappingTest.controlVerbsAndStopFromStepMapToo`, `EngineErrorMappingTest.anErrorIsNotCaught`; device: `RunViewModelTest.anEngineErrorKeepsTheTypedValueAndShowsTheGenericCopy` |
| `SignatureCodes` (fixed set) | `EngineErrorMappingTest.theSignatureRefusalCodesAreFixed`; device: `SignatureFlowTest.promptErrorsMapToTheFixedCodes` |

Known limit for hosts (Plan 5 Task 9 ruling): the engine never writes `pausedAt` today, so a resume never shifts a
user step's `startedAt`. The app keys its drafts by `(stepRowId, startedAt)`. If the engine ever writes `pausedAt`,
the app's drafts must re-key on resume (re-save under the new activation, or use a pause-proof activation id).

History size (Plan 9)
- Solo fits each `runtime_history` row to a byte budget before insert (`HistoryLimits`: trace 512 KiB keeping the first 200 and the newest entries around a WARNING marker; properties / step params 256 KiB, long strings cut, else left out). The reference stores rows whole; Android cannot read a row over its 2 MB CursorWindow.
