# Library conformance (Plan 4)

How Plan 4 (`:library`, the library tables in `:data`, and the Library screen in `:app`) meets the
design (spec section 6) and what differs from it. Where the spec and the Commander code disagree,
the code wins. Plan: `docs/superpowers/plans/2026-11-16-plan-4-library.md`.

## Design calls L1-L12: what was built

| # | Call | Built |
|---|---|---|
| L1 | Separate `:library` module behind a store interface | Pure-JVM `:library` with `LibraryStore`, an in-memory store and a shared contract suite (testFixtures); `RoomLibraryStore` in `:data` runs the same suite on device. |
| L2 | Released versions are immutable | Same key and identical canonical content is a no-op; a changed Draft/InTest/InReview asks "Replace?" (refused while it has live runs); a changed released version is refused with "raise the version". |
| L3 | Default version per lineage | Effective, Approved, InReview, InTest, Draft; then highest version, then latest import; a lineage with only Superseded/Obsolete shows the highest of those. Unknown states rank below Draft and above Superseded/Obsolete. |
| L4 | `.WFlibX` imported under `.WFmasterX` rules | Each `workflow_specifications[]` entry is imported on its own; its environments are its inline ones plus the library's `.WFenvir` files (library wins); images come from the shared `images/`; the manifest is not read. |
| L5 | An unsafe path refuses the package | Absolute, drive letter, `..`, backslash or NUL refuses the whole package. No ZIP path becomes a file path; blobs live under their SHA-256. |
| L6 | File type from the extension | Decided from the display name, case-insensitively; `.WFenvir` and `.WFaction` are refused as v2; unknown names are sniffed (ZIP magic with a root `.WFmaster` or `.WFlib`, or text starting `{`). |
| L7 | Unfiltered picker, specific "Open with" types | Picker opens on `*/*` in Downloads with multiple selection and checks the type after; VIEW is registered for zip, x-zip-compressed, octet-stream and json only. |
| L8 | Environments imported with the workflow | Environments of workflows committed as loaded or replaced go through `importEnvironmentDefinition` before the library transaction; warnings and conflicts show in the summary; identical, refused and failed workflows import nothing. |
| L9 | Categories belong to the lineage | Names trimmed, 1-60 characters, unique case-insensitively, `Uncategorized` reserved; a new version keeps its categories. The Library screen shows the taken and reserved cases as inline errors. |
| L10 | Accent-insensitive search | NFD fold; every whitespace-separated term must be in the folded name, description, library name or category names of the default version; results stay in folded-name order. |
| L11 | Image references | Collected from the root and every child: Image parameters, form `image` blocks and video `posterUrl`; resolution by bare filename, then `{imageOid}-file`, then any `-file` suffix; first resolution of a filename wins; unresolved images are allowed. |
| L12 | Delete one version | Refused while the version has live runs (copy "This version has live runs. Finish or stop them first."); history survives; unreferenced blobs are removed; deleting the last version drops the lineage's category links. Plan 6 adds the enabled-schedule refusal. |

## Rulings made during the build

