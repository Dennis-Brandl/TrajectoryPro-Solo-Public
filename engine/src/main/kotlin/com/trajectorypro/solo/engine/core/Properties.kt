package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.FormElement
import com.trajectorypro.solo.engine.spec.InputParameter
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.OutputParameter
import com.trajectorypro.solo.engine.spec.ParameterDefaultSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One work-center-shared value row (`wc-value-properties` `SharedValueRow`). */
data class SharedValueRow(val propertyName: String, val entryName: String, val value: String)

/** One pending shared write, as drained by [SharedPropertyTier.takeDirty]. */
data class SharedDirtyEntry(val propertyName: String, val entryName: String, val value: String)

/**
 * Port of `core/shared-properties.ts` `SharedPropertyTier` (spec C.6.2): the work-center-shared
 * value tier, shared BY REFERENCE across a root context and its child views. The v1 app has no
 * work center so nothing attaches one, but the semantics are kept and tested.
 *
 * Deviation: [takeDirty] sorts ordinally by (propertyName, entryName); the reference uses
 * `localeCompare`. Identical for ASCII names of one case; the sort exists only for lock ordering
 * against a database, which Solo does not have.
 */
class SharedPropertyTier private constructor() {
    private val values = LinkedHashMap<String, String>()
    private val dirty = LinkedHashSet<String>()

    /** Exact-pair membership: write routing keys on this, not on the property name alone. */
    fun has(dotKey: String): Boolean = dotKey in values
    fun get(dotKey: String): String? = values[dotKey]

    /** Mutates in place and marks the entry for flush; every store sharing this tier sees it. */
    fun set(dotKey: String, value: String) {
        values[dotKey] = value
        dirty.add(dotKey)
    }

    /** All entries of one property for the group merge; `Description` excluded. */
    fun entriesUnder(propertyName: String): List<Pair<String, String>> {
        val prefix = "$propertyName."
        val out = ArrayList<Pair<String, String>>()
        for ((k, v) in values) {
            if (!k.startsWith(prefix)) continue
            val name = k.substring(prefix.length)
            if (JsValues.lowerRoot(name) == "description") continue
            out.add(name to v)
        }
        return out
    }

    /** Every entry (including Description), for the history merge. */
    fun allEntries(): List<Pair<String, String>> = values.map { it.key to it.value }

    /** Drains pending writes, sorted by (propertyName, entryName). */
    fun takeDirty(): List<SharedDirtyEntry> {
        val out = ArrayList<SharedDirtyEntry>()
        for (dotKey in dirty) {
            val at = dotKey.indexOf('.')
            if (at <= 0 || at == dotKey.length - 1) continue
            out.add(SharedDirtyEntry(dotKey.substring(0, at), dotKey.substring(at + 1), values[dotKey] ?: ""))
        }
        dirty.clear()
        out.sortWith(compareBy({ it.propertyName }, { it.entryName }))
        return out
    }

    companion object {
        fun fromRows(rows: List<SharedValueRow>): SharedPropertyTier {
            val t = SharedPropertyTier()
            for (r in rows) t.values["${r.propertyName}.${r.entryName}"] = r.value
            return t
        }
    }
}

/**
 * Port of `core/properties.ts` `PropertyStore` (spec C.6.1-C.6.5): the local tier plus the optional
 * work-center-shared tier. All values are strings. Iteration order is insertion order within one
 * transaction; after a reload it is the jsonb order the store wrote (C.11.4), because the
 * [JsonObject] constructor reads the reordered column.
 *
 * Parameter resolution lives in [Parameters]; this class owns the state and delegates.
 */
class PropertyStore private constructor(private val store: LinkedHashMap<String, String>) : PropertyView {
    constructor() : this(LinkedHashMap())

    /** Hydrate from a persisted flat object (reference `fromJSON`); parameters start empty. */
    constructor(initial: JsonObject) : this(
        LinkedHashMap<String, String>().also { m -> initial.forEach { (k, v) -> m[k] = JsValues.stringOf(v) } },
    )

    private val startingParameters = LinkedHashMap<String, String>()

    /** `null` value = JavaScript `undefined` (an input spec without `default_value`). */
    private var inputParameters = LinkedHashMap<String, String?>()

    private var shared: SharedPropertyTier? = null

    /**
     * Property names the OWNING spec declares itself. A write to one stays LOCAL. Bound from the
     * spec at context construction ([bindDeclaredNames]), not only at initialization, because
     * every later transition rebuilds the store from JSON.
     */
    private val declaredLocally = HashSet<String>()

    fun attachShared(tier: SharedPropertyTier?) { shared = tier }
    fun sharedTier(): SharedPropertyTier? = shared

    fun bindDeclaredNames(workflow: MasterWorkflowSpecification) {
        workflow.valuePropertySpecifications?.forEach { declaredLocally.add(it.name) }
    }

    /** properties.ts `initializeFromWorkflow`: seed `<name>.<entry>` from value properties. */
    fun initializeFromWorkflow(workflow: MasterWorkflowSpecification) {
        val specs = workflow.valuePropertySpecifications ?: return
        for (prop in specs) {
            declaredLocally.add(prop.name)
            for (entry in prop.entries) store["${prop.name}.${entry.name}"] = entry.value
        }
    }

    /** properties.ts `initializeFromSetup` (conformance `setup.initial_properties`, child seeding). */
    fun initializeFromSetup(initialProperties: Map<String, String>) {
        for ((k, v) in initialProperties) store[k] = v
    }

    /** properties.ts `initializeStartingParameters` (C.6.3); see [Parameters.startingParams]. */
    fun initializeStartingParameters(specs: List<InputParameter>?, values: Map<String, String>?) {
        val resolved = Parameters.startingParams(specs, values, ::resolvePropertyKey) { k, v -> store[k] = v }
        startingParameters.putAll(resolved)
    }

