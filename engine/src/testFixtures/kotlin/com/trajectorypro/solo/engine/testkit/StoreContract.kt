package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.store.ControlEventRow
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.EnvDefinition
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import com.trajectorypro.solo.engine.store.HistoryRow
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.RuntimeCounters
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.engine.store.StoreTransactionFailedException
import com.trajectorypro.solo.engine.store.StoreTransactionPoisonedException
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.engine.store.TraceRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The shape contract every [EngineStore] must meet (in-memory on the JVM, Room on the device). JUnit-
 * free and GraalJS-free: each case is a named `() -> Unit` that throws [AssertionError] on failure,
 * and builds its own fresh store through `newStore`. Run every case of [cases] against a store.
 */
object StoreContract {
    fun cases(newStore: () -> EngineStore): List<Pair<String, () -> Unit>> = listOf(
        "upsertDedupeAndSeq" to { upsertDedupeAndSeq(newStore()) },
        "deleteStep" to { deleteStep(newStore()) },
        "traceOrder" to { traceOrder(newStore()) },
        "historyInsertDoNothing" to { historyInsertDoNothing(newStore()) },
        "uniqueInstanceIdAndLabel" to { uniqueInstanceIdAndLabel(newStore()) },
        "runtimeLabelExistsSeesHistory" to { runtimeLabelExistsSeesHistory(newStore()) },
        "dueWakeupsEarliestFirst" to { dueWakeupsEarliestFirst(newStore()) },
        "supersedeSignatures" to { supersedeSignatures(newStore()) },
        "envRegistryRoundTrip" to { envRegistryRoundTrip(newStore()) },
        "countersRoundTrip" to { countersRoundTrip(newStore()) },
        "nestedJoins" to { nestedJoins(newStore()) },
        "caughtInnerThrowDoesNotRollBack" to { caughtInnerThrowDoesNotRollBack(newStore()) },
        "rollbackOnThrow" to { rollbackOnThrow(newStore()) },
        "readRefusesWrites" to { readRefusesWrites(newStore()) },
        "jsonRoundTrip" to { jsonRoundTrip(newStore()) },
        "finishedInstancesOrderAndLimit" to { finishedInstancesOrderAndLimit(newStore()) },
        "deleteInstanceKeepsHistory" to { deleteInstanceKeepsHistory(newStore()) },
        "storeFailurePoisonsTransaction" to { storeFailurePoisonsTransaction(newStore()) },
        "historySummariesOrderAndFilters" to { historySummariesOrderAndFilters(newStore()) },
        "historyByIdAndByInstance" to { historyByIdAndByInstance(newStore()) },
        "deleteHistoryRemovesTheRecordOnly" to { deleteHistoryRemovesTheRecordOnly(newStore()) },
    )

    // ── row builders ──

    private val EMPTY = JsonObject(emptyMap())

    private fun inst(id: String, status: String = InstanceStatus.QUEUED, label: String = "RW-$id", endedAt: Long? = null) = InstanceRow(
        id = id, runtimeLabel = label, masterOid = "m", masterName = "M", masterVersion = "1", masterState = "released",
        status = status, triggeredBy = "manual", specJson = EMPTY, startingParams = null,
        propertyStore = EMPTY, engineState = EMPTY,
        queuedAt = 1, startedAt = null, endedAt = endedAt, updatedAt = 1, scheduleItemRunId = null, scheduleLabel = null,
    )

    private fun step(id: String, instanceId: String = "i1", oid: String = "s$id", wake: Long? = null, state: String = "READY") = StepRow(
        id = id, instanceId = instanceId, stepOid = oid, contextPath = "", state = state,
        startedAt = 1, wakeAt = wake, stepParams = EMPTY,
    )

    private fun traceRow(instanceId: String, oid: String?, orderIndex: Int) =
        TraceRow(instanceId = instanceId, stepOid = oid, state = "EXECUTING", orderIndex = orderIndex, atMs = 1)

    private fun historyRow(instanceId: String, label: String = "RW-$instanceId", finalState: String = "completed", at: Long = 1) =
        HistoryRow(instanceId = instanceId, finalState = finalState, runtimeLabel = label, finishedAt = at)

