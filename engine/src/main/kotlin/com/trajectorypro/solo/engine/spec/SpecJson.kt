package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Parses workflow JSON into the spec model. After decoding, every [HasRaw] node in the tree
 * (workflow, steps, connections, children, parameters, properties, resource commands,
 * environments) gets its source JsonObject assigned to `raw`. Config objects
 * (`script_config`, ...) are reachable through their parent's `raw`.
 */
object SpecJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        // Fixtures contain `null` for optional/defaulted fields; decode them as the default.
        coerceInputValues = true
    }

    fun parse(text: String): MasterWorkflowSpecification = parseElement(json.parseToJsonElement(text))

    /**
     * A 4.0 step's `form_layout_config` is read as a derived `form_document` too ([LegacyForms]), and an old export's
     * Acquire/Release on a countable resource as the pool command ([LegacyResourceCommands]).
     */
    fun parseElement(el: JsonElement): MasterWorkflowSpecification {
        val obj = (el as? JsonObject)?.let { LegacyForms.withConvertedForms(LegacyResourceCommands.normalize(it)) } ?: el
        val spec = json.decodeFromJsonElement(MasterWorkflowSpecification.serializer(), obj)
        attachWorkflow(spec, obj as JsonObject)
        return spec
    }

    /** Decodes one environment specification the way the ones inside [parseElement] are decoded (raw JSON attached). */
    fun parseEnvironment(el: JsonElement): EnvironmentSpecification {
        val env = json.decodeFromJsonElement(EnvironmentSpecification.serializer(), el)
        attachEnv(env, el as JsonObject)
        return env
    }

    private fun <T : HasRaw> attachList(list: List<T>?, parent: JsonObject, key: String, then: ((T, JsonObject) -> Unit)? = null) {
        val a = parent[key] as? JsonArray ?: return
        list?.forEachIndexed { i, item ->
            val o = a.getOrNull(i) as? JsonObject ?: return@forEachIndexed
            item.raw = o
            then?.invoke(item, o)
        }
    }

    private fun attachInput(p: InputParameter, o: JsonObject) = attachList(p.entries, o, "entries")
    private fun attachOutput(p: OutputParameter, o: JsonObject) = attachList(p.entries, o, "entries")
    private fun attachProp(p: ValueProperty, o: JsonObject) = attachList(p.entries, o, "entries")

    private fun attachEnv(e: EnvironmentSpecification, o: JsonObject) {
        attachList(e.valuePropertySpecifications, o, "value_property_specifications", ::attachProp)
        attachList(e.actionPropertySpecifications, o, "action_property_specifications", ::attachProp)
        attachList(e.resourcePropertySpecifications, o, "resource_property_specifications")
        attachList(e.actionServerSpecifications, o, "action_server_specifications")
    }

    private fun attachStep(s: MasterWorkflowStep, o: JsonObject) {
        attachList(s.inputParameterSpecifications, o, "input_parameter_specifications", ::attachInput)
        attachList(s.outputParameterSpecifications, o, "output_parameter_specifications", ::attachOutput)
        attachList(s.valuePropertySpecifications, o, "value_property_specifications", ::attachProp)
        attachList(s.resourceCommandSpecifications, o, "resource_command_specifications")
    }

    private fun attachWorkflow(w: MasterWorkflowSpecification, o: JsonObject) {
        w.raw = o
        attachList(w.steps, o, "steps", ::attachStep)
        attachList(w.connections, o, "connections")
        attachList(w.startingParameterSpecifications, o, "starting_parameter_specifications", ::attachInput)
        attachList(w.outputParameterSpecifications, o, "output_parameter_specifications", ::attachOutput)
        attachList(w.valuePropertySpecifications, o, "value_property_specifications", ::attachProp)
        attachList(w.resourceCommandSpecifications, o, "resource_command_specifications")
        attachList(w.resourcePropertySpecifications, o, "resource_property_specifications")
        attachList(w.environmentSpecifications, o, "environment_specifications", ::attachEnv)
        attachChildren(w.children, o)
    }

    private fun attachChild(c: ChildWorkflowExport, o: JsonObject) {
        c.raw = o
        attachList(c.steps, o, "steps", ::attachStep)
        attachList(c.connections, o, "connections")
        attachList(c.startingParameterSpecifications, o, "starting_parameter_specifications", ::attachInput)
        attachList(c.outputParameterSpecifications, o, "output_parameter_specifications", ::attachOutput)
        attachList(c.valuePropertySpecifications, o, "value_property_specifications", ::attachProp)
        attachList(c.resourceCommandSpecifications, o, "resource_command_specifications")
        attachList(c.resourcePropertySpecifications, o, "resource_property_specifications")
        attachList(c.environmentSpecifications, o, "environment_specifications", ::attachEnv)
        attachChildren(c.children, o)
    }

    private fun attachChildren(children: List<ChildWorkflowExport>?, parent: JsonObject) =
        attachList(children, parent, "children", ::attachChild)
}
