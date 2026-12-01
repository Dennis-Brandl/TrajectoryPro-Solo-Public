package com.trajectorypro.solo.engine.conformance

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The test kit reads its resources through `index.txt` files (no directory listing on a device),
 * so each index must list exactly the fixture files present: `conformance/index.txt` every `.json`
 * under `conformance/` (relative, `/`-separated), `samples/index.txt` every `.WFmaster` in `samples/`.
 * Both sorted. Regenerate with `tools/copy-reference-assets.sh`.
 */
class IndexFilesTest {
    /** The source resource directory (Gradle runs tests in the module directory; on the test classpath the kit is a jar). */
    private fun dir(name: String) = File("src/testFixtures/resources/$name").also {
        check(it.isDirectory) { "not found: ${it.absolutePath}" }
    }

    private fun index(d: File) = File(d, "index.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun present(d: File, ext: String) =
        d.walkTopDown().filter { it.isFile && it.name.endsWith(ext) }
            .map { it.relativeTo(d).invariantSeparatorsPath }.sorted().toList()

    @Test
    fun indexFilesListExactlyTheFixtureFilesPresent() {
        val conformance = dir("conformance")
        val idx = index(conformance)
        assertEquals(idx.sorted(), idx, "conformance/index.txt is sorted")
        assertEquals(present(conformance, ".json"), idx, "conformance/index.txt")

        val samples = dir("samples")
        val sIdx = index(samples)
        assertEquals(sIdx.sorted(), sIdx, "samples/index.txt is sorted")
        assertEquals(present(samples, ".WFmaster"), sIdx, "samples/index.txt")
    }
}