    private fun stepRun(id: String, instanceId: String) = StepRunRow(
        id = id, instanceId = instanceId, runtimeLabel = "RW-$instanceId", stepInstanceId = null, stepOid = "s", stepName = "S",
        stepType = "MATH", runNumber = 1, startedAt = 1, finishedAt = 2, result = "completed", performedByKind = "system",
    )

    private fun signature(id: String, instanceId: String, oid: String, outcome: String = "signed", supersededAt: Long? = null) = SignatureRow(
        id = id, instanceId = instanceId, runtimeNumber = 1, runtimeLabel = "RW-$instanceId", stepInstanceId = null, stepOid = oid,
        stepName = "S", signerLoginName = "u", operatorLoginName = "u", outcome = outcome, signedAt = 1, supersededAt = supersededAt,
    )

    private fun controlEvent(instanceId: String) = ControlEventRow(
        instanceId = instanceId, verb = "stop", effect = "request", fromStatus = "running", toStatus = "stopping", actorKind = "user", atMs = 1,
    )

    private class Boom : RuntimeException("boom")

    /** Runs [block] and requires it to throw; returns the throwable. */
    private fun expectThrows(what: String, block: () -> Unit): Throwable {
        try {
            block()
        } catch (t: Throwable) {
            if (t is AssertionError) throw t
            return t
        }
        throw AssertionError("$what: expected a throw, nothing was thrown")
    }

    // ── cases ──

    /** Same (instanceId, stepOid) under a new id replaces the old row; seq set on first upsert, kept on re-upsert, strictly increasing. */
    private fun upsertDedupeAndSeq(s: EngineStore) {
        s.transaction { insertInstance(inst("i1")) }
        s.transaction { upsertStep(step("a", oid = "s1")); upsertStep(step("b", oid = "s2")) }
        val seqA = s.read { steps("i1").single { it.id == "a" }.seq }
        val seqB = s.read { steps("i1").single { it.id == "b" }.seq }
        check(seqA > 0) { "seq assigned on first upsert: got $seqA" }
        check(seqB > seqA) { "seq strictly increasing: a=$seqA b=$seqB" }
        s.transaction { upsertStep(step("a", oid = "s1", state = "WAITING_USER").copy(seq = 999)) }
        val a2 = s.read { steps("i1").single { it.id == "a" } }
        checkEquals(seqA, a2.seq, "seq kept on re-upsert of the same id")
        checkEquals("WAITING_USER", a2.state, "re-upsert replaced the row")
        s.transaction { upsertStep(step("c", oid = "s1")) }
        val rows = s.read { steps("i1") }
        checkEquals(setOf("b", "c"), rows.map { it.id }.toSet(), "a new id for (i1, s1) replaced row a")
        val seqC = rows.single { it.id == "c" }.seq
        check(seqC > seqB) { "a new id gets a fresh, larger seq: b=$seqB c=$seqC" }
    }

    private fun deleteStep(s: EngineStore) {
        s.transaction { insertInstance(inst("i1")); upsertStep(step("a")); upsertStep(step("b")) }
        s.transaction { deleteStep("a"); deleteStep("no-such-row") }
        checkEquals(listOf("b"), s.read { steps("i1").map { it.id } }, "steps after deleteStep")
    }

    /** trace() orders by (orderIndex, id); ids ascend on append; other instances excluded. */
    private fun traceOrder(s: EngineStore) {
        s.transaction { insertInstance(inst("i1")); insertInstance(inst("i2")) }
        val ids = s.transaction {
            listOf(
                appendTrace(traceRow("i1", "x", 2)), appendTrace(traceRow("i1", "y", 1)),
                appendTrace(traceRow("i2", "other", 0)), appendTrace(traceRow("i1", "z", 1)),
            )
        }
        check(ids.zipWithNext().all { (p, n) -> n > p }) { "trace ids ascend on append: $ids" }
        checkEquals(listOf("y", "z", "x"), s.read { trace("i1").map { it.stepOid } }, "trace order (orderIndex, id)")
        checkEquals(listOf(ids[1], ids[3], ids[0]), s.read { trace("i1").map { it.id } }, "trace row ids returned")
    }

    private fun historyInsertDoNothing(s: EngineStore) {
        s.transaction { insertHistory(historyRow("i1", finalState = "completed")) }
        s.transaction { insertHistory(historyRow("i1", finalState = "errored", at = 2)) }
        val h = s.read { history("i1") } ?: throw AssertionError("history row missing")
        checkEquals("completed", h.finalState, "first history row kept (ON CONFLICT DO NOTHING)")
        checkEquals(null, s.read { history("i2") }, "absent history row")
    }

