package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.testkit.Corpus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.JarURLConnection

class CorpusIndexTest {
    private val indexUrl = CorpusIndexTest::class.java.classLoader.getResource(Corpus.INDEX)!!

    private fun listed() = indexUrl.readText().lines().filter { it.isNotBlank() }

    /** The json files actually shipped under formkit/, from a resources directory or a jar. */
    private fun present(): List<String> {
        if (indexUrl.protocol == "file") {
            val dir = File(indexUrl.toURI()).parentFile
            return dir.walkTopDown().filter { it.isFile && it.extension == "json" }
                .map { it.relativeTo(dir).invariantSeparatorsPath }.toList()
        }
        val jar = (indexUrl.openConnection() as JarURLConnection).jarFile
        return jar.entries().asSequence().map { it.name }
            .filter { it.startsWith("formkit/") && it.endsWith(".json") }
            .map { it.removePrefix("formkit/") }.toList()
    }

    @Test
    fun `index lists exactly the json files present`() {
        assertEquals(present().sorted(), listed().sorted())
        assertEquals(listed().size, listed().toSet().size, "no duplicate entries")
    }

    @Test
    fun `index is byte-order sorted`() {
        assertEquals(listed().sortedWith { a, b -> a.compareTo(b) }, listed())
    }

    @Test
    fun `corpus has the kitchen sink, edge documents and at least one sample form`() {
        val paths = Corpus.paths()
        assertTrue("corpus/kitchen-sink.json" in paths)
        assertTrue(paths.any { it.startsWith("corpus/edge/") })
        assertTrue(paths.any { it.startsWith("corpus/samples/") })
        assertEquals(paths.size, Corpus.all().size)
    }
}
