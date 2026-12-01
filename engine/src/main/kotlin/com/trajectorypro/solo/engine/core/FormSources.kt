package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.ParameterDefaultSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** form-sources.ts `sourceOf`: a recognised mode with a string value, else null. */
private fun sourceOf(el: JsonElement?): ParameterDefaultSource? {
    val o = el as? JsonObject ?: return null
    val mode = (o["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (mode != "static" && mode != "property" && mode != "parameter" && mode != "input") return null
    val value = (o["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return ParameterDefaultSource(mode, value)
}

/**
 * form-sources.ts `resolveFormSources` (FormKit spec X.3): a form's property- and input-sourced
 * defaults and every placeholder source, resolved when the step opens, keyed by block id (only
 * non-empty values kept). Static defaults stay with the host. Null when the step has no v2 form or
 * nothing resolved, so a step without such fields keeps its snapshot unchanged.
 */
internal fun resolveFormSources(stepDef: MasterWorkflowStep, props: PropertyStore): JsonObject? {
    val sections = stepDef.formDocument?.get("sections") as? JsonArray ?: return null
    val defaults = LinkedHashMap<String, JsonElement>()
    val placeholders = LinkedHashMap<String, JsonElement>()
    for (section in sections) {
        val rows = (section as? JsonObject)?.get("rows") as? JsonArray ?: continue
        for (row in rows) {
            val blocks = (row as? JsonObject)?.get("blocks") as? JsonArray ?: continue
            for (block in blocks) {
                val b = block as? JsonObject ?: continue
                val id = (b["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                sourceOf(b["defaultSource"])?.takeIf { it.mode != "static" }?.let {
                    val v = props.resolveDefault(it)
                    if (v != "") defaults[id] = JsonPrimitive(v)
                }
                sourceOf(b["placeholderSource"])?.let {
                    val v = props.resolveDefault(it)
                    if (v != "") placeholders[id] = JsonPrimitive(v)
                }
            }
        }
    }
    if (defaults.isEmpty() && placeholders.isEmpty()) return null
    return JsonObject(linkedMapOf("defaults" to JsonObject(defaults), "placeholders" to JsonObject(placeholders)))
}