    /** A duplicate instance id or runtime label is refused and the transaction rolls back. */
    private fun uniqueInstanceIdAndLabel(s: EngineStore) {
        s.transaction { insertInstance(inst("i1", label = "L1")) }
        expectThrows("duplicate id") { s.transaction { insertInstance(inst("x1")); insertInstance(inst("i1", label = "L2")) } }
        expectThrows("duplicate runtime label") { s.transaction { insertInstance(inst("x2")); insertInstance(inst("i2", label = "L1")) } }
        s.read {
            checkEquals(null, instance("x1"), "rolled back with the duplicate id")
            checkEquals(null, instance("x2"), "rolled back with the duplicate label")
            checkEquals(null, instance("i2"), "duplicate-label row")
            checkEquals("L1", instance("i1")?.runtimeLabel, "original row untouched")
        }
    }

    private fun runtimeLabelExistsSeesHistory(s: EngineStore) {
        s.transaction { insertInstance(inst("i1", label = "L-live")); insertHistory(historyRow("gone", label = "L-hist")) }
        s.read {
            check(runtimeLabelExists("L-live")) { "label of a live instance" }
            check(runtimeLabelExists("L-hist")) { "label of a history row with no instance" }
            check(!runtimeLabelExists("L-none")) { "unknown label" }
        }
    }

    /** wake_at <= now (inclusive), earliest first; null wake never due. */
    private fun dueWakeupsEarliestFirst(s: EngineStore) {
        s.transaction {
            insertInstance(inst("i1")); insertInstance(inst("i2"))
            upsertStep(step("late", wake = 300)); upsertStep(step("first", instanceId = "i2", wake = 100))
            upsertStep(step("mid", wake = 200)); upsertStep(step("never", wake = null)); upsertStep(step("edge", instanceId = "i2", wake = 250))
        }
        checkEquals(
            listOf("i2" to "first", "i1" to "mid", "i2" to "edge"), s.read { dueWakeups(250) }, "dueWakeups(250)",
        )
        checkEquals(emptyList<Pair<String, String>>(), s.read { dueWakeups(99) }, "dueWakeups(99)")
    }

    /** Stamps every signed, not yet superseded row of (instance, stepOid); returns the count. */
    private fun supersedeSignatures(s: EngineStore) {
        s.transaction {
            insertSignature(signature("g1", "i1", "s1"))
            insertSignature(signature("g2", "i1", "s1"))
            insertSignature(signature("f1", "i1", "s1", outcome = "failed"))
            insertSignature(signature("old", "i1", "s1", supersededAt = 5))
            insertSignature(signature("o1", "i1", "s2"))
            insertSignature(signature("o2", "i2", "s1"))
        }
        checkEquals(2, s.transaction { supersedeSignatures("i1", "s1", 77) }, "superseded count")
        val by = s.read { signatures("i1") + signatures("i2") }.associateBy { it.id }
        checkEquals(77L, by["g1"]?.supersededAt, "g1 stamped")
        checkEquals(77L, by["g2"]?.supersededAt, "g2 stamped")
        checkEquals(null, by["f1"]?.supersededAt, "failed row untouched")
        checkEquals(5L, by["old"]?.supersededAt, "already superseded row keeps its stamp")
        checkEquals(null, by["o1"]?.supersededAt, "other step untouched")
        checkEquals(null, by["o2"]?.supersededAt, "other instance untouched")
        checkEquals(0, s.transaction { supersedeSignatures("i1", "s1", 88) }, "second supersede count")
    }

