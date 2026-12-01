package com.trajectorypro.solo.library.zip

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

class SafeZipReaderTest {
    private val mib = 1L shl 20

    private fun read(
        zip: ByteArray,
        limits: ZipLimits = ZipLimits(),
        keep: (String) -> EntryUse = { EntryUse.JSON },
    ) = SafeZipReader.read(zip.inputStream(), limits, MemoryStaging(), keep)

    private fun refusal(zip: ByteArray, limits: ZipLimits = ZipLimits(), keep: (String) -> EntryUse = { EntryUse.JSON }) =
        assertThrows<PackageRefused> { read(zip, limits, keep) }.reason

    @Test fun unsafeNames() {
        for (n in listOf("../evil.png", "images/../../x", "/abs.png", "C:/x", "images\\x.png", "a\u0000b.json")) {
            val z = TestZips.zip { entry(n, "x") }
            assertEquals(Refusal.UNSAFE_PATH, refusal(z), n)
        }
    }

    @Test fun safeNamesPass() {
        val z = TestZips.zip { entry("images/a..b.png", "x"); entry("root.WFmaster", "{}") }
        assertEquals(2, read(z).entries.size)
    }

    @Test fun androidInvalidPathExceptionMapsToUnsafe() {
        val src = object : java.io.InputStream() {
            override fun read(): Int = throw java.util.zip.ZipException("Invalid zip entry path: ../x")
        }
        val e = assertThrows<PackageRefused> { SafeZipReader.read(src, ZipLimits(), MemoryStaging()) { EntryUse.JSON } }
        assertEquals(Refusal.UNSAFE_PATH, e.reason)
    }

    @Test fun bombSmallLimit() {
        val z = TestZips.zip { for (i in 0 until 12) zeros("z$i.bin", mib) }
        assertEquals(Refusal.TOO_LARGE, refusal(z, ZipLimits(maxTotalBytes = 8 * mib)) { EntryUse.IGNORE_SILENT })
    }

    @Test fun bombDefaultLimit() {
        val z = TestZips.zip { for (i in 0 until 201) zeros("z$i.bin", mib) }
        assertTrue(z.size < 5 * mib)
        assertEquals(Refusal.TOO_LARGE, refusal(z) { EntryUse.IGNORE_SILENT })
    }

    @Test fun ignoredEntriesCountTowardTotal() {
        val z = TestZips.zip { zeros("a.bin", 5 * mib); zeros("b.bin", 5 * mib) }
        assertEquals(Refusal.TOO_LARGE, refusal(z, ZipLimits(maxTotalBytes = 8 * mib)) { EntryUse.IGNORE_WARN })
    }

    @Test fun tooManyEntries() {
        val z = TestZips.zip { for (i in 0..10_000) entry("e$i", ByteArray(0)) }
        assertEquals(Refusal.TOO_LARGE, refusal(z))
        val ok = TestZips.zip { for (i in 0 until 10_000) entry("e$i", ByteArray(0)) }
        assertEquals(10_000, read(ok).entries.size)
    }

    @Test fun jsonEntryCap() {
        assertEquals(8 * mib, ZipLimits().maxJsonEntryBytes)
        assertEquals(Refusal.TOO_LARGE, refusal(TestZips.zip { zeros("a.json", 8 * mib + 1) }))
        assertEquals(1, read(TestZips.zip { zeros("a.json", 8 * mib) }).entries.size)
    }

    @Test fun jsonEntriesShareTheAggregateCap() {
        assertEquals(32 * mib, ZipLimits().maxTotalJsonBytes)
        // Four entries at the per-entry cap fill the aggregate exactly; one more byte is refused.
        val atCap = TestZips.zip { for (i in 0 until 4) zeros("e$i.json", 8 * mib) }
        assertEquals(4, read(atCap).entries.size)
        val over = TestZips.zip { for (i in 0 until 4) zeros("e$i.json", 8 * mib); zeros("e4.json", 1) }
        assertEquals(Refusal.TOO_LARGE, refusal(over))
        // Ignored and image bytes do not count toward the JSON aggregate.
        val mixed = TestZips.zip { for (i in 0 until 4) zeros("e$i.json", 8 * mib); zeros("big.bin", 20 * mib) }
        assertEquals(4, read(mixed) { if (it.endsWith(".json")) EntryUse.JSON else EntryUse.IGNORE_SILENT }.entries.size)
    }

