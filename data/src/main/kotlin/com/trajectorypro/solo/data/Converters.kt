package com.trajectorypro.solo.data

import androidx.room.TypeConverter
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * JSON columns are TEXT. kotlinx keeps an object's key order on encode and on parse, so the jsonb
 * order [com.trajectorypro.solo.engine.store.JsonbRows] gave a row before it was written survives a reload.
 */
class Converters {
    @TypeConverter fun objectToText(o: JsonObject?): String? = o?.let { JSON.encodeToString(JsonObject.serializer(), it) }
    @TypeConverter fun textToObject(s: String?): JsonObject? = s?.let { JSON.parseToJsonElement(it).jsonObject }
    @TypeConverter fun arrayToText(a: JsonArray?): String? = a?.let { JSON.encodeToString(JsonArray.serializer(), it) }
    @TypeConverter fun textToArray(s: String?): JsonArray? = s?.let { JSON.parseToJsonElement(it).jsonArray }

    companion object {
        /** ignoreUnknownKeys: a registry document written by a newer app version still decodes after a downgrade. */
        private val JSON = Json { encodeDefaults = true; ignoreUnknownKeys = true }

        /** The `env_registry` document. */
        fun registryToText(r: EnvResourceRegistry): String = JSON.encodeToString(EnvResourceRegistry.serializer(), r)
        fun textToRegistry(s: String): EnvResourceRegistry = JSON.decodeFromString(EnvResourceRegistry.serializer(), s)
    }
}