    private fun envRegistryRoundTrip(s: EngineStore) {
        checkEquals(EnvResourceRegistry(), s.read { envResources() }, "empty registry on a fresh store")
        val reg = EnvResourceRegistry(
            definitions = mapOf("env" to EnvDefinition("env", "lib", "1.0.0", 10, listOf(JsonObject(mapOf("name" to JsonPrimitive("Pool")))))),
            resources = mapOf(
                "env:Pool" to EnvResourceRow("env:Pool", "env", "Pool", "countable use with pool limits", useLimit = 3, inUse = 2, description = "ü 漢字"),
                "env:Names" to EnvResourceRow("env:Names", "env", "Names", "named pool", poolNames = listOf("A", "B"), availableNames = listOf("B")),
            ),
            waiters = listOf(EnvWaiterRow(4, "env:Pool", "i1", "s1", "acquire", amount = 2, granted = true, enqueuedAt = 9)),
            holders = listOf(EnvHolderRow(7, "env:Names", "i2", "s2", heldName = "A", acquiredAt = 8)),
            nextWaiterId = 5, nextHolderId = 8,
            log = listOf(EnvRegistryLogEntry(11, "reset", "env:Pool", "op", "reset Pool", listOf("i1"))),
        )
        s.transaction { saveEnvResources(reg) }
        checkEquals(reg, s.read { envResources() }, "registry after save (read)")
        checkEquals(reg, s.transaction { envResources() }, "registry after save (transaction)")
    }

    private fun countersRoundTrip(s: EngineStore) {
        checkEquals(RuntimeCounters(), s.read { runtimeCounters() }, "default counters on a fresh store")
        val c = RuntimeCounters(nextRuntimeNumber = 42, seqBucket = "2026-11-15", seqNext = 7)
        s.transaction { saveRuntimeCounters(c) }
        checkEquals(c, s.read { runtimeCounters() }, "counters after save")
    }

    /** A nested transaction joins the outer one: each sees the other's writes; an outer throw rolls back both. */
    private fun nestedJoins(s: EngineStore) {
        s.transaction {
            insertInstance(inst("i1"))
            s.transaction {
                check(instance("i1") != null) { "inner sees the outer's uncommitted write" }
                insertInstance(inst("i2"))
            }
            check(instance("i2") != null) { "outer sees the inner's write" }
        }
        s.read {
            check(instance("i1") != null && instance("i2") != null) { "both committed" }
        }
        expectThrows("outer throw after a nested transaction") {
            s.transaction {
                insertInstance(inst("i3"))
                s.transaction { insertInstance(inst("i4")) }
                throw Boom()
            }
        }
        s.read {
            checkEquals(null, instance("i3"), "outer write rolled back")
            checkEquals(null, instance("i4"), "joined inner write rolled back with the outer")
        }
    }

    /**
     * A throw out of a nested transaction that the outer block catches does NOT roll anything back:
     * the inner joined the outer (no savepoint), so its writes before the throw and every outer
     * write commit with the outer.
     */
    private fun caughtInnerThrowDoesNotRollBack(s: EngineStore) {
        s.transaction {
            insertInstance(inst("i1"))
            try {
                s.transaction { insertInstance(inst("i2")); throw Boom() }
            } catch (_: Boom) {
            }
            insertInstance(inst("i3"))
        }
        s.read {
            check(instance("i1") != null) { "outer write before the caught throw committed" }
            check(instance("i2") != null) { "inner write before the caught throw committed (joined, no savepoint)" }
            check(instance("i3") != null) { "outer write after the caught throw committed" }
        }
    }

    private fun rollbackOnThrow(s: EngineStore) {
        val t = expectThrows("throwing transaction") {
            s.transaction {
                insertInstance(inst("i1"))
                upsertStep(step("a", wake = 5))
                appendTrace(traceRow("i1", null, 1))
                throw Boom()
            }
        }
        check(t is Boom) { "the block's own exception propagates: got $t" }
        val probe: StoreTx.() -> Unit = {
            checkEquals(null, instance("i1"), "instance rolled back")
            checkEquals(0, steps("i1").size, "steps rolled back")
            checkEquals(0, trace("i1").size, "trace rolled back")
            checkEquals(emptyList<Pair<String, String>>(), dueWakeups(Long.MAX_VALUE), "no due wakeups")
        }
        s.read(probe)
        s.transaction(probe)
    }

