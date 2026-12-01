package com.trajectorypro.solo.engine.spec

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Mission Designer exported a command on a countable resource ("countable use with pool limits") as a plain
 * `Acquire` / `Release` with an `amount` until 2026-08-10 (its RW-5 fix; see MissionDesigner
 * `countable-resource-commands.test.ts`). The schema (JSON_SCHEMA.md §1.7.5) and every validator want
 * `Acquire Pool Amount` / `Release Pool Amount` there, so those packages failed with "Acquire not compatible with
 * resource type". Designer's importer reads them back as its Acquire/Release + count and re-exports the pool
 * commands; Solo does the same mapping when it reads a spec (validation and parsing), so packages already in the
 * library are fixed too. The amount is kept as it is.
 */
object LegacyResourceCommands {
    private const val COUNTABLE = "countable use with pool limits"
    private val MAPPING = mapOf("Acquire" to "Acquire Pool Amount", "Release" to "Release Pool Amount")

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    /** [spec] with every plain Acquire/Release on a countable resource renamed; the same instance when there is none. */
    fun normalize(spec: JsonObject): JsonObject {
        // (source oid, resource name) -> type, over the whole tree, as the validator resolves them (first one wins).
        val types = HashMap<Pair<String, String>, String>()
        fun record(oid: String?, res: List<JsonObject>) {
            if (oid == null) return
            for (r in res) {
                val name = r["name"].text() ?: continue
                val type = r["resource_type"].text() ?: continue
                types.putIfAbsent(oid to name, type)
            }
        }
        fun gather(s: JsonObject) {
            record(s["oid"].text(), s["resource_property_specifications"].objects().filter { it["scope"].text() != "environment" })
            for (env in s["environment_specifications"].objects()) record(env["oid"].text(), env["resource_property_specifications"].objects())
            s["children"].objects().forEach(::gather)
        }
        gather(spec)
        if (types.values.none { it == COUNTABLE }) return spec

        fun fixCommands(cmds: JsonElement?, ownerOid: String?): JsonArray? {
            val arr = cmds as? JsonArray ?: return null
            var changed = false
            val out = arr.map { e ->
                val c = e as? JsonObject ?: return@map e
                val mapped = MAPPING[c["command_type"].text()] ?: return@map e
                val source = c["resource_source_oid"].text() ?: ownerOid ?: return@map e
                val name = c["resource_name"].text() ?: return@map e
                if (types[source to name] != COUNTABLE) return@map e
                changed = true
                JsonObject(c + ("command_type" to JsonPrimitive(mapped)))
            }
            return if (changed) JsonArray(out) else null
        }

        fun fixSpec(s: JsonObject): JsonObject {
            val oid = s["oid"].text()
            val updates = LinkedHashMap<String, JsonElement>()
            (s["steps"] as? JsonArray)?.let { steps ->
                var changed = false
                val out = steps.map { e ->
                    val step = e as? JsonObject ?: return@map e
                    val fixed = fixCommands(step["resource_command_specifications"], oid) ?: return@map e
                    changed = true
                    JsonObject(step + ("resource_command_specifications" to fixed))
                }
                if (changed) updates["steps"] = JsonArray(out)
            }
            fixCommands(s["resource_command_specifications"], oid)?.let { updates["resource_command_specifications"] = it }
            (s["children"] as? JsonArray)?.let { children ->
                var changed = false
                val out = children.map { e ->
                    val c = e as? JsonObject ?: return@map e
                    fixSpec(c).also { if (it !== c) changed = true }
                }
                if (changed) updates["children"] = JsonArray(out)
            }
            return if (updates.isEmpty()) s else JsonObject(s + updates)
        }
        return fixSpec(spec)
    }
}
