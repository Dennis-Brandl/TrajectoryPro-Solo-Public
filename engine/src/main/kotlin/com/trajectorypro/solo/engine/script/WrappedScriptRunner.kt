package com.trajectorypro.solo.engine.script

import com.trajectorypro.solo.engine.js.JsValues
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** What a realm produced for one wrapper evaluation: the wrapper's single string, or a host-level failure message. */
sealed interface EvalOutcome {
    data class Text(val text: String) : EvalOutcome
    data class Failed(val message: String) : EvalOutcome
}

/**
 * Shared [ScriptRunner] logic (D.3): empty-source short-circuits, wrapper data construction, envelope validation,
 * 64 KB caps and result assembly. A concrete runner (GraalJS, Android sandbox) implements only [evaluate].
 */
abstract class WrappedScriptRunner : ScriptRunner {

    /**
     * Run [wrapper] in a fresh sandboxed realm with [data] installed as string globals, under the timeout.
     * Map timeouts/OOM/crashes to [EvalOutcome.Failed] using [ScriptMessages].
     */
    protected abstract fun evaluate(wrapper: String, data: Map<String, String>): EvalOutcome

    private class Envelope(
        val error: String?,
        val output: Map<String, String?>?,
        val done: Boolean?,
        val stateJson: String?,
        val open: Boolean?,
    )

    override fun runOneShot(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
    ): ScriptResult<Map<String, String?>> {
        if (source.isEmpty()) return ScriptResult.Ok(emptyMap())
        val e = when (val r = run(ScriptWrappers.ONE_SHOT, data(inputs, outputSpecIds, source))) {
            is ScriptResult.Failed -> return r
            is ScriptResult.Ok -> r.value
        }
        e.error?.let { return ScriptResult.Failed(it) }
        return ScriptResult.Ok(e.output ?: emptyMap())
    }

    override fun runRepeating(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
        stateJson: String,
    ): ScriptResult<RepeatingRun> {
        if (source.isEmpty()) return ScriptResult.Ok(RepeatingRun(true, stateJson.ifEmpty { "{}" }, emptyMap()))
        val d = data(inputs, outputSpecIds, ScriptWrappers.repeatBody(source))
        d[ScriptWrappers.DATA_STATE_IN] = stateJson
        val e = when (val r = run(ScriptWrappers.REPEATING, d)) {
            is ScriptResult.Failed -> return r
            is ScriptResult.Ok -> r.value
        }
        e.error?.let { return ScriptResult.Failed(it) }
        if (e.stateJson != null && JsValues.utf8Bytes(e.stateJson) > ScriptWrappers.MAX_BYTES) {
            return ScriptResult.Failed(ScriptMessages.STATE_TOO_BIG)
        }
        val out = e.output ?: emptyMap()
        val outJson = JsonObject(out.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }).toString()
        if (JsValues.utf8Bytes(outJson) > ScriptWrappers.MAX_BYTES) {
            return ScriptResult.Failed(ScriptMessages.OUTPUT_TOO_BIG)
        }
        return ScriptResult.Ok(RepeatingRun(e.done == true, e.stateJson, out))
    }

    override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> {
        if (source.isEmpty()) return ScriptResult.Ok(true)
        val e = when (val r = run(ScriptWrappers.GATE, data(inputs, null, source))) {
            is ScriptResult.Failed -> return r
            is ScriptResult.Ok -> r.value
        }
        e.error?.let { return ScriptResult.Failed(it) }
        return ScriptResult.Ok(e.open ?: return ScriptResult.Failed(ScriptMessages.RESULT_UNREADABLE))
    }

    private fun data(
        inputs: LinkedHashMap<String, String>,
        specs: List<String>?,
        body: String,
    ): LinkedHashMap<String, String> {
        val names = inputs.keys.toList()
        return linkedMapOf(
            ScriptWrappers.DATA_NAMES to JsonArray(names.map { JsonPrimitive(it) }).toString(),
            ScriptWrappers.DATA_ARGV to JsonArray(names.map { JsonPrimitive(inputs.getValue(it)) }).toString(),
            ScriptWrappers.DATA_OUT_KEYS to
                (if (specs.isNullOrEmpty()) "null" else JsonArray(specs.map { JsonPrimitive(it) }).toString()),
            ScriptWrappers.DATA_SRC to body,
        )
    }

    private fun run(wrapper: String, data: Map<String, String>): ScriptResult<Envelope> =
        when (val raw = evaluate(wrapper, data)) {
            is EvalOutcome.Failed -> ScriptResult.Failed(raw.message)
            is EvalOutcome.Text -> parseEnvelope(raw.text)?.let { ScriptResult.Ok(it) }
                ?: ScriptResult.Failed(ScriptMessages.RESULT_UNREADABLE)
        }

    private fun parseEnvelope(text: String): Envelope? {
        val parsed = try { Json.parseToJsonElement(text) } catch (_: Exception) { return null }
        val o = parsed as? JsonObject ?: return null
        fun isStr(e: JsonElement) = e is JsonPrimitive && e.isString
        fun isBool(e: JsonElement) = e is JsonPrimitive && !e.isString && e.booleanOrNull != null
        if (o["error"]?.let { !isStr(it) } == true) return null
        if (o["done"]?.let { !isBool(it) } == true) return null
        if (o["open"]?.let { !isBool(it) } == true) return null
        if (o["stateJson"]?.let { it !is JsonNull && !isStr(it) } == true) return null
        var output: Map<String, String?>? = null
        val oe = o["output"]
        if (oe != null) {
            val oo = oe as? JsonObject ?: return null
            val m = LinkedHashMap<String, String?>()
            for ((k, v) in oo) {
                m[k] = when {
                    v is JsonNull -> null
                    isStr(v) -> (v as JsonPrimitive).content
                    else -> return null
                }
            }
            output = m
        }
        return Envelope(
            error = (o["error"] as? JsonPrimitive)?.content,
            output = output,
            done = (o["done"] as? JsonPrimitive)?.booleanOrNull,
            stateJson = (o["stateJson"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content,
            open = (o["open"] as? JsonPrimitive)?.booleanOrNull,
        )
    }
}
