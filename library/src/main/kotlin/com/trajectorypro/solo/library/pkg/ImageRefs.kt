package com.trajectorypro.solo.library.pkg

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class ImageRef(val filename: String, val imageOid: String?)

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Empty, external, inline-data and authoring-placeholder references carry no packaged bytes. */
fun packagedImageName(v: String?): String? =
    v?.takeIf { it.isNotEmpty() && !it.startsWith("http://") && !it.startsWith("https://") && !it.startsWith("data:") && it != "No image selected" }

private fun JsonArray?.objects(): List<JsonObject> = this?.filterIsInstance<JsonObject>() ?: emptyList()

/**
 * L11: references from the root and every `children[]` (recursively), in walk order: Image UI
 * parameters, form-document image blocks (`src` + `imageOid`), and video `posterUrl`.
 */
fun imageRefs(root: JsonObject): List<ImageRef> {
    val out = ArrayList<ImageRef>()
    fun visit(spec: JsonObject) {
        for (step in (spec["steps"] as? JsonArray).objects()) {
            for (p in (step["ui_parameter_specifications"] as? JsonArray).objects()) {
                if (p.str("type") == "Image") packagedImageName(p.str("value"))?.let { out += ImageRef(it, null) }
            }
            val doc = step["form_document"] as? JsonObject ?: continue
            for (section in (doc["sections"] as? JsonArray).objects())
                for (row in (section["rows"] as? JsonArray).objects())
                    for (block in (row["blocks"] as? JsonArray).objects()) {
                        when (block.str("type")) {
                            "image" -> packagedImageName(block.str("src"))?.let { out += ImageRef(it, block.str("imageOid")) }
                            "video" -> packagedImageName(block.str("posterUrl"))?.let { out += ImageRef(it, null) }
                        }
                    }
        }
        for (c in (spec["children"] as? JsonArray).objects()) visit(c)
    }
    visit(root)
    return out
}
