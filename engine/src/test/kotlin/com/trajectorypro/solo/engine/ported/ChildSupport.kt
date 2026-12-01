package com.trajectorypro.solo.engine.ported

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Shared builders for the WORKFLOW PROXY ports (Task 13). A proxy step's child is found by LOCAL_ID,
// so these builders keep local_id and oid independent (the reference tests' `step(localId, oid, ...)`).

/** A step whose local_id ([localId]) and oid ([oid]) differ. */
internal fun stepL(localId: String, oid: String, type: String, extra: String = ""): String =
    """{"local_id":"$localId","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

/** A `children[]` entry (schema-required `parentChildSpecId` / `state` included). */
internal fun childSpec(localId: String, oid: String, steps: List<String>, conns: List<String>, extra: String = ""): String =
    """{"local_id":"$localId","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","parentChildSpecId":null,"state":"Effective"""" +
        (if (extra.isEmpty()) "" else ",$extra") +
        ""","steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}"""

/** The `children` member of a spec (pass as part of `extra`). */
internal fun children(vararg c: String): String = """"children":[${c.joinToString(",")}]"""

/** A plain connection (usable outside the test bases). */
internal fun edge(from: String, to: String, handle: String? = null): String =
    """{"from_step_id":"$from","to_step_id":"$to"${handle?.let { ""","source_handle_id":"$it"""" } ?: ""}}"""

/** `engine_state.childActive` as a plain map. */
internal fun childActiveOf(engineState: JsonObject): Map<String, String> =
    (engineState["childActive"] as? JsonObject ?: JsonObject(emptyMap())).mapValues { (it.value as JsonPrimitive).contentOrNull ?: "" }

/** `engine_state.childProperties[childOid]` as a plain map. */
internal fun childPropsOf(engineState: JsonObject, childOid: String): Map<String, String> =
    ((engineState["childProperties"] as? JsonObject)?.get(childOid) as? JsonObject ?: JsonObject(emptyMap()))
        .mapValues { (it.value as JsonPrimitive).content }
