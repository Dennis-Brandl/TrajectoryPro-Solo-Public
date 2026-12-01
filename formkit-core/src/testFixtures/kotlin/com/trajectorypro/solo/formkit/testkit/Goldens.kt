package com.trajectorypro.solo.formkit.testkit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One reference-code golden: the case name, its input and the reference output. */
data class GoldenCase(val case: String, val input: JsonElement, val output: JsonElement)

/** Reference goldens written by `tools/gen-formkit-goldens.sh` to `formkit/goldens/<name>.json`. */
object Goldens {
    /** The cases of `formkit/goldens/<name>.json`, in file order. */
    fun load(name: String): List<GoldenCase> {
        val arr = Resources.json("formkit/goldens/$name.json") as JsonArray
        return arr.map {
            val o = it as JsonObject
            GoldenCase(
                case = (o.getValue("case") as JsonPrimitive).content,
                input = o.getValue("input"),
                output = o.getValue("output"),
            )
        }
    }
}
