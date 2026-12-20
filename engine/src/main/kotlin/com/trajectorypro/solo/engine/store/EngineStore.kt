package com.trajectorypro.solo.engine.store

/**
 * RESERVED (never thrown in standalone v1): [StoreTx.insertInstance] refused a second child for the
 * same creating-step activation (E.2.1). v1 never sets [InstanceRow.createdByStepInstanceId] (its
 * children are step rows of the parent instance), so the check cannot fire; it is kept for a later
 * action-backed creation path.
 */
class DuplicateChildCreationException(val createdByStepInstanceId: String, val createdByStepStartedAt: Long?) :
    IllegalStateException("a workflow_instance was already created by step row $createdByStepInstanceId at $createdByStepStartedAt")

/**
 * A store failure (a failed SQL statement in a Room store; a refused uniqueness check in
 * [InMemoryEngineStore]) happened inside [EngineStore.transaction]. The transaction was poisoned at
 * that point and rolled back as a whole, even if the block caught the failure; [cause] is that first
 * failure. Any error from the rollback itself, and any different exception the block threw
 * afterwards, are attached as suppressed.
 */
class StoreTransactionFailedException(cause: Throwable) :
    IllegalStateException("store transaction rolled back after a store failure: ${cause.message ?: cause}", cause)

/** Thrown by a [StoreTx] call made after a store failure poisoned the transaction (see [EngineStore.transaction]). */
class StoreTransactionPoisonedException(cause: Throwable) :
    IllegalStateException("store transaction already failed; no further store calls are allowed", cause)

interface EngineStore {
    /**
     * All-or-nothing; a nested call joins the enclosing transaction.
     *
     * Store failures poison the transaction. When a store call itself fails (Room: any
     * `android.database.SQLException`, such as a constraint violation, a full disk, an I/O error or
     * a row too big to read; [InMemoryEngineStore]: a refused duplicate instance id or runtime label),
     * the store remembers the failure and rethrows it. Every later [StoreTx] call in the same
     * transaction throws [StoreTransactionPoisonedException], so nothing can be written in autocommit
     * mode after SQLite has already rolled back. When the outermost block ends, by returning or by
     * throwing, the transaction rolls back and throws [StoreTransactionFailedException] with the first
     * failure as its cause. A block that catches a store failure cannot recover from it inside the same
     * transaction: the caller retries in a NEW transaction (MissionEngine's recoverFailedStart /
     * settleFailedInstance do this). An exception that is not a store failure (an engine error, a
     * row-size guard, [DuplicateChildCreationException]) does not poison the transaction: if the
     * block catches it, the transaction commits as usual.
     *
     * Transactions MUST be serializable with respect to each other, across ALL instances (not
     * only per instance): the result of running any set of transactions concurrently must equal
     * running them one after another. The per-instance locks in MissionEngine do NOT provide this.
     * The environment-tier registry ([envResources] / [saveEnvResources]) is read-modify-written by
     * every unit of work of every instance that uses an environment resource: the unit hydrates a
     * manager at context open and writes counters, waiters and holders back as ABSOLUTE values, so
     * two overlapping transactions would lose one another's updates (two holds on an exclusive
     * resource, a counter below the ledger). The runtime-ID counters ([runtimeCounters]) are
     * read-modify-written the same way. [InMemoryEngineStore] meets this with one global lock; a
     * Room store must use a single-writer / exclusive transaction. `EnvRegistrySerializabilityContract`
     * (engine tests) is the check a new store implementation must pass.
     *
     * A transaction may be held for a long time: SCRIPT / GATE / repeating-script code runs INSIDE
     * the unit-of-work transaction (reference behaviour, Appendix X.D 10 / 17), so one transaction
     * can last up to the [com.trajectorypro.solo.engine.script.ScriptRunner]'s per-script timeout
     * (`GraalScriptRunner.timeoutMs`, 5 s by default = the reference's `SCRIPT_TIMEOUT_MS`) for EACH
     * script it runs, and a single cascade may run many scripts. Every other writer waits for it. A
     * host must therefore never call the engine on the main / UI thread, and read paths that must
     * not wait for a writer go through [read].
     */
    fun <T> transaction(block: StoreTx.() -> T): T

    /**
     * A read-only view of COMMITTED state, for the engine's public reads (instance, properties,
     * waiting steps, next wake, resource registry) and its pre-lock checks. A write through the
     * given [StoreTx] is an error. It must never observe another transaction's uncommitted writes;
     * it may run concurrently with a writer and see the state as of the last commit. A Room store
     * serves it from a WAL reader connection (no write lock, so it does not wait out a script
     * running in a writer transaction). [InMemoryEngineStore] reads its last committed snapshot
     * without taking the store lock. The default joins [transaction], which is correct but waits
     * for any running writer.
     */
    fun <T> read(block: StoreTx.() -> T): T = transaction(block)
}

/**
 * Ordering contract: list-returning reads ([instancesByStatus], [steps], [stepRuns], [signatures],
 * [controlEvents]) return rows in an UNSPECIFIED order — the engine sorts explicitly on the keys
 * it needs (`updatedAt`, `queuedAt`, `(createdAt, seq)`, `id`). Only [trace] (orderIndex, id),
 * [dueWakeups] (earliest wake first), [finishedInstances] (oldest `endedAt` first) and [historySummaries]
 * (newest `finishedAt` first, then id) promise an order.
 *
 * Shared helpers for implementations: [ReadOnlyStoreTx] (the [EngineStore.read] view) and
 * [JsonbRows] (jsonb key order for every JSON column). `StoreContract` (engine test kit) is the
 * shape contract every store must pass.
 */
