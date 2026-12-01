package com.trajectorypro.solo.engine.validation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One JSON-Schema failure, shaped like an ajv `ErrorObject` (only the fields the validator reads). */
internal data class SchemaError(
    val instancePath: String,
    val keyword: String,
    val message: String,
    val missingProperty: String? = null,
)

/**
 * Minimal JSON-Schema evaluator over the vendored `workflow-schema.json` (phase B of the
 * validator, validator.ts:869-950). It supports exactly the keywords that schema uses and
 * reproduces ajv's `allErrors` emission ORDER, because the validator reports the first error
 * that matches a keyword mapping: `$ref`, then `type`, then untyped keywords (const, enum,
 * oneOf, allOf), then number (minimum/maximum), string (minLength), array (items) and
 * object (required, properties) keywords, each only when the data has that type.
 */
internal object SchemaCheck {
    private val FORM_ELEMENT_DEFS = listOf(
        "FormElementButton", "FormElementText", "FormElementHeader",
        "FormElementTextInput", "FormElementTextarea", "FormElementImage",
        "FormElementVideo", "FormElementCheckbox", "FormElementRadio",
        "FormElementDivider", "FormElementTimer",
    )

    private val schema: JsonObject by lazy {
        val text = SchemaCheck::class.java.classLoader.getResourceAsStream("workflow-schema.json")!!
            .readBytes().toString(Charsets.UTF_8)
        val raw = Json.parseToJsonElement(text) as JsonObject
        relaxFormElementRequired(JsonObject(raw - "\$schema"))
    }

    /** validator.ts `relaxFormElementRequired`: keep only `["type"]` required on the type-bearing allOf part. */
    private fun relaxFormElementRequired(root: JsonObject): JsonObject {
        val defs = root["\$defs"] as? JsonObject ?: return root
        val newDefs = defs.toMutableMap()
        for (name in FORM_ELEMENT_DEFS) {
            val def = defs[name] as? JsonObject ?: continue
            val allOf = def["allOf"] as? JsonArray ?: continue
            val parts = allOf.map { part ->
                val p = part as? JsonObject
                val props = p?.get("properties") as? JsonObject
                if (p != null && props != null && props.containsKey("type")) {
                    JsonObject(p + ("required" to JsonArray(listOf(JsonPrimitive("type")))))
                } else part
            }
            newDefs[name] = JsonObject(def + ("allOf" to JsonArray(parts)))
        }
        return JsonObject(root + ("\$defs" to JsonObject(newDefs)))
    }

    fun errors(doc: JsonElement): List<SchemaError> {
        val out = ArrayList<SchemaError>()
        eval(schema, doc, "", out)
        return out
    }

    private fun resolve(ref: String): JsonObject {
        require(ref.startsWith("#/")) { "unsupported \$ref $ref" }
        var cur: JsonElement = schema
        for (seg in ref.substring(2).split("/")) cur = (cur as JsonObject)[seg]!!
        return cur as JsonObject
    }

    private fun typeMatches(type: String, d: JsonElement): Boolean = when (type) {
        "object" -> d is JsonObject
        "array" -> d is JsonArray
        "string" -> d is JsonPrimitive && d.isString
        "number" -> d.num() != null
        "integer" -> d.num()?.let { it == Math.rint(it) } == true
        "boolean" -> d is JsonPrimitive && !d.isString && (d.content == "true" || d.content == "false")
        "null" -> d is JsonNull
        else -> true
    }

    private fun eval(s: JsonObject, d: JsonElement, path: String, out: MutableList<SchemaError>) {
        (s["\$ref"] as? JsonPrimitive)?.let { eval(resolve(it.content), d, path, out) }

        val type = s["type"]
        if (type != null) {
            val types = if (type is JsonArray) type.map { (it as JsonPrimitive).content } else listOf((type as JsonPrimitive).content)
            if (types.none { typeMatches(it, d) }) {
                out += SchemaError(path, "type", "must be ${types.joinToString(",")}")
            }
        }

        // untyped keywords
        s["const"]?.let { if (it != d) out += SchemaError(path, "const", "must be equal to constant") }
        (s["enum"] as? JsonArray)?.let {
            if (d !in it) out += SchemaError(path, "enum", "must be equal to one of the allowed values")
        }
        (s["oneOf"] as? JsonArray)?.let { branches ->
            val collected = ArrayList<SchemaError>()
            var passing = 0
            for (b in branches) {
                val scratch = ArrayList<SchemaError>()
                eval(b as JsonObject, d, path, scratch)
                if (scratch.isEmpty()) passing++ else collected += scratch
            }
            if (passing != 1) {
                out += collected
                out += SchemaError(path, "oneOf", "must match exactly one schema in oneOf")
            }
        }
        (s["allOf"] as? JsonArray)?.forEach { eval(it as JsonObject, d, path, out) }

        // number
        d.num()?.let { n ->
            (s["minimum"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.let {
                if (n < it) out += SchemaError(path, "minimum", "must be >= ${formatJsNumber(it)}")
            }
            (s["maximum"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.let {
                if (n > it) out += SchemaError(path, "maximum", "must be <= ${formatJsNumber(it)}")
            }
        }
        // string
        d.str()?.let { str ->
            (s["minLength"] as? JsonPrimitive)?.content?.toIntOrNull()?.let {
                if (str.codePointCount(0, str.length) < it) {
                    out += SchemaError(path, "minLength", "must NOT have fewer than $it characters")
                }
            }
        }
        // array
        if (d is JsonArray) {
            (s["items"] as? JsonObject)?.let { itemSchema ->
                d.forEachIndexed { i, item -> eval(itemSchema, item, "$path/$i", out) }
            }
        }
        // object
        if (d is JsonObject) {
            (s["required"] as? JsonArray)?.forEach { r ->
                val name = (r as JsonPrimitive).content
                if (!d.containsKey(name)) {
                    out += SchemaError(path, "required", "must have required property '$name'", name)
                }
            }
            (s["properties"] as? JsonObject)?.forEach { (key, sub) ->
                val v = d[key] ?: return@forEach
                eval(sub as JsonObject, v, "$path/${key.replace("~", "~0").replace("/", "~1")}", out)
            }
        }
    }
}
