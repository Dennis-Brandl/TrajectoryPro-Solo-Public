package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.spec.LegacyResourceCommands
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Port of `MissionEngine/src/spec/validator.ts` (engine spec A.8). Takes the RAW workflow JSON
 * because the structural rules inspect key presence and value types. Only the first fatal
 * error is reported; warnings are returned on a valid result.
 *
 * Phase order (A.8.2): 0 pre-structural, A semantic graph, A1.5 TRY/CATCH (TryCatchRules.kt),
 * A1.6 GATE and A1.7 SCRIPT (GateScriptRules.kt), A2 ACTION PROXY, A2.5 server URI, A3 resources
 * (ResourceRules.kt), warnings computed, B JSON Schema (SchemaCheck.kt).
 *
 * Deviation from the reference's behaviour on a non-object root: the reference throws a
 * TypeError for `null` and reports "Missing steps array" for other non-objects; here every
 * non-object root yields the structural result `MISSING_REQUIRED_FIELD` / "Missing steps array".
 */
object Validator {
    fun validate(workflow: JsonElement): ValidationResult {
        // A pre-2026-08-10 Designer export's Acquire/Release on a countable resource is read as the pool command.
        val root = (workflow as? JsonObject)?.let(LegacyResourceCommands::normalize) ?: return missing("Missing steps array")

        // Phase 0
        val (steps, connections, pre) = preStructuralChecks(root)
        if (pre != null) return pre
        steps!!; connections!!

        semanticValidation(steps, connections)?.let { return it }
        tryCatchValidation(root, steps, connections)?.let { return it }
        gateValidation(steps, connections)?.let { return it }
        scriptValidation(steps)?.let { return it }
        actionProxyValidation(root, steps)?.let { return it }
        actionServerUriValidation(root)?.let { return it }
        resourceValidation(root)?.let { return it }

        // Non-fatal: ride along on a successful result. (Solo raises no UNBOUND_FORM_INPUT: see ResourceRules.kt.)
        val formInputWarnings = formInputBindingWarnings(root)
        val bindingAdvisories = bindingWarnings(root, steps)

        structuralValidation(root)?.let { return it }

        return ValidationResult(valid = true, warnings = formInputWarnings + bindingAdvisories)
    }

    private fun missing(message: String) = failure("MISSING_REQUIRED_FIELD", message)

    private data class Pre(val steps: List<JsonObject>?, val connections: List<JsonObject>?, val error: ValidationResult?)

    // validator.ts:38-78. After this phase every step and connection is a JsonObject (arrays and
    // primitives are rejected here, since an array lacks every required key).
    private fun preStructuralChecks(workflow: JsonObject): Pre {
        val steps = workflow["steps"] as? JsonArray ?: return Pre(null, null, missing("Missing steps array"))
        val connections = workflow["connections"] as? JsonArray ?: return Pre(null, null, missing("Missing connections array"))

        for (step in steps) {
            if (step !is JsonObject && step !is JsonArray) return Pre(null, null, missing("Invalid step entry"))
            if (step is JsonPrimitive) return Pre(null, null, missing("Invalid step entry"))
            for (field in listOf("local_id", "oid", "version", "last_modified_date")) {
                if (!step.has(field)) return Pre(null, null, missing("Step missing required field: $field"))
            }
            if (!step.has("step_type")) return Pre(null, null, missing("Step missing required field: step_type"))
        }
        for (conn in connections) {
            if (conn !is JsonObject && conn !is JsonArray) return Pre(null, null, missing("Invalid connection entry"))
            if (!conn.has("from_step_id")) return Pre(null, null, missing("Connection missing from_step_id"))
            if (!conn.has("to_step_id")) return Pre(null, null, missing("Connection missing to_step_id"))
        }
        return Pre(steps.map { it as JsonObject }, connections.map { it as JsonObject }, null)
    }