    /** Every write through [EngineStore.read] throws [UnsupportedOperationException] and changes nothing. */
    private fun readRefusesWrites(s: EngineStore) {
        s.transaction { insertInstance(inst("i1")); upsertStep(step("a")) }
        val writes: List<Pair<String, StoreTx.() -> Unit>> = listOf(
            "insertInstance" to { insertInstance(inst("x")) },
            "updateInstance" to { updateInstance(inst("i1", status = InstanceStatus.RUNNING)) },
            "deleteInstance" to { deleteInstance("i1") },
            "upsertStep" to { upsertStep(step("b")) },
            "deleteStep" to { deleteStep("a") },
            "appendTrace" to { appendTrace(traceRow("i1", null, 1)) },
            "insertHistory" to { insertHistory(historyRow("i1")) },
            "deleteHistory" to { deleteHistory("h") },
            "upsertStepRun" to { upsertStepRun(stepRun("r", "i1")) },
            "insertSignature" to { insertSignature(signature("g", "i1", "s1")) },
            "supersedeSignatures" to { supersedeSignatures("i1", "s1", 1) },
            "appendControlEvent" to { appendControlEvent(controlEvent("i1")) },
            "saveEnvResources" to { saveEnvResources(EnvResourceRegistry(nextWaiterId = 9)) },
            "saveRuntimeCounters" to { saveRuntimeCounters(RuntimeCounters(nextRuntimeNumber = 9)) },
        )
        for ((name, w) in writes) {
            val t = expectThrows("$name inside read") { s.read(w) }
            check(t is UnsupportedOperationException) { "$name inside read: expected UnsupportedOperationException, got $t" }
        }
        s.read {
            checkEquals(setOf("i1"), (instancesByStatus(InstanceStatus.TERMINAL + InstanceStatus.QUEUED + InstanceStatus.RUNNING)).map { it.id }.toSet(), "instances")
            checkEquals(InstanceStatus.QUEUED, instance("i1")?.status, "instance status")
            checkEquals(listOf("a"), steps("i1").map { it.id }, "steps")
            checkEquals(0, trace("i1").size, "trace")
            checkEquals(null, history("i1"), "history")
            checkEquals(0, stepRuns("i1").size + signatures("i1").size + controlEvents("i1").size, "audit rows")
            checkEquals(EnvResourceRegistry(), envResources(), "registry")
            checkEquals(RuntimeCounters(), runtimeCounters(), "counters")
        }
    }

    /**
     * Review Focus 5: every JSON column keeps emoji, `ü`, CJK and a 60 000-char value intact, and
     * returns object keys in jsonb storage order (byte length, then bytes): `"b","a","10","2"` comes
     * back `"2","a","b","10"`, recursively (nested objects, objects inside arrays).
     */
    private fun jsonRoundTrip(s: EngineStore) {
        val long = "x".repeat(59_990) + "end-ü-😀"
        fun leaf() = JsonObject(linkedMapOf(
            "b" to JsonPrimitive("emoji 😀🚀"), "a" to JsonPrimitive("umlaut ü"), "10" to JsonPrimitive("CJK 漢字テスト"), "2" to JsonPrimitive(long),
        ))
        fun payload() = JsonObject(linkedMapOf(
            "b" to leaf(), "a" to JsonArray(listOf(leaf(), JsonPrimitive(3))), "10" to JsonPrimitive(true), "2" to JsonPrimitive(1.5),
        ))
        val arr = JsonArray(listOf(payload(), leaf()))
        val p = payload()
        s.transaction {
            insertInstance(inst("i1").copy(specJson = p, startingParams = p, propertyStore = p, engineState = p))
            upsertStep(step("a").copy(stepParams = p))
            insertHistory(historyRow("i1").copy(startingParams = p, outputs = arr, trace = arr, properties = p, stepParams = p, stepNames = p))
            upsertStepRun(stepRun("r1", "i1").copy(inputParameters = p, outputParameters = p, nodePath = arr))
        }
        val order = listOf("2", "a", "b", "10")
        fun checkOrder(e: JsonElement?, where: String) {
            when (e) {
                null -> throw AssertionError("$where: missing")
                is JsonObject -> {
                    checkEquals(order, e.keys.toList(), "$where key order")
                    e.forEach { (k, v) -> checkOrder(v, "$where.$k") }
                }
                is JsonArray -> e.forEachIndexed { i, v -> checkOrder(v, "$where[$i]") }
                else -> {}
            }
        }
        fun checkColumn(actual: JsonElement?, expected: JsonElement, where: String) {
            checkEquals(expected, actual, "$where content")
            checkOrder(actual, where)
        }
        for ((how, view) in listOf<Pair<String, (StoreTx.() -> Unit) -> Unit>>("read" to { b -> s.read(b) }, "transaction" to { b -> s.transaction(b) })) {
            view {
                val i = instance("i1") ?: throw AssertionError("$how: instance missing")
                checkColumn(i.specJson, p, "$how instance.specJson")
                checkColumn(i.startingParams, p, "$how instance.startingParams")
                checkColumn(i.propertyStore, p, "$how instance.propertyStore")
                checkColumn(i.engineState, p, "$how instance.engineState")
                checkColumn(steps("i1").single().stepParams, p, "$how step.stepParams")
                val h = history("i1") ?: throw AssertionError("$how: history missing")
                checkColumn(h.startingParams, p, "$how history.startingParams")
                checkColumn(h.outputs, arr, "$how history.outputs")
                checkColumn(h.trace, arr, "$how history.trace")
                checkColumn(h.properties, p, "$how history.properties")
                checkColumn(h.stepParams, p, "$how history.stepParams")
                checkColumn(h.stepNames, p, "$how history.stepNames")
                val r = stepRuns("i1").single()
                checkColumn(r.inputParameters, p, "$how stepRun.inputParameters")
                checkColumn(r.outputParameters, p, "$how stepRun.outputParameters")
                checkColumn(r.nodePath, arr, "$how stepRun.nodePath")
            }
        }
    }

