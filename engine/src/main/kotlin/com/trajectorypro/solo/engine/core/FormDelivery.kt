package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * inbox.ts `substituteFormDocumentParams`: the form a step ships. Replaces `{{Name}}` tokens in
 * text / header blocks with HTML-escaped input values (one pass, exact-name match, unknown tokens
 * stay), fills input-sourced lists, and applies the engine-resolved defaults and placeholders
 * (FormKit spec X.3). Anything malformed comes back unchanged; the result is a deep copy.
 */
object FormDelivery {
    private val TOKEN_RE = Regex("""\{\{([^{}]+)\}\}""")

    fun substitute(doc: JsonElement?, params: Map<String, String?>, sources: JsonObject?): JsonElement? {
        val d = doc as? JsonObject ?: return doc
        val sections = d["sections"] as? JsonArray ?: return doc
        val newSections = sections.map { section ->
            val rows = (section as? JsonObject)?.get("rows") as? JsonArray ?: return@map section
            section.with("rows", JsonArray(rows.map { row ->
                val blocks = (row as? JsonObject)?.get("blocks") as? JsonArray ?: return@map row
                row.with("blocks", JsonArray(blocks.map { block ->
                    if (block is JsonObject) substituteBlock(block, params, sources) else block
                }))
            }))
        }
        return d.with("sections", JsonArray(newSections))
    }

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(LinkedHashMap(this).apply { put(key, value) })

    private fun substituteBlock(block: JsonObject, params: Map<String, String?>, sources: JsonObject?): JsonObject {
        val out = LinkedHashMap(block)
        val id = (block["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id != null && sources != null) {
            ((sources["defaults"] as? JsonObject)?.get(id) as? JsonPrimitive)?.takeIf { it.isString }?.let {
                out["defaultSource"] = JsonObject(linkedMapOf("mode" to JsonPrimitive("static"), "value" to it))
            }
            ((sources["placeholders"] as? JsonObject)?.get(id) as? JsonPrimitive)?.takeIf { it.isString }?.let {
                out["placeholder"] = it
                out.remove("placeholderSource")
            }
        }
        val type = (block["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val source = block["listSource"] as? JsonObject
        val mode = (source?.get("mode") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val name = (source?.get("value") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (mode == "input" && name != null && params.containsKey(name)) {
            listFromParam(params[name])?.let { items ->
                if (type == "textInput") out["listItems"] = items
                else if (type == "checkbox" || type == "radio") out["options"] = items
            }
        }
        if (type != "text" && type != "header") return JsonObject(out)
        val content = (out["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return JsonObject(out)
        // JS String() of the value: a null input renders as the text "null", exactly as the reference.
        out["content"] = JsonPrimitive(TOKEN_RE.replace(content) { m ->
            val n = m.groupValues[1]
            if (params.containsKey(n)) escapeHtml(params[n] ?: "null") else m.value
        })
        return JsonObject(out)
    }

    private fun escapeHtml(v: String): String = v
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /** JS `String(v)` for a JSON primitive (integral numbers lose their ".0"). */
    private fun jsString(p: JsonPrimitive): String {
        if (p.isString) return p.content
        val d = p.content.toDoubleOrNull()
        if (d != null && d.isFinite() && d == Math.floor(d) && Math.abs(d) < 1e21) {
            return if (d == 0.0) "0" else java.math.BigDecimal(d).toBigInteger().toString()
        }
        return p.content
    }

    /** inbox.ts `listFromParam`: the elements of a structured-value / JSON-array parameter, first of each value; null = not a list. */
    private fun listFromParam(raw: String?): JsonArray? {
        if (raw == null) return null
        val parsed = try { Json.parseToJsonElement(raw) } catch (e: Exception) { return null }
        if (parsed !is JsonArray) return null
        val seen = HashSet<String>()
        val items = ArrayList<JsonElement>()
        for (el in parsed) {
            val v: JsonElement? = if (el is JsonObject) el["value"] else el
            if (v == null || v is JsonNull || v !is JsonPrimitive) continue
            val s = jsString(v)
            if (!seen.add(s)) continue
            items.add(JsonObject(linkedMapOf("label" to JsonPrimitive(s), "value" to JsonPrimitive(s))))
        }
        return JsonArray(items)
    }
}

/**
 * The form of the step row [stepRowId] as it is shipped: the step definition's `form_document`
 * (found as [MissionEngine.submit] finds it, child workflows included) with the step's activation
 * snapshot applied. Null when the step has no `form_document`; the document verbatim when the step
 * has no snapshot (a legacy instance).
 */
fun MissionEngine.deliveredForm(instanceId: String, stepRowId: String): JsonElement? {
    val (row, steps) = readInstanceAndSteps(instanceId) ?: return null
    val target = steps.firstOrNull { it.id == stepRowId } ?: return null
    val spec = try { SpecJson.parseElement(row.specJson) } catch (e: Exception) { return null }
    return deliveredFormOf(row, target, spec)
}

/** [deliveredForm] on rows already read: [target]'s form in [spec] (the parsed `row.specJson`) with its snapshot applied. */
internal fun deliveredFormOf(row: InstanceRow, target: StepRow, spec: MasterWorkflowSpecification): JsonElement? {
    val owner = findSpecByOid(spec, target.nodeOid) ?: return null
    val doc = owner.steps.firstOrNull { it.oid == target.stepOid }?.formDocument ?: return null
    val snapshot = (row.engineState["stepSnapshots"] as? JsonObject)?.get(target.stepOid) as? JsonObject ?: return doc
    val inputs = snapshot["inputParameters"] as? JsonObject
    val sources = snapshot["formSources"] as? JsonObject
    if (inputs == null && sources == null) return doc
    val params = LinkedHashMap<String, String?>()
    inputs?.forEach { (k, v) -> params[k] = if (v is JsonNull) null else if (v is JsonPrimitive) v.content else v.toString() }
    return FormDelivery.substitute(doc, params, sources)
}
