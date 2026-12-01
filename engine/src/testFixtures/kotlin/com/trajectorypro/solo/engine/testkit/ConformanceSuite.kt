package com.trajectorypro.solo.engine.testkit

/**
 * The vendored conformance fixtures, read from the classpath through `conformance/index.txt` (one
 * path per line, relative to `conformance/`) with [ClassLoader.getResourceAsStream] — never
 * `java.io.File` — so it works from an APK as well as from a JVM resources directory.
 */
object ConformanceSuite {
    private val all: List<Fixture> by lazy {
        Resources.lines("conformance/index.txt").map { path ->
            fixtureJson.decodeFromString(Fixture.serializer(), Resources.text("conformance/$path"))
        }
    }

    /**
     * Every fixture whose self-reported `category` equals [category], across all four fixture
     * directories (the `res-validation-*` fixtures live in `resources/` but report `validation`),
     * sorted by test id.
     */
    fun load(category: String): List<Fixture> =
        all.filter { it.category == category }.sortedBy { it.testId }
}

/** Classpath resource access shared by the test kit (works on the JVM and on a device). */
internal object Resources {
    fun text(path: String): String {
        val stream = Resources::class.java.classLoader!!.getResourceAsStream(path)
            ?: throw IllegalStateException("missing test-kit resource: $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** The non-blank lines of an index file, trimmed. */
    fun lines(path: String): List<String> = text(path).lines().map { it.trim() }.filter { it.isNotEmpty() }
}
