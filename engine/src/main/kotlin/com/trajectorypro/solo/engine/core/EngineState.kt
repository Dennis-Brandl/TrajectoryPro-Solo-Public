package com.trajectorypro.solo.engine.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

private val EMPTY = JsonObject(emptyMap())
private val EMPTY_ARR = JsonArray(emptyList())

/**
 * Typed view over `workflow_instance.engine_state` (E.3). Structured sub-documents whose shape is
 * owned by a later task stay as raw JSON; simple counters and string lists are typed. The store
 * persists through `JsonbOrder.reorder`, so reloads reproduce jsonb key order.
 */
data class EngineState(
    val orderCounters: Map<String, Int> = emptyMap(),
    val routingContext: JsonObject = EMPTY,
    val waitAll: JsonObject = EMPTY,
    val activeCatches: JsonObject = EMPTY,
    val resources: JsonObject? = null,
    val stepSnapshots: JsonObject = EMPTY,
    val childActive: JsonObject = EMPTY,
    val childProperties: JsonObject = EMPTY,
    val blockedOnResources: JsonObject = EMPTY,
    val deferredRouting: List<String> = emptyList(),
    val deferredFailures: JsonArray = EMPTY_ARR,
    val pausedAt: Map<String, Long> = emptyMap(),
    val stoppedActions: List<String> = emptyList(),
    val controlPassAttempts: Int = 0,
    val userActionCounter: Int = 0,
    val releasedOnCatch: JsonObject = EMPTY,
    val resolvedAmounts: JsonObject = EMPTY,
    val armedGates: JsonObject = EMPTY,
    val scriptRuns: JsonObject = EMPTY,
    val envHolds: JsonArray = EMPTY_ARR,
    val envHoldsRevoked: JsonArray = EMPTY_ARR,
    val pausingSince: Long? = null,
    val pauseUndeliveredWarned: List<String> = emptyList(),
    val pauseUnreachableWarned: List<String> = emptyList(),
    val pauseRefused: List<String> = emptyList(),
    val pollWarned: List<String> = emptyList(),
    val pollFailingSince: Map<String, Long> = emptyMap(),
    val operatorCleanup: JsonObject? = null,
    val backFrom: JsonObject = EMPTY,
    val lastFormValues: JsonObject = EMPTY,
    val backPrefill: JsonObject = EMPTY,
) {
    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "orderCounters" to JsonObject(orderCounters.mapValues { JsonPrimitive(it.value) }),
        "routingContext" to routingContext,
        "waitAll" to waitAll,
        "activeCatches" to activeCatches,
        "resources" to (resources ?: JsonNull),
        "stepSnapshots" to stepSnapshots,
        "childActive" to childActive,
        "childProperties" to childProperties,
        "blockedOnResources" to blockedOnResources,
        "deferredRouting" to strings(deferredRouting),
        "deferredFailures" to deferredFailures,
        "pausedAt" to longs(pausedAt),
        "stoppedActions" to strings(stoppedActions),
        "controlPassAttempts" to JsonPrimitive(controlPassAttempts),
        "userActionCounter" to JsonPrimitive(userActionCounter),
        "releasedOnCatch" to releasedOnCatch,
        "resolvedAmounts" to resolvedAmounts,
        "armedGates" to armedGates,
        "scriptRuns" to scriptRuns,
        "envHolds" to envHolds,
        "envHoldsRevoked" to envHoldsRevoked,
        "pausingSince" to (pausingSince?.let { JsonPrimitive(it) } ?: JsonNull),
        "pauseUndeliveredWarned" to strings(pauseUndeliveredWarned),
        "pauseUnreachableWarned" to strings(pauseUnreachableWarned),
        "pauseRefused" to strings(pauseRefused),
        "pollWarned" to strings(pollWarned),
        "pollFailingSince" to longs(pollFailingSince),
        "operatorCleanup" to (operatorCleanup ?: JsonNull),
        "backFrom" to backFrom,
        "lastFormValues" to lastFormValues,
        "backPrefill" to backPrefill,
    ))

    companion object {
        private fun strings(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })
        private fun longs(m: Map<String, Long>) = JsonObject(m.mapValues { JsonPrimitive(it.value) })
        private fun num(p: JsonElement?): Long? =
            (p as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

        /** Load semantics of `loadEngineState` (E.3): non-object -> defaults; absent or null key -> default. */
        fun fromJson(e: JsonElement?): EngineState {
            val o = e as? JsonObject ?: return EngineState()
            fun get(k: String): JsonElement? = o[k]?.takeIf { it !is JsonNull }
            fun obj(k: String) = get(k) as? JsonObject ?: EMPTY
            fun arr(k: String) = get(k) as? JsonArray ?: EMPTY_ARR
            fun strs(k: String) = (get(k) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            fun longMap(k: String) = obj(k).mapNotNull { (key, v) -> num(v)?.let { key to it } }.toMap()
            val cleanup = get("operatorCleanup")?.let { c ->
                val truthy = when (c) {
                    is JsonPrimitive ->
                        if (c.isString) c.content.isNotEmpty()
                        else c.booleanOrNull ?: ((c.doubleOrNull ?: 0.0).let { it != 0.0 && !it.isNaN() })
                    else -> true
                }
                if (!truthy) null
                else (c as? JsonObject)?.let { co ->
                    if (co["pendingAborts"].let { it == null || it is JsonNull }) JsonObject(co + ("pendingAborts" to EMPTY_ARR)) else co
                }
            }
            return EngineState(
                orderCounters = obj("orderCounters").mapNotNull { (k, v) -> num(v)?.let { k to it.toInt() } }.toMap(),
                routingContext = obj("routingContext"), waitAll = obj("waitAll"), activeCatches = obj("activeCatches"),
                resources = get("resources") as? JsonObject,
                stepSnapshots = obj("stepSnapshots"), childActive = obj("childActive"),
                childProperties = obj("childProperties"), blockedOnResources = obj("blockedOnResources"),
                deferredRouting = strs("deferredRouting"), deferredFailures = arr("deferredFailures"),
                pausedAt = longMap("pausedAt"), stoppedActions = strs("stoppedActions"),
                controlPassAttempts = num(get("controlPassAttempts"))?.toInt() ?: 0,
                userActionCounter = num(get("userActionCounter"))?.toInt() ?: 0,
                releasedOnCatch = obj("releasedOnCatch"), resolvedAmounts = obj("resolvedAmounts"),
                armedGates = obj("armedGates"), scriptRuns = obj("scriptRuns"),
                envHolds = arr("envHolds"), envHoldsRevoked = arr("envHoldsRevoked"),
                pausingSince = num(get("pausingSince")),
                pauseUndeliveredWarned = strs("pauseUndeliveredWarned"),
                pauseUnreachableWarned = strs("pauseUnreachableWarned"),
                pauseRefused = strs("pauseRefused"), pollWarned = strs("pollWarned"),
                pollFailingSince = longMap("pollFailingSince"),
                operatorCleanup = cleanup,
                backFrom = obj("backFrom"), lastFormValues = obj("lastFormValues"), backPrefill = obj("backPrefill"),
            )
        }
    }
}
