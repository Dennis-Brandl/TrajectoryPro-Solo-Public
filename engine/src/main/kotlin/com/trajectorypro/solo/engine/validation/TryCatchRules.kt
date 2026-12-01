package com.trajectorypro.solo.engine.validation

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** catch-network.ts `CatchNetworkPartition`. Oids are kept as raw JSON elements. */
internal class CatchPartition(
    val mainFlowStepOids: Set<JsonElement>,
    val catchNetworkStepOids: Set<JsonElement>,
    /** catch_id (String(x)) -> step oids reachable from that CATCH (only if the subgraph contains a RETURN). */
    val networksByCatchId: Map<String, Set<JsonElement>>,
)

/** catch-network.ts `partitionCatchNetworks` (spec §6.5). Uses the RAW step_type, no normalisation. */
internal fun partitionCatchNetworks(steps: List<JsonObject>, connections: List<JsonObject>): CatchPartition {
    val outEdges = HashMap<JsonElement?, MutableList<JsonElement?>>()
    for (c in connections) outEdges.getOrPut(c["from_step_id"]) { ArrayList() }.add(c["to_step_id"])
    val typeByOid = HashMap<JsonElement?, JsonElement?>()
    for (s in steps) typeByOid[s["oid"]] = s["step_type"]

    val networks = LinkedHashMap<String, Set<JsonElement>>()
    val inCatch = LinkedHashSet<JsonElement>()
    for (step in steps) {
        if (step["step_type"].str() != "CATCH" || !jsTruthy(step["catch_id"])) continue
        val visited = LinkedHashSet<JsonElement?>()
        val queue = ArrayDeque<JsonElement?>()
        queue.add(step["oid"])
        var hasReturn = false
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            if (typeByOid[cur].str() == "RETURN") hasReturn = true
            for (n in outEdges[cur] ?: emptyList()) if (n !in visited) queue.add(n)
        }
        if (hasReturn) {
            val v = visited.filterNotNull().toSet()
            networks[jsStr(step["catch_id"])] = v
            inCatch += v
        }
    }
    val main = steps.mapNotNull { it["oid"] }.filter { it !in inCatch }.toSet()
    return CatchPartition(main, inCatch, networks)
}

private val TRY_SCOPED = setOf("ACTION PROXY", "SCRIPT", "USER INTERACTION", "YES NO", "WORKFLOW PROXY", "GATE")
private val STEP_MODES = setOf("ERROR", "ABORT", "TIMEOUT")
private val WORKFLOW_MODES = setOf("ERROR", "ABORT", "TIMEOUT", "OPERATOR_STOP", "OPERATOR_ABORT")
private val COMMANDS = setOf("ABANDON", "RESTART", "GOTO", "RETRY", "COMPLETE")