    /** endedAt < endedBefore (strict), status in the set, oldest endedAt first, at most limit; null endedAt never matches. */
    private fun finishedInstancesOrderAndLimit(s: EngineStore) {
        s.transaction {
            insertInstance(inst("c1", InstanceStatus.COMPLETED, endedAt = 300))
            insertInstance(inst("a1", InstanceStatus.ABORTED, endedAt = 100))
            insertInstance(inst("e1", InstanceStatus.ERRORED, endedAt = 200))
            insertInstance(inst("s1", InstanceStatus.STOPPED, endedAt = 400))
            insertInstance(inst("edge", InstanceStatus.COMPLETED, endedAt = 500))
            insertInstance(inst("noend", InstanceStatus.COMPLETED, endedAt = null))
            insertInstance(inst("run", InstanceStatus.RUNNING, endedAt = 50))
        }
        s.read {
            checkEquals(listOf("a1", "e1", "c1", "s1"), finishedInstances(InstanceStatus.TERMINAL, 500, 10).map { it.id }, "all terminal before 500")
            checkEquals(listOf("a1", "e1"), finishedInstances(InstanceStatus.TERMINAL, 500, 2).map { it.id }, "limit 2")
            checkEquals(listOf("c1", "edge"), finishedInstances(setOf(InstanceStatus.COMPLETED), 501, 10).map { it.id }, "completed only, before 501")
            checkEquals(emptyList<String>(), finishedInstances(InstanceStatus.TERMINAL, 100, 10).map { it.id }, "strictly before 100")
        }
    }

    /** deleteInstance removes the instance, its steps and trace only; history and audit rows survive. */
    private fun deleteInstanceKeepsHistory(s: EngineStore) {
        s.transaction {
            insertInstance(inst("i1", InstanceStatus.COMPLETED, label = "L1", endedAt = 10))
            insertInstance(inst("i2", label = "L2"))
            upsertStep(step("a", wake = 5)); upsertStep(step("b", instanceId = "i2", wake = 5))
            appendTrace(traceRow("i1", "a", 1)); appendTrace(traceRow("i2", "b", 1))
            insertHistory(historyRow("i1", label = "L1"))
            upsertStepRun(stepRun("r1", "i1"))
            insertSignature(signature("g1", "i1", "a"))
            appendControlEvent(controlEvent("i1"))
        }
        s.transaction { deleteInstance("i1"); deleteInstance("no-such-instance") }
        s.read {
            checkEquals(null, instance("i1"), "deleted instance")
            checkEquals(0, steps("i1").size, "deleted instance's steps")
            checkEquals(0, trace("i1").size, "deleted instance's trace")
            checkEquals(listOf("i2" to "b"), dueWakeups(Long.MAX_VALUE), "due wakeups after delete")
            checkEquals("completed", history("i1")?.finalState, "history survives")
            checkEquals(1, stepRuns("i1").size, "step runs survive")
            checkEquals(1, signatures("i1").size, "signatures survive")
            checkEquals(1, controlEvents("i1").size, "control events survive")
            check(runtimeLabelExists("L1")) { "the deleted run's label stays taken through its history row" }
            check(instance("i2") != null) { "other instance untouched" }
            checkEquals(listOf("b"), steps("i2").map { it.id }, "other instance's steps")
            checkEquals(1, trace("i2").size, "other instance's trace")
        }
    }