- R-P1: the Task 1 test helpers include a simple in-memory staging so tests do not wait for the real blob store.
- R-P2: live runs are matched with the engine's own key defaults for a spec (`runKeyOf`), not the library's. A spec without a `state` is Draft in the library but Approved in a run.
- R-P3: the UI talks to a `LibraryGateway` interface (implemented by `LibraryRepository`), so UI tests use a fake.
- R-P4: the six environment/action sample packages are refused by the parser as v2 (the parse call throws a refusal rather than returning a kind).
- R-C1: `ImportService.cancel(plan)` discards staged blobs; plan-time refusals leave theirs for the start-up sweep.
- R-C2: summary statuses: a replace offer the operator did not choose is reported as already present; a replace blocked by live runs is refused with the copy; a file refusal uses its own copy; a commit exception is reported as failed ("The workflow could not be saved. Try importing it again.").
- R-C3: the 768 KiB cap is checked on the stored `spec_json` string.
- R-C4: commit re-decides each row with the plan's rules, so a change between plan and commit is caught.
- Unknown states rank below Draft and above Superseded and Obsolete, so an unknown version stays visible but never beats a known one.
- Categories chosen at import attach only to lineages with no earlier version (L9); the operator tags existing lineages from the detail.
- The lineages flow keeps full `MasterRecord`s; the 768 KiB cap keeps rows readable. The memory cost of materialising every spec per emission is a Plan 5 item.
- The repository waits for the start-up orphan sweep before any plan, commit or delete, because the sweep is not serialised with the import lock.
- `LibraryImageResolver` normalises a source with the same filename rule as the reference collector (one shared helper in `:library`).
- Import errors in `ImportFlow` become an Error state, not a crash: an exception from plan or commit becomes the Error state, and input that would exhaust the stack or heap is refused per file before it gets there (see Limits); closing the review cancels the plan; a VIEW intent is handled only on a fresh start (no re-import on rotation); creating categories is not part of the import dialog.
- Library screen failures (final review): a storage error on delete, category tagging or category delete shows "Could not save. Try again.", a failed load of the list, versions or categories shows "Could not load the library."; create and rename failures show the same save copy inline. None of them ends the process.
- Library screen (Task 10): `LibraryGateway.versions(oid)` was added (newest first); `+{n} versions` is literal, also for 1; a state badge shows when the state is not Effective; category-name errors map by the store's message ("already exists" and "reserved"), and an empty or over-long name only disables the confirm button.

## Limits (`ZipLimits`)

The final review lowered the plan's 32 MiB JSON cap and added the aggregate and depth limits (controller ruling), because a JSON tree costs far more heap than its bytes and hashing, validation and the image walk recurse over it.

| Limit | Value |
|---|---|
| Entries | 10,000 |
| Total inflated bytes | 200 MiB, counted while inflating (not from headers) |
| One JSON entry, or a bare `.WFmaster` file | 8 MiB (the plan said 32 MiB) |
| All JSON entries of one package together | 32 MiB (new) |
| JSON nesting (arrays and objects; the outermost is level 1) | 256 levels (new); deeper is "not valid JSON" |
| One image entry | 25 MiB |
| Stored `spec_json` of one workflow | 768 KiB, UTF-8 |

- Over a byte cap gives "The package is too large to import."; a root `.WFmaster`/`.WFlib` (or bare file) nested deeper than 256 gives "The workflow file is not valid JSON."; an environment file nested that deep is skipped like any invalid environment file ("Skipped environment file {name}: not valid JSON."), because environment files never refuse the package.
- Backstop in `ImportService.plan`, per file: a `StackOverflowError` refuses that file as not valid JSON, an `OutOfMemoryError` as too large; an `IOException` or `SecurityException` while reading it (provider failure, revoked permission) as "could not be read". The file's items and staged images are dropped; the other files are still planned.
- The 19 sample packages are far inside these limits: largest JSON entry 584 KiB, largest JSON total of one package 633 KiB, deepest nesting 14.

## Sample outcomes (real packages)

- Test_Sync_1 and Test_Sync_2 report image counts 1 and 2, not 3 and 4: the workflows reuse the same bare filenames and, as in the reference importer, the first resolution of a filename wins.
- The `.WFlibX` sample: 12 workflows overlap ones already loaded. They are not identical, because the library export re-stamped their dates (and has edits), so each comes back as a replace offer that is not chosen by default and is reported as already present with no message. 2 workflows are new and load.
- The six environment and action packages are refused with "Environment and action packages need Mission Solo version 2."

## Carried to later plans

- Plan 5: Start uses `MasterRecord.specJson` with `imageResolverFor(spec)`; a warning when starting a non-Effective version (removed 2026-11-23, user ruling); voice input on the search field (section 6.4); the Library screen becomes the Available tab; a listing projection without `spec_json` for the lineages flow (a prerequisite before the Available tab, see the roadmap); a VIEW intent that arrives during Reading or Committing is queued since Plan 9 (toast "The file will be imported when this import finishes.").
- Plan 6: refuse deleting a version while an enabled schedule uses it.