    @Test fun imageEntryCap() {
        val keep = { _: String -> EntryUse.IMAGE }
        assertEquals(Refusal.TOO_LARGE, refusal(TestZips.zip { zeros("a.png", 25 * mib + 1) }, keep = keep))
        assertEquals(1, read(TestZips.zip { zeros("a.png", 25 * mib) }, keep = keep).entries.size)
    }

    @Test fun truncatedIsDamaged() {
        val rnd = ByteArray(200_000).also { java.util.Random(1).nextBytes(it) }
        val z = TestZips.zip { entry("a.png", rnd) }
        val cut = z.copyOf(z.size / 2)
        assertEquals(Refusal.DAMAGED, refusal(cut))
        assertEquals(Refusal.DAMAGED, refusal(cut, keep = { EntryUse.IMAGE }))
    }

    @Test fun directoriesSkipped() {
        val z = TestZips.zip { dir("images"); entry("images/a.png", "x"); dir("empty") }
        assertEquals(listOf("images/a.png"), read(z).entries.map { it.name })
    }

    @Test fun duplicateKeepsFirstAndWarns() {
        val z = TestZips.zip { entry("a.json", "1"); entry("b.json", "x"); entry("a.json", "2") }
        val r = read(z)
        assertEquals(listOf("a.json", "b.json"), r.entries.map { it.name })
        assertEquals("1", String((r.entries[0] as ZipEntryData.Json).bytes))
        assertEquals(listOf("Ignored unknown file a.json."), r.warnings)
    }

    @Test fun ignoreWarnAndSilent() {
        val z = TestZips.zip { entry("a.json", "1"); entry("b.txt", "x"); entry("c.txt", "y") }
        val r = read(z) { when (it) { "a.json" -> EntryUse.JSON; "b.txt" -> EntryUse.IGNORE_WARN; else -> EntryUse.IGNORE_SILENT } }
        assertEquals(listOf("a.json"), r.entries.map { it.name })
        assertEquals(listOf("Ignored unknown file b.txt."), r.warnings)
    }

    @Test fun zipOrderAndStagedImage() {
        val z = TestZips.zip { entry("z.json", "{}"); entry("images/a.png", "PNG"); entry("m.json", "[]") }
        val r = read(z) { if (it.endsWith(".png")) EntryUse.IMAGE else EntryUse.JSON }
        assertEquals(listOf("z.json", "images/a.png", "m.json"), r.entries.map { it.name })
        val img = r.entries[1] as ZipEntryData.Image
        assertEquals(3L, img.staged.size)
        assertEquals("796120837694d3f3f29259cfeb25091698c2a0aa87873658d840b4993ee889b3", img.staged.sha256)
    }

    @Test fun cutAtSecondLocalHeaderIsDamaged() {
        val z = TestZips.zip { entry("a.json", "{}"); entry("b.json", "{}") }
        val cut = TestZips.indexOfSignature(z, 3, 4, 1)
        assertEquals(Refusal.DAMAGED, refusal(z.copyOf(cut)))
    }

    @Test fun cutBeforeCentralDirectoryIsDamaged() {
        val z = TestZips.zip { entry("a.json", "{}"); entry("b.json", "{}") }
        val cut = TestZips.indexOfSignature(z, 1, 2)
        assertEquals(Refusal.DAMAGED, refusal(z.copyOf(cut)))
        assertEquals(2, read(z).entries.size)
    }

    @Test fun directoryPayloadCountsTowardTotal() {
        val z = TestZips.zip { dirWithPayload("d/", 10 * mib) }
        assertEquals(Refusal.TOO_LARGE, refusal(z, ZipLimits(maxTotalBytes = 8 * mib)))
    }

    @Test fun encryptedEntryIsDamaged() {
        val z = TestZips.withFirstEntryFlags(TestZips.zip { entry("a.json", "{}") }, 1)
        assertEquals(Refusal.DAMAGED, refusal(z))
    }

    @Test fun storedEntryWithDataDescriptorIsDamaged() {
        val z = TestZips.withFirstEntryFlags(TestZips.zip { stored("a.json", "{}".toByteArray()) }, 8)
        assertEquals(Refusal.DAMAGED, refusal(z))
    }
}
