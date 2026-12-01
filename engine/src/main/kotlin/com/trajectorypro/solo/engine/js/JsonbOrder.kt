package com.trajectorypro.solo.engine.js

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Key ordering of PostgreSQL jsonb reloads and JavaScript enumeration (C.11.4). */
object JsonbOrder {
    private val byStorage = Comparator<String> { a, b ->
        val x = a.encodeToByteArray()
        val y = b.encodeToByteArray()
        if (x.size != y.size) return@Comparator x.size.compareTo(y.size)
        for (i in x.indices) {
            val c = (x[i].toInt() and 0xff).compareTo(y[i].toInt() and 0xff)
            if (c != 0) return@Comparator c
        }
        0
    }

    /** jsonb storage order, applied recursively: key byte length, then bytewise UTF-8. */
    fun reorder(obj: JsonObject): JsonObject =
        JsonObject(obj.keys.sortedWith(byStorage).associateWith { reorderValue(obj.getValue(it)) })

    private fun reorderValue(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> reorder(e)
        is JsonArray -> JsonArray(e.map { reorderValue(it) })
        else -> e
    }

    private fun arrayIndex(k: String): Long? {
        if (k.isEmpty() || k.length > 10 || !k.all { it in '0'..'9' }) return null
        if (k.length > 1 && k[0] == '0') return null
        return k.toLong().takeIf { it < 4294967295L }
    }

    /** JavaScript enumeration: array-index keys ascending, then the rest in the given order. */
    fun enumerationOrder(keys: Collection<String>): List<String> {
        val (ints, rest) = keys.partition { arrayIndex(it) != null }
        return ints.sortedBy { arrayIndex(it) } + rest
    }
}