    /** properties.ts `resolveInputParameters` (C.6.4); see [Parameters.resolveInputParameters]. */
    fun resolveInputParameters(specs: List<InputParameter>?) {
        inputParameters = Parameters.resolveInputParameters(specs, ::resolvePropertyKey)
    }

    /** Reference `resolveKey`: exact local, exact shared, else group merge (Description excluded), else "". */
    fun resolveKey(key: String): String? = resolvePropertyKey(key)

    private fun resolvePropertyKey(key: String): String {
        store[key]?.let { return it }
        shared?.get(key)?.let { return it }
        // Group prefix: merge both tiers, LOCAL WINNING per entry.
        val merged = LinkedHashMap<String, String>()
        shared?.entriesUnder(key)?.forEach { (n, v) -> merged[n] = v }
        val prefix = "$key."
        for ((k, v) in store) {
            if (!k.startsWith(prefix)) continue
            val name = k.substring(prefix.length)
            if (JsValues.lowerRoot(name) == "description") continue
            merged[name] = v
        }
        if (merged.isNotEmpty()) {
            return JsValues.stringOf(
                JsonArray(
                    merged.map { (n, v) ->
                        JsonObject(linkedMapOf("name" to JsonPrimitive(n), "value" to JsonPrimitive(v)))
                    },
                ),
            )
        }
        return ""
    }

    override fun get(key: String): String? = store[key] ?: shared?.get(key)

    /**
     * Tier-routing write (C.6.2). A key is either local or shared, never both: it goes shared only
     * if the owning spec does not declare the property, there is no local entry, and the tier holds
     * that exact `Prop.Entry` pair.
     */
    fun set(dotKey: String, value: String) {
        val split = dotKey.indexOf('.')
        val propertyName = if (split > 0) dotKey.substring(0, split) else dotKey
        val tier = shared
        if (tier != null && propertyName !in declaredLocally && dotKey !in store && tier.has(dotKey)) {
            tier.set(dotKey, value)
            return
        }
        store[dotKey] = value
    }

    /**
     * Sync-receive write: set the bare target, and if [data] is a JSON `[{name,value},...]` array
     * also explode entries into dotted children (each through [set]).
     */
    fun setSyncTarget(target: String, data: String) {
        set(target, data)
        val entries = parseGroupEntries(data) ?: return
        for ((name, value) in entries) set("$target.$name", value)
    }

    /** properties.ts `resolveDefault`. */
    fun resolveDefault(source: ParameterDefaultSource?): String {
        if (source == null) return ""
        return when (source.mode) {
            "static" -> source.value
            "property", "parameter" -> get(source.value) ?: ""
            "input" -> inputParameters[source.value] ?: startingParameters[source.value] ?: ""
            else -> ""
        }
    }

    /** properties.ts `captureFormOutputs` (C.6.5); see [Parameters.applyOutputs]. */
    fun captureFormOutputs(elements: List<FormElement>, formValues: Map<String, JsonElement>, outputSpecs: List<OutputParameter>?) =
        Parameters.applyOutputs(elements, formValues, outputSpecs, ::set)

    /** Resolved inputs, then starting parameters not shadowed by an input. Null = undefined. */
    fun getInputParameters(): LinkedHashMap<String, String?> {
        val result = LinkedHashMap<String, String?>(inputParameters)
        for ((k, v) in startingParameters) if (k !in result) result[k] = v
        return result
    }

    /** LOCAL tier only. */
    fun toFlatMap(): Map<String, String> = LinkedHashMap(store)

    /** LOCAL tier only (persisted as `property_store`); never includes shared values. */
    fun toJson(): JsonObject = JsonObject(store.mapValues { JsonPrimitive(it.value) })

    /** Local ON TOP of shared: for `runtime_history.properties` only (plan delta D6). */
    fun toHistoryJson(): JsonObject {
        val result = LinkedHashMap<String, JsonElement>()
        shared?.allEntries()?.forEach { (k, v) -> result[k] = JsonPrimitive(v) }
        for ((k, v) in store) result[k] = JsonPrimitive(v)
        return JsonObject(result)
    }

    companion object {
        fun fromJson(obj: JsonObject?): PropertyStore = PropertyStore(obj ?: JsonObject(emptyMap()))

        /** properties.ts `resolveDefaultValue`: the pure form over flat maps. */
        fun resolveDefaultValue(
            source: ParameterDefaultSource?,
            properties: Map<String, String>,
            inputParameters: Map<String, String>,
        ): String {
            if (source == null) return ""
            return when (source.mode) {
                "static" -> source.value
                "property", "parameter" -> properties[source.value] ?: ""
                "input" -> inputParameters[source.value] ?: ""
                else -> ""
            }
        }

        /** Shape produced by the group fallback of [resolveKey]; null on any deviation. */
        private fun parseGroupEntries(data: String): List<Pair<String, String>>? {
            if (data.isEmpty()) return null
            val trimmed = data.trim()
            if (!trimmed.startsWith("[")) return null
            val parsed = try {
                Json.parseToJsonElement(trimmed)
            } catch (e: Exception) {
                return null
            }
            if (parsed !is JsonArray || parsed.isEmpty()) return null
            val out = ArrayList<Pair<String, String>>()
            for (item in parsed) {
                val o = item as? JsonObject ?: return null
                val n = o["name"] as? JsonPrimitive
                val v = o["value"] as? JsonPrimitive
                if (n == null || !n.isString || v == null || !v.isString) return null
                out.add(n.content to v.content)
            }
            return out
        }
    }
}
