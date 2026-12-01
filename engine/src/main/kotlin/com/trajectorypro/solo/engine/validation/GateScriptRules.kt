package com.trajectorypro.solo.engine.validation

import kotlinx.serialization.json.JsonObject

/** types.ts `GATE_MAX_DELAY_SECONDS`: 364 days. */
internal const val GATE_MAX_DELAY_SECONDS = 31449600

private fun isWhole(d: Double) = d == Math.rint(d) && !d.isInfinite()

/**
 * Phase A1.6 (validator.ts:322-373): GATE structural rules. Binding-resolution problems are
 * deliberately not errors here (they are warnings, see ResourceRules.kt).
 */
internal fun gateValidation(steps: List<JsonObject>, connections: List<JsonObject>): ValidationResult? {
    for (step in steps) {
        if (normalizeStepType(step["step_type"]) != "GATE") continue
        val oid = jsStr(step["oid"])
        val inDeg = connections.count { it["to_step_id"] == step["oid"] }
        val outDeg = connections.count { it["from_step_id"] == step["oid"] }
        if (inDeg != 1 || outDeg != 1) {
            return failStep("GATE_WRONG_DEGREE", "GATE must have exactly 1 incoming and 1 outgoing connection (has $inDeg in, $outDeg out)", oid)
        }
        val gc = step["gate_config"]
        if (gc.has("cycle_seconds")) {
            val cycle = gc["cycle_seconds"]
            val n = cycle.num()
            if (n == null || !(n >= 1 && n <= GATE_MAX_DELAY_SECONDS)) {
                return failStep("INVALID_GATE_CYCLE", "gate_config.cycle_seconds must be a number from 1 to $GATE_MAX_DELAY_SECONDS (got '${jsStr(cycle)}')", oid)
            }
        }
        // Spec 2026-10-13 §3.2: timed gates.
        val hasMode = gc.has("mode")
        val mode = gc["mode"]
        if (hasMode && mode.str() != "condition" && mode.str() != "timer" && mode.str() != "condition_or_timer") {
            return failStep("INVALID_GATE_MODE", "gate_config.mode must be 'condition', 'timer' or 'condition_or_timer' (got '${jsStr(mode)}')", oid)
        }
        val timed = mode.str() == "timer" || mode.str() == "condition_or_timer"
        val hasDelay = gc.has("delay_seconds")
        val delay = gc["delay_seconds"]
        if (timed && !hasDelay) {
            return failStep("GATE_DELAY_REQUIRED", "gate_config.delay_seconds is required when mode is '${jsStr(mode)}'", oid)
        }
        if (!timed && hasDelay) {
            return failStep("GATE_DELAY_WITHOUT_TIMER", "gate_config.delay_seconds is only valid with mode 'timer' or 'condition_or_timer'", oid)
        }
        if (hasDelay) {
            val n = delay.num()
            if (n == null || !isWhole(n) || n < 1 || n > GATE_MAX_DELAY_SECONDS) {
                return failStep("INVALID_GATE_DELAY", "gate_config.delay_seconds must be a whole number of seconds from 1 to $GATE_MAX_DELAY_SECONDS (got '${jsStr(delay)}')", oid)
            }
        }
        // A GATE never acquires resources (validator.ts:356-370): declaring any is a hard error.
        if (step["resource_command_specifications"].items().isNotEmpty()) {
            return failStep("GATE_RESOURCES_UNSUPPORTED", "GATE steps cannot declare resource commands", oid)
        }
    }
    return null
}

/** Phase A1.7 (validator.ts:377-404): repeating SCRIPT rules (spec 2026-10-13 §6.1). */
internal fun scriptValidation(steps: List<JsonObject>): ValidationResult? {
    for (step in steps) {
        if (normalizeStepType(step["step_type"]) != "SCRIPT") continue
        val oid = jsStr(step["oid"])
        val sc = step["script_config"]
        if (!sc.has("repeat")) continue
        val repeat = sc["repeat"]
        if (repeat !is JsonObject) {
            return failStep("INVALID_SCRIPT_REPEAT", "script_config.repeat must be an object", oid)
        }
        val hasCycle = repeat.containsKey("cycle_seconds")
        val cycle = repeat["cycle_seconds"]
        val hasLimit = repeat.containsKey("time_limit_seconds")
        val limit = repeat["time_limit_seconds"]
        val hasOnLimit = repeat.containsKey("on_time_limit")
        val onLimit = repeat["on_time_limit"]
        if (hasCycle) {
            val n = cycle.num()
            if (n == null || !(n >= 1 && n <= GATE_MAX_DELAY_SECONDS)) {
                return failStep("INVALID_SCRIPT_CYCLE", "script_config.repeat.cycle_seconds must be a number from 1 to $GATE_MAX_DELAY_SECONDS (got '${jsStr(cycle)}')", oid)
            }
        }
        if (hasLimit) {
            val n = limit.num()
            if (n == null || !isWhole(n) || n < 1 || n > GATE_MAX_DELAY_SECONDS) {
                return failStep("INVALID_SCRIPT_TIME_LIMIT", "script_config.repeat.time_limit_seconds must be a whole number of seconds from 1 to $GATE_MAX_DELAY_SECONDS (got '${jsStr(limit)}')", oid)
            }
        }
        if (hasOnLimit && onLimit.str() != "error" && onLimit.str() != "complete") {
            return failStep("INVALID_SCRIPT_TIME_LIMIT_ACTION", "script_config.repeat.on_time_limit must be 'error' or 'complete' (got '${jsStr(onLimit)}')", oid)
        }
        if (hasOnLimit && !hasLimit) {
            return failStep("SCRIPT_TIME_LIMIT_ACTION_WITHOUT_LIMIT", "script_config.repeat.on_time_limit is only valid with time_limit_seconds", oid)
        }
    }
    return null
}