interface StoreTx {
    /**
     * Insert a new workflow_instance. Uniqueness the store MUST enforce (a Room store with unique
     * indexes, the in-memory store by check): `id`; `runtimeLabel`; and — E.2.1
     * `workflow_instance_created_by_step_uq`, exactly-once child creation per creating-step
     * activation — `(createdByStepInstanceId, createdByStepStartedAt)` WHERE
     * `createdByStepInstanceId` is not null (two NULL `createdByStepStartedAt` values compare
     * equal here; Postgres treats NULLs as distinct, but the engine always stamps the start). A
     * violation of the last throws [DuplicateChildCreationException] and the enclosing transaction
     * rolls back, so a retried create can look up and return the first child instead. The last
     * rule is RESERVED: standalone v1 never sets the columns (see [InstanceRow.createdByStepInstanceId]).
     */
    fun insertInstance(row: InstanceRow): String
    fun instance(id: String): InstanceRow?
    fun updateInstance(row: InstanceRow)
    fun instancesByStatus(statuses: Set<String>): List<InstanceRow>

    /**
     * C.8.4 retention sweep's candidate query: instances whose `status` is in [statuses] and whose
     * `endedAt` (completed_at) is non-null and strictly before [endedBefore], OLDEST `endedAt` first
     * (this read does promise an order), at most [limit] rows.
     */
    fun finishedInstances(statuses: Set<String>, endedBefore: Long, limit: Int): List<InstanceRow>

    /**
     * Delete the instance [id] and its `step_instance` and `trace_entry` rows ONLY (the reference's
     * FK cascades). Its history, step runs, signatures and control events survive, so
     * [runtimeLabelExists] stays true for its label through the history row. Missing id: no-op.
     * Environment-registry waiters are NOT touched here (the registry is one document); the caller
     * removes them in the same transaction.
     */
    fun deleteInstance(id: String)

    fun steps(instanceId: String): List<StepRow>
    /**
     * Insert or replace by id; at most one row per (instanceId, stepOid) is kept (E.2.2). The store
     * assigns [StepRow.seq] on the first insert of an id and keeps it on later upserts of that id.
     */
    fun upsertStep(row: StepRow)
    fun deleteStep(id: String)

    fun appendTrace(row: TraceRow): Long
    fun trace(instanceId: String): List<TraceRow>

    /** ON CONFLICT (instance) DO NOTHING. */
    fun insertHistory(row: HistoryRow)
    fun history(instanceId: String): HistoryRow?

    /**
     * The History list (Plan 5): summaries whose `finalState` is in [finalStates] and whose `masterOid` is in
     * [masterOids] — a null set means any, an empty set matches nothing — NEWEST `finishedAt` first, then
     * [HistorySummary.id] ascending (this read promises an order), at most [limit] rows. Never reads the JSON
     * columns (a Room store selects the summary columns only; back it with indexes on `finished_at` and
     * `(final_state, finished_at)`).
     */
    fun historySummaries(finalStates: Set<String>?, masterOids: Set<String>?, limit: Int): List<HistorySummary>

    /** The full history row whose own [HistoryRow.id] is [id] (not the instance id); null when absent. */
    fun historyById(id: String): HistoryRow?

    /** [history] of [instanceId] as a [HistorySummary] (no JSON columns); null when the instance has no history row. */
    fun historyByInstance(instanceId: String): HistorySummary?

    /**
     * Delete the history row whose own [HistoryRow.id] is [historyId], with what its record is read from: the step
     * runs, signatures and control events of its instance. False (nothing removed) when there is no such row. The
     * instance row, its steps and its trace are not touched.
     */
    fun deleteHistory(historyId: String): Boolean

    fun upsertStepRun(row: StepRunRow)
    fun stepRuns(instanceId: String): List<StepRunRow>
    fun insertSignature(row: SignatureRow)
    fun signatures(instanceId: String): List<SignatureRow>
    /**
     * step-signatures.ts `markSignaturesSuperseded`: stamp [atMs] on every `signed`, not yet
     * superseded signature of ([instanceId], [stepOid]) (Back reopening a signed screen). Returns the count.
     */
    fun supersedeSignatures(instanceId: String, stepOid: String, atMs: Long): Int
    fun appendControlEvent(row: ControlEventRow)
    fun controlEvents(instanceId: String): List<ControlEventRow>

    fun envResources(): EnvResourceRegistry
    fun saveEnvResources(reg: EnvResourceRegistry)

    /** Device-wide runtime-ID counters (E.5; standalone has no work center, so one set). */
    fun runtimeCounters(): RuntimeCounters
    fun saveRuntimeCounters(c: RuntimeCounters)
    /** True when an instance or a history row already carries [label] (E.5 probe). */
    fun runtimeLabelExists(label: String): Boolean

    /** (instanceId, stepRowId) with wake_at <= now, earliest first. */
    fun dueWakeups(nowMs: Long): List<Pair<String, String>>
}
