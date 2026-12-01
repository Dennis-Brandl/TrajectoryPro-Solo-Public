package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.js.JsValues
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.net.URI

// Phases A2 (ACTION PROXY), A2.5 (server URI), A3 (resources) and the warning walks
// (form-input bindings, binding advisories) of validator.ts. Grouped here because they all
// read the environment/resource spec trees rather than the step graph.

/** JS `Number(x)` for the value shapes a JSON document can hold (NaN when not numeric). */
private fun jsNumber(e: JsonElement?): Double = when {
    e == null -> Double.NaN
    e.num() != null -> e.num()!!
    e.str() != null -> e.str()!!.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
    jsStr(e) == "true" -> 1.0
    jsStr(e) == "false" || jsStr(e) == "null" -> 0.0
    else -> Double.NaN
}

/** `!x || x <= 0` from validator.ts (falsy, or numerically non-positive). */
private fun missingOrNonPositive(e: JsonElement?): Boolean = !jsTruthy(e) || jsNumber(e) <= 0

/** Phase A2 (validator.ts:477-528). */
internal fun actionProxyValidation(workflow: JsonObject, steps: List<JsonObject>): ValidationResult? {
    val envActions = HashMap<String, Set<String>>()
    for (env in workflow["environment_specifications"].items()) {
        val envOid = env["oid"].str() ?: continue
        val oids = HashSet<String>()
        for (a in env["included_actions"].items()) {
            // Real CM-ingested packages spell the roster oid `oid`; fixtures use `action_oid`.
            val aOid = (a["action_oid"].orNullish() ?: a["oid"]).str()
            if (aOid != null) oids += aOid
        }
        envActions[envOid] = oids
    }

    for (step in steps) {
        if (step["step_type"].str() != "ACTION PROXY") continue
        val stepOid = step["oid"].orNullish()?.let { jsStr(it) } ?: "<unknown>"
        val config = step["action_proxy_config"]
        if (!jsTruthy(config)) {
            return failure("INVALID_VALIDATION", "ACTION PROXY step $stepOid missing action_proxy_config")
        }
        val envOidEl = config["environment_oid"]
        val actionOidEl = config["action_oid"]
        if (!jsTruthy(envOidEl) || !jsTruthy(actionOidEl)) {
            return failure("INVALID_VALIDATION", "ACTION PROXY step $stepOid action_proxy_config missing required field")
        }
        // Name binding (spec 2026-08-21): a bound NAME is acceptable even when the oid dangles.
        val hasEnvName = config["environment_name"].str()?.isNotEmpty() == true
        val hasActionName = config["action_name"].str()?.isNotEmpty() == true
        val roster = envOidEl.str()?.let { envActions[it] }
        if (roster == null && !hasEnvName) {
            return failure("INVALID_VALIDATION", "ACTION PROXY step $stepOid references unknown environment_oid ${jsStr(envOidEl)}")
        }
        val actionInRoster = roster != null && actionOidEl.str()?.let { it in roster } == true
        if (!actionInRoster && !hasActionName) {
            return failure("INVALID_VALIDATION", "ACTION PROXY step $stepOid action_oid ${jsStr(actionOidEl)} not in environment ${jsStr(envOidEl)}")
        }
    }
    return null
}

/** `new URL(uri)` + http(s) scheme check (lib/server-uri.ts); a shape check only. */
internal fun hasValidServerUriScheme(uri: String): Boolean = try {
    val u = URI(uri.trim())
    (u.scheme.equals("http", true) || u.scheme.equals("https", true)) && !u.host.isNullOrEmpty()
} catch (_: Exception) {
    false
}

