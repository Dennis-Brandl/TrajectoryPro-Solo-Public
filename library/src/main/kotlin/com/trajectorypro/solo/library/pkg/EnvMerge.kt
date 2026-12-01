package com.trajectorypro.solo.library.pkg

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private fun JsonObject.oid(): String? = (this["oid"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

/** The `environment_specifications[]` objects of a workflow or environment-library JSON. */
fun environmentSpecs(obj: JsonObject): List<JsonObject> =
    (obj["environment_specifications"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: emptyList()

/**
 * Merges by `oid`; a library entry wins over an inline one. Entries without an `oid` are dropped.
 * [inline] is the root's own list (children's never count); [libraryFiles] are the already-extracted
 * `environment_specifications[]` entries of every library file, in package order.
 */
fun mergeEnvironments(inline: List<JsonObject>, libraryFiles: List<JsonObject>): List<JsonObject> {
    val byOid = LinkedHashMap<String, JsonObject>()
    for (e in inline) e.oid()?.let { byOid[it] = e }
    for (e in libraryFiles) e.oid()?.let { byOid[it] = e }
    return byOid.values.toList()
}