    /**
     * A store failure (here a duplicate runtime label) that the block CATCHES still poisons the
     * transaction: a later store call throws [StoreTransactionPoisonedException], the outermost
     * transaction throws [StoreTransactionFailedException] (cause = the first failure) whether the
     * block then returns or throws, and nothing of it commits. A fresh transaction afterwards works.
     */
    private fun storeFailurePoisonsTransaction(s: EngineStore) {
        s.transaction { insertInstance(inst("i0", label = "L0")) }
        var dup: Throwable? = null
        var later: Throwable? = null
        // 1. The block catches the failure and the later refusal, then returns normally.
        val t1 = expectThrows("transaction after a caught store failure (block returns)") {
            s.transaction {
                insertInstance(inst("a1"))
                try { insertInstance(inst("a2", label = "L0")) } catch (e: Exception) { dup = e }
                try { insertInstance(inst("a3")) } catch (e: Exception) { later = e }
            }
        }
        check(dup != null) { "the duplicate-label insert threw" }
        check(later is StoreTransactionPoisonedException) { "a store call after the failure is refused: got $later" }
        check(t1 is StoreTransactionFailedException) { "outermost throws StoreTransactionFailedException: got $t1" }
        check(t1.cause === dup) { "its cause is the first store failure: got ${t1.cause}" }
        // 2. The block catches the failure, then its next (uncaught) store call is refused.
        val t2 = expectThrows("transaction after a caught store failure (block throws)") {
            s.transaction {
                insertInstance(inst("b1"))
                try { insertInstance(inst("b2", label = "L0")) } catch (_: Exception) {}
                s.transaction { insertInstance(inst("b3")) }
            }
        }
        check(t2 is StoreTransactionFailedException) { "outermost throws StoreTransactionFailedException: got $t2" }
        s.read {
            for (id in listOf("a1", "a2", "a3", "b1", "b2", "b3")) checkEquals(null, instance(id), "$id rolled back")
            checkEquals("L0", instance("i0")?.runtimeLabel, "earlier commit untouched")
        }
        s.transaction { insertInstance(inst("c1")) }
        check(s.read { instance("c1") } != null) { "a fresh transaction after a poisoned one commits" }
    }


    // ── history reads (Plan 5) ──

    private fun fullHistoryRow(instanceId: String, id: String, finalState: String, masterOid: String, finishedAt: Long) = HistoryRow(
        instanceId = instanceId, finalState = finalState, id = id, runtimeNumber = 7, runtimeLabel = "RW-$instanceId",
        masterName = "Name $masterOid", masterOid = masterOid, masterVersion = "2.0.0", masterState = "Effective",
        startedAt = finishedAt - 5, finishedAt = finishedAt, scheduleLabel = if (instanceId == "i3") "RS-1" else null,
        startingParams = JsonObject(mapOf("p" to JsonPrimitive("v"))), outputs = JsonArray(listOf(JsonPrimitive("o"))),
        trace = JsonArray(listOf(JsonObject(mapOf("state" to JsonPrimitive("COMPLETED"))))),
        properties = JsonObject(mapOf("k" to JsonPrimitive("v"))), createdAt = finishedAt,
    )

    private fun summaryOf(r: HistoryRow) = HistorySummary(
        id = r.id, instanceId = r.instanceId, runtimeLabel = r.runtimeLabel, masterOid = r.masterOid, masterName = r.masterName,
        masterVersion = r.masterVersion, masterState = r.masterState, finalState = r.finalState, startedAt = r.startedAt,
        finishedAt = r.finishedAt, scheduleLabel = r.scheduleLabel,
    )