/** Phase A2.5 (validator.ts:952-974): SSRF guard — reject non-http(s) action-server URIs. */
internal fun actionServerUriValidation(workflow: JsonObject): ValidationResult? {
    for (env in workflow["environment_specifications"].items()) {
        for (s in env["action_server_specifications"].items()) {
            val uri = s["uri"]
            // A blank URI is allowed: the server is bound per work center in Mission Commander.
            if (uri == null || uri.orNullish() == null || (uri.str()?.trim() == "")) continue
            if (uri.str() == null || !hasValidServerUriScheme(uri.str()!!)) {
                val envName = (env["local_id"].orNullish() ?: env["oid"].orNullish())?.let { jsStr(it) } ?: ""
                val serverName = s["name"].let { if (jsTruthy(it)) jsStr(it) else "(unnamed)" }
                return failure(
                    "INVALID_VALIDATION",
                    "Environment \"$envName\" has an action server \"$serverName\" with an invalid URI \"${jsStr(uri)}\". " +
                        "Fix it in Designer, then re-export and re-load the workflow.",
                )
            }
        }
    }
    return null
}

private val ACQUIRE_RELEASE_TYPES = setOf("binary exclusive use", "binary shared use with pool limits", "named pool")
private val COUNTABLE_TYPES = setOf("countable use with pool limits")
private val SYNC_TYPES = setOf("sync")
private val SYNC_COMMANDS = setOf("Send", "Receive", "Synchronize")