/** Phase A1.5 (validator.ts:203-317): TRY/CATCH/RETURN structural, cross-reference and topology rules. */
internal fun tryCatchValidation(workflow: JsonObject, steps: List<JsonObject>, connections: List<JsonObject>): ValidationResult? {
    for (step in steps) {
        val type = normalizeStepType(step["step_type"])
        val oid = jsStr(step["oid"])
        val inDeg = connections.count { it["to_step_id"] == step["oid"] }
        val outDeg = connections.count { it["from_step_id"] == step["oid"] }

        if (type == "CATCH" && (inDeg != 0 || outDeg != 1)) {
            return failStep("CATCH_WRONG_DEGREE", "CATCH must have 0 incoming and 1 outgoing connection (has $inDeg in, $outDeg out)", oid)
        }
        if (type == "RETURN" && (inDeg != 1 || outDeg != 0)) {
            return failStep("RETURN_WRONG_DEGREE", "RETURN must have 1 incoming and 0 outgoing connections (has $inDeg in, $outDeg out)", oid)
        }

        val tries = step["try_specifications"].items()
        if (tries.isNotEmpty()) {
            if (type !in TRY_SCOPED) {
                return failStep("TRY_ON_INVALID_STEP", "try_specifications not allowed on step_type '$type'", oid)
            }
            val seen = HashSet<String>()
            for (t in tries) {
                val mode = t["mode"]
                if (mode.str() !in STEP_MODES) return failStep("INVALID_TRY_MODE", "invalid try mode '${jsStr(mode)}'", oid)
                if (!seen.add(mode.str()!!)) return failStep("DUPLICATE_TRY_MODE", "mode '${jsStr(mode)}' appears more than once", oid)
            }
        }

        if (type == "RETURN") {
            val rc = step["return_config"]
            val command = rc["command"]
            // A RETURN must carry a valid command (validator.ts:248-253).
            if (!jsTruthy(rc) || !jsTruthy(command) || command.str() !in COMMANDS) {
                val shown = command.orNullish()?.let { jsStr(it) } ?: "none"
                return failStep("INVALID_RETURN_COMMAND", "RETURN requires a valid return_config.command (got '$shown')", oid)
            }
            val restartMode = rc["restart_mode"]
            if (command.str() == "RESTART" && !jsTruthy(restartMode)) return failStep("MISSING_RESTART_MODE", "RESTART requires restart_mode", oid)
            if (jsTruthy(restartMode) && restartMode.str() != "CLEAN" && restartMode.str() != "KEEP") {
                return failStep("INVALID_RESTART_MODE", "invalid restart_mode '${jsStr(restartMode)}'", oid)
            }
            if (command.str() == "GOTO" && !jsTruthy(rc["goto_step_oid"])) return failStep("MISSING_GOTO_TARGET", "GOTO requires goto_step_oid", oid)
        }
    }

    // Workflow-level rows: same duplicate rules, wider mode set (spec 2026-11-06).
    val wfTries = workflow["try_specifications"].items()
    if (wfTries.isNotEmpty()) {
        val seenWf = HashSet<String>()
        for (t in wfTries) {
            val mode = t["mode"]
            if (mode.str() !in WORKFLOW_MODES) return failStep("INVALID_TRY_MODE", "invalid workflow-level try mode '${jsStr(mode)}'")
            if (!seenWf.add(mode.str()!!)) return failStep("DUPLICATE_TRY_MODE", "workflow-level mode '${jsStr(mode)}' appears more than once")
        }
    }

    // Cross-reference: catch_id uniqueness, TRY->CATCH resolution, GOTO target.
    val catchIds = HashSet<JsonElement>()
    for (step in steps) {
        if (normalizeStepType(step["step_type"]) != "CATCH") continue
        val cid = step["catch_id"]
        if (!jsTruthy(cid)) continue
        if (!catchIds.add(cid!!)) {
            return failStep("DUPLICATE_CATCH_ID", "catch_id '${jsStr(cid)}' used by more than one CATCH", jsStr(step["oid"]))
        }
    }
    val oidSet = steps.mapNotNull { it["oid"] }.toSet()
    val partition = partitionCatchNetworks(steps, connections)
    for (step in steps) {
        for (t in step["try_specifications"].items()) {
            val cid = t["catch_id"]
            if (cid == null || cid !in catchIds) {
                return failStep("UNMATCHED_TRY", "TRY references undefined catch_id '${jsStr(cid)}'", jsStr(step["oid"]))
            }
        }
        if (normalizeStepType(step["step_type"]) == "RETURN") {
            val rc = step["return_config"]
            val target = rc["goto_step_oid"]
            if (rc["command"].str() == "GOTO" && jsTruthy(target)) {
                if (target !in oidSet) return failStep("GOTO_TARGET_NOT_FOUND", "GOTO target '${jsStr(target)}' not found", jsStr(step["oid"]))
                if (target in partition.catchNetworkStepOids) {
                    return failStep("GOTO_TARGET_IN_CATCH", "GOTO target '${jsStr(target)}' is inside a catch network", jsStr(step["oid"]))
                }
            }
        }
    }
    for (t in wfTries) {
        val cid = t["catch_id"]
        if (cid == null || cid !in catchIds) {
            return failStep("UNMATCHED_TRY", "workflow-level TRY references undefined catch_id '${jsStr(cid)}'")
        }
    }

    // Topology: no edge may cross the main-flow / catch-network boundary (spec §6.3).
    // ORPHANED_CATCH is accepted at runtime (valid) — no check here.
    for (c in connections) {
        val fromIn = c["from_step_id"] in partition.catchNetworkStepOids
        val toIn = c["to_step_id"] in partition.catchNetworkStepOids
        if (fromIn != toIn) {
            return failStep("CROSS_NETWORK_EDGE", "connection ${jsStr(c["from_step_id"])} → ${jsStr(c["to_step_id"])} crosses the catch-network boundary")
        }
    }
    return null
}