    /** historySummaries: newest finishedAt first, then id; null filter = any, empty set = none; at most limit; every summary field. */
    private fun historySummariesOrderAndFilters(s: EngineStore) {
        val h1 = fullHistoryRow("i1", "hb", "completed", "m1", 10)
        val h2 = fullHistoryRow("i2", "ha", "stopped", "m2", 30)
        val h3 = fullHistoryRow("i3", "hc", "errored", "m1", 20)
        val h4 = fullHistoryRow("i4", "hd", "completed", "m2", 30)
        s.transaction { listOf(h1, h2, h3, h4).forEach { insertHistory(it) } }
        s.read {
            checkEquals(listOf(h2, h4, h3, h1).map(::summaryOf), historySummaries(null, null, 500), "all, newest first then id")
            checkEquals(listOf("hd", "hb"), historySummaries(setOf("completed"), null, 500).map { it.id }, "finalStates filter")
            checkEquals(listOf("ha", "hd", "hb"), historySummaries(setOf("completed", "stopped"), null, 500).map { it.id }, "two final states")
            checkEquals(listOf("hc", "hb"), historySummaries(null, setOf("m1"), 500).map { it.id }, "masterOids filter")
            checkEquals(listOf("hd"), historySummaries(setOf("completed"), setOf("m2"), 500).map { it.id }, "both filters")
            checkEquals(emptyList<HistorySummary>(), historySummaries(emptySet(), null, 500), "an empty state set matches nothing")
            checkEquals(emptyList<HistorySummary>(), historySummaries(null, emptySet(), 500), "an empty oid set matches nothing")
            checkEquals(listOf("ha", "hd"), historySummaries(null, null, 2).map { it.id }, "limit")
        }
    }

    /** historyById by the row's own history id (full row, JSON columns included); historyByInstance as a summary. */
    private fun historyByIdAndByInstance(s: EngineStore) {
        val h1 = fullHistoryRow("i1", "hb", "completed", "m1", 10)
        val h3 = fullHistoryRow("i3", "hc", "errored", "m1", 20)
        s.transaction { insertHistory(h1); insertHistory(h3) }
        s.read {
            val got = historyById("hc") ?: throw AssertionError("historyById(hc) missing")
            checkEquals(h3, got, "historyById returns the full row")
            checkEquals(null, historyById("i3"), "historyById is not keyed by instance id")
            checkEquals(null, historyById("nope"), "unknown history id")
            checkEquals(summaryOf(h1), historyByInstance("i1"), "historyByInstance summary")
            checkEquals(null, historyByInstance("hb"), "historyByInstance is not keyed by history id")
            checkEquals(null, historyByInstance("nope"), "unknown instance")
        }
        checkEquals(summaryOf(h3), s.transaction { historyByInstance("i3") }, "historyByInstance inside a transaction")
    }

    /**
     * deleteHistory by the row's own history id: the row and its instance's step runs, signatures and control events
     * go; another record's stay; an unknown or already deleted id is false and removes nothing. Many deletes in one
     * transaction work (no bind-variable limit).
     */
    private fun deleteHistoryRemovesTheRecordOnly(s: EngineStore) {
        s.transaction {
            insertHistory(fullHistoryRow("ia", "ha", "completed", "m1", 10))
            insertHistory(fullHistoryRow("ib", "hb", "completed", "m1", 20))
            for (i in listOf("ia", "ib")) {
                upsertStepRun(stepRun("r-$i", i))
                insertSignature(signature("g-$i", i, "s1"))
                appendControlEvent(controlEvent(i))
            }
        }
        checkEquals(true, s.transaction { deleteHistory("ha") }, "an existing record")
        s.read {
            checkEquals(null, historyById("ha"), "the row is gone")
            checkEquals(null, history("ia"), "also by instance")
            checkEquals(0, stepRuns("ia").size + signatures("ia").size + controlEvents("ia").size, "its audit rows are gone")
            checkEquals("hb", historyById("hb")?.id, "the other record stays")
            checkEquals(listOf(1, 1, 1), listOf(stepRuns("ib").size, signatures("ib").size, controlEvents("ib").size), "the other record's audit rows stay")
        }
        checkEquals(false, s.transaction { deleteHistory("ha") }, "already deleted")
        checkEquals(false, s.transaction { deleteHistory("nope") }, "unknown id")
        checkEquals(false, s.transaction { deleteHistory("ib") }, "not keyed by instance id")
        s.transaction { for (n in 1..1200) insertHistory(fullHistoryRow("x$n", "hx$n", "completed", "m1", 5)) }
        checkEquals(1200, s.transaction { (1..1200).count { deleteHistory("hx$it") } }, "many in one transaction")
        checkEquals(listOf("hb"), s.read { historySummaries(null, null, 5000) }.map { it.id }, "only the other record is left")
    }
}