/** Phase A3 (validator.ts:530-701): resource command + resource shape validation over the whole tree. */
internal fun resourceValidation(workflow: JsonObject): ValidationResult? {
    // sourceOid -> (resourceName -> resource_type). An empty inner map records a KNOWN source
    // that owns nothing, distinguishing "unknown source" from "known source missing resource".
    val owned = HashMap<String, MutableMap<String, String>>()

    fun recordOwner(sourceOid: String?, name: String?, type: String?) {
        if (sourceOid == null) return
        val m = owned.getOrPut(sourceOid) { HashMap() }
        if (name != null && type != null && name !in m) m[name] = type
    }

    fun gatherOwners(spec: JsonElement?) {
        if (spec !is JsonObject) return
        val specOid = spec["oid"].str()
        if (specOid != null) recordOwner(specOid, null, null)
        for (r in spec["resource_property_specifications"].items()) {
            if (r["scope"].str() == "environment") continue
            recordOwner(specOid, r["name"].str(), r["resource_type"].str())
        }
        for (env in spec["environment_specifications"].items()) {
            val envOid = env["oid"].str()
            if (envOid != null) recordOwner(envOid, null, null)
            for (r in env["resource_property_specifications"].items()) {
                recordOwner(envOid, r["name"].str(), r["resource_type"].str())
            }
        }
        for (c in spec["children"].items()) gatherOwners(c)
    }
    gatherOwners(workflow)

    fun validateSpecSteps(spec: JsonElement): ValidationResult? {
        val specOidEl = spec["oid"].orNullish()
        for (step in spec["steps"].items()) {
            val cmds = step["resource_command_specifications"].items()
            if (cmds.isEmpty()) continue
            var syncCount = 0
            val stepLabel = (step["local_id"].orNullish() ?: step["oid"].orNullish())?.let { jsStr(it) } ?: "<unknown>"

            for (cmd in cmds) {
                val commandType = cmd["command_type"]
                val ct = jsStr(commandType)
                val resourceName = cmd["resource_name"]
                val sourceOid: JsonElement? = cmd["resource_source_oid"].orNullish() ?: specOidEl

                val ownedBySource = sourceOid.str()?.let { owned[it] }
                val resType = resourceName.str()?.let { ownedBySource?.get(it) }

                if (resType.isNullOrEmpty()) {
                    if (ownedBySource == null) {
                        return failure(
                            "INVALID_RESOURCE_COMMAND",
                            "Step \"$stepLabel\" command \"$ct\": resource_source_oid \"${sourceOid?.let { jsStr(it) } ?: "(none)"}\" does not match any workflow or environment in this package",
                        )
                    }
                    return failure("INVALID_RESOURCE_COMMAND", "Resource command references unknown resource: \"${jsStr(resourceName)}\"")
                }

                val c = commandType.str()
                if (c == "Acquire" || c == "Release") {
                    if (resType !in ACQUIRE_RELEASE_TYPES) {
                        return failure("INVALID_RESOURCE_COMMAND", "$ct not compatible with resource type \"$resType\"")
                    }
                } else if (c == "Acquire Pool Amount" || c == "Release Pool Amount") {
                    if (resType !in COUNTABLE_TYPES) {
                        return failure("INVALID_RESOURCE_COMMAND", "$ct not compatible with resource type \"$resType\"")
                    }
                    // A count read from a property when the command runs replaces the literal amount.
                    if (cmd.has("amount_property")) {
                        val ap = cmd["amount_property"].str()
                        if (ap == null || ap.trim().isEmpty()) {
                            return failure("INVALID_RESOURCE_COMMAND", "$ct amount_property must be a non-empty property key")
                        }
                        continue
                    }
                    if (missingOrNonPositive(cmd["amount"])) {
                        return failure("INVALID_RESOURCE_COMMAND", "$ct requires amount > 0")
                    }
                } else if (c in SYNC_COMMANDS) {
                    if (resType !in SYNC_TYPES) {
                        return failure("INVALID_RESOURCE_COMMAND", "$ct not compatible with resource type \"$resType\"")
                    }
                    syncCount++
                    if (c == "Synchronize") {
                        // Spec 2026-11-27: the partner count (omitted = 2), or the key it is read from.
                        if (cmd.has("partners_property")) {
                            val pp = cmd["partners_property"].str()
                            if (pp == null || JsValues.trim(pp).isEmpty()) {
                                return failure("INVALID_RESOURCE_COMMAND", "Synchronize partners_property must be a non-empty property key")
                            }
                        } else if (cmd.has("partners")) {
                            val p = cmd["partners"].num()
                            if (p == null || p != Math.floor(p) || Math.abs(p) > 9_007_199_254_740_991.0 || p < 2) {
                                return failure("INVALID_RESOURCE_COMMAND", "Synchronize partners must be a whole number of at least 2")
                            }
                        }
                    }
                }
            }

            if (syncCount > 1) {
                return failure("INVALID_RESOURCE_COMMAND", "Step \"${jsStr(step["oid"])}\" has $syncCount sync commands (max 1)")
            }
        }
        for (c in spec["children"].items()) validateSpecSteps(c)?.let { return it }
        return null
    }
    validateSpecSteps(workflow)?.let { return it }

    fun validateShape(spec: JsonElement): ValidationResult? {
        for (rspec in spec["resource_property_specifications"].items()) {
            val rt = rspec["resource_type"].str()
            if (rt == "named pool") {
                val names = rspec["names"]
                if (!jsTruthy(names) || (names is kotlinx.serialization.json.JsonArray && names.isEmpty())) {
                    return failure("INVALID_RESOURCE_SPEC", "Named pool \"${jsStr(rspec["name"])}\" must have a non-empty names array")
                }
            }
            if (rt == "binary shared use with pool limits" || rt == "countable use with pool limits") {
                if (missingOrNonPositive(rspec["use_limit"])) {
                    return failure("INVALID_RESOURCE_SPEC", "Resource \"${jsStr(rspec["name"])}\" requires use_limit > 0")
                }
            }
        }
        for (c in spec["children"].items()) validateShape(c)?.let { return it }
        return null
    }
    return validateShape(workflow)
}

// ---------------------------------------------------------------------------------------------
// Warnings (non-fatal). Solo raises no UNBOUND_FORM_INPUT (the reference's validator.ts:737-816): whether a form
// input is bound to an output parameter is the author's decision (user ruling 2026-11-23; CONFORMANCE.md).
// ---------------------------------------------------------------------------------------------

private fun stepLabelOf(step: JsonElement): String =
    (step["local_id"].orNullish() ?: step["oid"].orNullish())?.let { jsStr(it) } ?: "<unknown>"

