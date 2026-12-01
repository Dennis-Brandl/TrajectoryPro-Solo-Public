package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.spec.FormElement
import com.trajectorypro.solo.engine.spec.InputParameter
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.PropertyEntrySpecification
import com.trajectorypro.solo.engine.spec.ValueProperty
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun jobj(vararg p: Pair<String, String>): JsonObject = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })

internal fun groupOf(json: String): List<Pair<String, String>> =
    Json.parseToJsonElement(json).jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject["value"]!!.jsonPrimitive.content }

internal fun input(id: String, default: String, type: String? = null) = InputParameter(id = id, defaultValue = default, valueType = type)

internal fun wfWith(vararg props: Pair<String, List<Pair<String, String>>>) = MasterWorkflowSpecification(
    oid = "wf",
    localId = "WF",
    valuePropertySpecifications = props.map { (n, es) -> ValueProperty(name = n, entries = es.map { PropertyEntrySpecification(it.first, it.second) }) },
)

internal fun el(field: String?, out: String?, type: String = "textInput") = FormElement(type = type, fieldName = field, outputParameter = out)
