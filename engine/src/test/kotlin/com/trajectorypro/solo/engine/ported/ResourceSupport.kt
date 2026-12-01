package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.EnvImportResult
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.junit.jupiter.api.Assertions.assertEquals

/**
 * Shared harness for the TRY/CATCH and resource ports. The reference tests seed `queued` rows and
 * pump; here [start] creates the run and pumps. Where a reference test edits a registry table
 * directly ("reduced to its registry effect"), [editRegistry] edits the store's document the same way.
 */
internal abstract class EngineTestBase : DueWorkTestBase() {
    protected fun j(s: String): JsonElement = Json.parseToJsonElement(s)

    /** A workflow spec from raw step/connection JSON (no schemaVersion, like the reference fixtures). */
    protected fun wf(oid: String, steps: List<String>, conns: List<String>, extra: String = ""): JsonElement =
        j(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"},""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
        )

    /** Create and pump (the reference's seedQueued + pumpUntilQuiet). */
    protected fun run(spec: JsonElement, params: Map<String, String> = emptyMap()): String {
        val id = engine.createInstance(spec, params)
        engine.pumpUntilQuiet()
        return id
    }

    protected fun submit(
        id: String, oid: String, action: String = "submit", idx: Int? = null, mode: String? = null, error: String? = null,
    ) {
        val out = engine.submit(id, oid, UserAction(action = action, failureMode = mode, error = error), idx)
        if (out is SubmitOutcome.Rejected) throw IllegalStateException("${out.code}: ${out.message}")
        engine.pumpUntilQuiet()
    }

    protected fun fail(id: String, oid: String, mode: String, error: String, idx: Int? = null) = submit(id, oid, "fail", idx, mode, error)

    /** Every trace row as (stepOid, state, afterAction), in order_index order. */
    protected fun allTrace(id: String): List<Triple<String?, String, Int?>> =
        store.transaction { trace(id) }.sortedWith(compareBy({ it.orderIndex }, { it.id })).map { Triple(it.stepOid, it.state, it.afterAction) }

    /** Every trace row as (stepOid, state, error). */
    protected fun traceErrors(id: String): List<Triple<String?, String, String?>> =
        store.transaction { trace(id) }.sortedWith(compareBy({ it.orderIndex }, { it.id })).map { Triple(it.stepOid, it.state, it.error) }

    protected fun props(id: String): Map<String, String> = engine.properties(id)

    // ── workflow tier ──

    /** The persisted workflow-tier pool state for [key] (`engine_state.resources`). */
    protected fun pool(id: String, key: String): JsonObject {
        val res = engineState(id)["resources"] as? JsonObject ?: error("no resources in engine_state")
        val entry = (res["resources"] as JsonArray).firstOrNull { (it as JsonArray)[0].let { k -> (k as JsonPrimitive).content == key } }
            ?: error("no resource $key")
        return (entry as JsonArray)[1] as JsonObject
    }

    protected fun JsonObject.int(k: String): Int = (this[k] as JsonPrimitive).intOrNull!!
    protected fun JsonObject.queueAmounts(): List<Pair<String, Int>> =
        (this["queue"] as JsonArray).map { q -> (q as JsonObject).let { (it["stepOid"] as JsonPrimitive).content to it.int("amount") } }

    protected fun obj(id: String, key: String): JsonObject = engineState(id)[key] as? JsonObject ?: JsonObject(emptyMap())

    // ── environment tier ──

    protected fun importEnv(json: String): EnvImportResult =
        engine.importEnvironmentDefinition(SpecJson.parseEnvironment(j(json)))

    protected fun registry(): EnvResourceRegistry = engine.resourceRegistry()
    protected fun resourceRow(key: String): EnvResourceRow = registry().resources[key] ?: error("no registry row $key")
    protected fun waiterRows(): List<EnvWaiterRow> = registry().waiters.sortedBy { it.id }
    protected fun holderRows(key: String? = null): List<EnvHolderRow> = registry().holders.filter { key == null || it.key == key }.sortedBy { it.id }
    protected fun holdersOf(id: String): List<EnvHolderRow> = registry().holders.filter { it.instanceId == id }.sortedBy { it.id }

    /** [holderRows] as (instanceId, amount, heldName), oldest first. */
    protected fun holders(key: String): List<Triple<String, Int, String?>> = holderRows(key).map { Triple(it.instanceId, it.amount, it.heldName) }

    protected fun editRegistry(f: EnvResourceRegistry.() -> EnvResourceRegistry) {
        store.transaction { saveEnvResources(envResources().f()) }
    }

    /** `engine_state.envHolds` / `envHoldsRevoked` as (name, stepOid, amount, heldName). */
    protected fun holds(id: String, key: String = "envHolds"): List<List<Any?>> =
        ((engineState(id)[key] as? JsonArray) ?: JsonArray(emptyList())).map { e ->
            val o = e as JsonObject
            listOf(
                (o["name"] as JsonPrimitive).content, (o["stepOid"] as JsonPrimitive).content,
                o.int("amount"), (o["heldName"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull,
            )
        }

    protected fun hold(name: String, stepOid: String, amount: Int = 1, heldName: String? = null) = listOf(name, stepOid, amount, heldName)

    protected fun assertRowState(expected: String, id: String, oid: String) = assertEquals(expected, state(id, oid), "row state of $oid")
}
