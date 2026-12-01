package com.trajectorypro.solo.formkit.testkit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Classpath resource access shared by the test kit (works on the JVM and on a device). */
internal object Resources {
    fun text(path: String): String {
        val stream = Resources::class.java.classLoader!!.getResourceAsStream(path)
            ?: throw IllegalStateException("missing test-kit resource: $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** The non-blank lines of an index file, trimmed. */
    fun lines(path: String): List<String> = text(path).lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun json(path: String): JsonElement = Json.parseToJsonElement(text(path))
}

/**
 * The form-document corpus (kitchen sink, sample forms, edge documents), read from the
 * classpath through `formkit/index.txt` (one path per line, relative to `formkit/`).
 */
object Corpus {
    const val INDEX = "formkit/index.txt"

    /** Index paths that are corpus documents, e.g. `corpus/kitchen-sink.json`. */
    fun paths(): List<String> = Resources.lines(INDEX).filter { it.startsWith("corpus/") }

    /** Every corpus document as (path relative to `formkit/`, document). */
    fun all(): List<Pair<String, JsonObject>> =
        paths().map { it to (Resources.json("formkit/$it") as JsonObject) }
}