/** Phase A4 (validator.ts:817-840): ESIGNATURE_MULTIPLE_BLOCKS over root and children. */
internal fun formInputBindingWarnings(workflow: JsonObject): List<ValidationIssue> {
    val warnings = ArrayList<ValidationIssue>()

    fun formDocBlocks(step: JsonElement): List<JsonElement> =
        step["form_document"]["sections"].items().flatMap { sec ->
            sec["rows"].items().flatMap { row -> row["blocks"].items() }
        }

    fun checkSpec(spec: JsonElement) {
        for (step in spec["steps"].items()) {
            val label = stepLabelOf(step)
            val oid = step["oid"].orNullish()?.let { jsStr(it) }
            val blocks = formDocBlocks(step)
            val sigCount = blocks.count { it["type"].str() == "esignature" }
            if (sigCount > 1) {
                warnings += ValidationIssue(
                    "ESIGNATURE_MULTIPLE_BLOCKS",
                    "Step \"$label\" form_document holds $sigCount e-signature blocks — only the first in document order is signed; remove the others.",
                    oid,
                )
            }
        }
        for (c in spec["children"].items()) checkSpec(c)
    }
    checkSpec(workflow)
    return warnings
}

/** Phase A4.5 (validator.ts:413-475): binding-resolution advisories, ROOT steps only. */
internal fun bindingWarnings(workflow: JsonObject, steps: List<JsonObject>): List<ValidationIssue> {
    val warnings = ArrayList<ValidationIssue>()
    val envSpecs = workflow["environment_specifications"].items()
    val knownEnvOids = envSpecs.mapNotNull { it["oid"].str() }.toSet()
    val knownEnvNames = envSpecs.mapNotNull { it["local_id"].str() }.toSet()

    for (step in steps) {
        val isGate = normalizeStepType(step["step_type"]) == "GATE"
        val label = stepLabelOf(step)
        val oid = step["oid"].orNullish()?.let { jsStr(it) }
        val stepLevel = step["action_property_bindings"].items()
        if (isGate && stepLevel.isNotEmpty()) {
            warnings += ValidationIssue(
                "INPUT_BINDING_ON_GATE_IGNORED",
                "Step \"$label\" is a GATE but carries step-level action_property_bindings — a GATE reads only " +
                    "gate_config.action_property_bindings; the step-level entries are ignored.",
                oid,
            )
        }
        val bindings = if (isGate) step["gate_config"]["action_property_bindings"].items() else stepLevel
        if (bindings.isEmpty()) continue
        val prefix = if (isGate) "GATE_BINDING" else "INPUT_BINDING"
        val kind = if (isGate) "GATE binding" else "input binding"
        val consequence = if (isGate) "this gate's evaluation will fail at runtime unless a TRY handles it."
        else "this step's input acquisition will fail at runtime unless a TRY handles it."
        val inputIds = step["input_parameter_specifications"].items().mapNotNull { it["id"].str() }.toSet()

        for (b in bindings) {
            val parameterId = b["parameter_id"]
            val envOid = b["environment_oid"]
            val envName = b["environment_name"]
            if (jsTruthy(envOid) || jsTruthy(envName)) {
                val resolved = (jsTruthy(envOid) && envOid.str() in knownEnvOids) ||
                    (jsTruthy(envName) && envName.str() in knownEnvNames)
                if (!resolved) {
                    warnings += ValidationIssue(
                        "${prefix}_UNKNOWN_ENVIRONMENT",
                        "Step \"$label\" $kind for parameter \"${parameterId.orNullish()?.let { jsStr(it) } ?: "<unknown>"}\" references an environment " +
                            "that resolves by neither oid ('${envOid.orNullish()?.let { jsStr(it) } ?: ""}') nor name ('${envName.orNullish()?.let { jsStr(it) } ?: ""}') against this spec's " +
                            "environment_specifications — $consequence",
                        oid,
                    )
                }
            }
            if (jsTruthy(parameterId) && parameterId.str() !in inputIds) {
                warnings += ValidationIssue(
                    "${prefix}_UNKNOWN_PARAMETER",
                    "Step \"$label\" $kind parameter_id \"${jsStr(parameterId)}\" matches no " +
                        "input_parameter_specifications id on this step — $consequence",
                    oid,
                )
            }
        }
    }
    return warnings
}
