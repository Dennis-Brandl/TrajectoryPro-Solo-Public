package com.trajectorypro.solo.library.pkg

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** `version ?: "1.0.0"`, `state ?: "Draft"` with spaces removed ("In Test" becomes `InTest`). */
fun keyOf(root: JsonObject): EntryKey = EntryKey(
    oid = root.str("oid") ?: "",
    version = root.str("version") ?: "1.0.0",
    state = (root.str("state") ?: "Draft").replace(" ", ""),
)

/**
 * The key the engine stores on `InstanceRow.masterOid/masterVersion/masterState` for a run of [spec]:
 * `version ?: "1.0.0"`, `state ?: "Approved"`, state kept verbatim (the engine does not strip spaces).
 * The default state differs from [keyOf] (`Draft`) on purpose: the engine follows the reference engine,
 * where a spec with no state is a runnable `Approved` master, while the library follows Commander,
 * where an unstated entry is a `Draft`. Use this to match a library entry against a run row.
 */
fun runKeyOf(spec: JsonObject): EntryKey = EntryKey(
    oid = spec.str("oid") ?: "",
    version = spec.str("version") ?: "1.0.0",
    state = spec.str("state") ?: "Approved",
)

/** Compact JSON with object keys sorted recursively, so key order never changes the result. */
fun canonicalJson(el: JsonElement): String = StringBuilder().also { writeCanonical(el, it) }.toString()

private fun writeCanonical(el: JsonElement, out: StringBuilder) {
    when (el) {
        is JsonNull -> out.append("null")
        is JsonPrimitive -> out.append(el.toString())
        is JsonArray -> {
            out.append('[')
            el.forEachIndexed { i, e -> if (i > 0) out.append(','); writeCanonical(e, out) }
            out.append(']')
        }
        is JsonObject -> {
            out.append('{')
            el.keys.sorted().forEachIndexed { i, k ->
                if (i > 0) out.append(',')
                out.append(JsonPrimitive(k).toString()).append(':')
                writeCanonical(el.getValue(k), out)
            }
            out.append('}')
        }
    }
}

/** SHA-256 hex of [canonicalJson]. */
fun contentHash(root: JsonObject): String =
    MessageDigest.getInstance("SHA-256").digest(canonicalJson(root).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