    // validator.ts:81-201 — graph-level analysis.
    private fun semanticValidation(steps: List<JsonObject>, connections: List<JsonObject>): ValidationResult? {
        val oids = HashSet<JsonElement?>()
        for (step in steps) {
            if (!oids.add(step["oid"])) {
                return failure("DUPLICATE_STEP_OID", "Duplicate step OID: ${jsStr(step["oid"])}")
            }
        }

        var startCount = 0
        var endCount = 0
        for (step in steps) {
            when (normalizeStepType(step["step_type"])) {
                "START" -> startCount++
                "END" -> endCount++
            }
        }
        if (startCount == 0) return failure("NO_START_STEP", "No START step found")
        if (startCount > 1) return failure("MULTIPLE_START_STEPS", "Multiple START steps found")
        if (endCount == 0) return failure("NO_END_STEP", "No END step found")

        for (conn in connections) {
            val from = conn["from_step_id"]
            val to = conn["to_step_id"]
            if (from !in oids) return failure("DANGLING_CONNECTION", "Connection references non-existent step: ${jsStr(from)}")
            if (to !in oids) return failure("DANGLING_CONNECTION", "Connection references non-existent step: ${jsStr(to)}")
        }

        for (conn in connections) {
            if (conn["from_step_id"] == conn["to_step_id"]) {
                return failure("SELF_REFERENCING_CONNECTION", "Self-referencing connection on step: ${jsStr(conn["from_step_id"])}")
            }
        }

        // Orphaned steps: not reachable from START by BFS. Catch networks are intentional islands.
        val startOid = steps.first { normalizeStepType(it["step_type"]) == "START" }["oid"]
        val reachable = HashSet<JsonElement?>()
        val queue = ArrayDeque<JsonElement?>()
        queue.add(startOid)
        reachable.add(startOid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (conn in connections) {
                if (conn["from_step_id"] == current && reachable.add(conn["to_step_id"])) queue.add(conn["to_step_id"])
            }
        }
        val partition = partitionCatchNetworks(steps, connections)
        for (step in steps) {
            val oid = step["oid"]
            if (oid in partition.catchNetworkStepOids) continue
            if (oid !in reachable) {
                return failure("ORPHANED_STEP", "Step ${jsStr(oid)} is not reachable from START")
            }
        }

        for (step in steps) {
            if (normalizeStepType(step["step_type"]) == "PARALLEL" && !hasMatchingWaitAll(step["oid"], steps, connections)) {
                return failure("UNMATCHED_PARALLEL", "PARALLEL step ${jsStr(step["oid"])} has no matching WAIT ALL")
            }
        }
        return null
    }

    private fun hasMatchingWaitAll(parallelOid: JsonElement?, steps: List<JsonObject>, connections: List<JsonObject>): Boolean {
        val typeByOid = HashMap<JsonElement?, String>()
        for (s in steps) typeByOid[s["oid"]] = normalizeStepType(s["step_type"])

        val visited = HashSet<JsonElement?>()
        val queue = ArrayDeque<JsonElement?>()
        for (conn in connections) if (conn["from_step_id"] == parallelOid) queue.add(conn["to_step_id"])

        while (queue.isNotEmpty()) {
            val oid = queue.removeFirst()
            if (!visited.add(oid)) continue
            val type = typeByOid[oid]
            if (type == "WAIT ALL") return true
            if (type == "END") continue
            for (conn in connections) if (conn["from_step_id"] == oid) queue.add(conn["to_step_id"])
        }
        return false
    }

    // validator.ts:917-950 — JSON Schema (phase B). SELECT_1 is normalised to "SELECT 1" first.
    private fun structuralValidation(workflow: JsonObject): ValidationResult? {
        val steps = workflow["steps"]
        val normalized = if (steps is JsonArray) {
            JsonObject(
                workflow + ("steps" to JsonArray(
                    steps.map { s ->
                        if (s is JsonObject && s["step_type"].str() == "SELECT_1") {
                            JsonObject(s + ("step_type" to JsonPrimitive("SELECT 1")))
                        } else s
                    },
                )),
            )
        } else workflow

        val errors = SchemaCheck.errors(normalized)
        if (errors.isEmpty()) return null

        for (err in errors) {
            val path = err.instancePath
            if (err.keyword == "oneOf" && path.contains("elements")) {
                return failure("INVALID_FORM_ELEMENT_TYPE", "Invalid form element at $path")
            }
            if (err.keyword == "enum" && path.contains("step_type")) {
                return failure("INVALID_STEP_TYPE", "Invalid step type at $path")
            }
            if (err.keyword == "required") {
                return failure("MISSING_REQUIRED_FIELD", "Missing required field: ${err.missingProperty} at $path")
            }
        }

        val hasOneOfFail = errors.any { it.keyword == "oneOf" }
        val hasConstFails = errors.any { it.keyword == "const" && it.instancePath.contains("/type") }
        if (hasOneOfFail && hasConstFails) {
            return failure("INVALID_FORM_ELEMENT_TYPE", "Invalid form element type")
        }
        return failure("MISSING_REQUIRED_FIELD", errors.firstOrNull()?.message ?: "Validation failed")
    }
}
