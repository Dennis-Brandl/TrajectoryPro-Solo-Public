package com.trajectorypro.solo.library.zip

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds synthetic ZIPs in memory. Duplicate names are allowed (patched in after writing). */
class TestZips private constructor() {
    private val bytes = ByteArrayOutputStream()
    private val zos = ZipOutputStream(bytes)
    private val used = HashSet<String>()
    private val patches = ArrayList<Pair<ByteArray, ByteArray>>()

    private fun open(name: String, configure: (ZipEntry) -> Unit = {}) {
        var actual = name
        if (!used.add(name)) {
            // Same-length stand-in, renamed back to [name] in the finished bytes.
            var c = 'a'
            do { actual = name.dropLast(1) + c++ } while (!used.add(actual))
            patches += actual.toByteArray() to name.toByteArray()
        }
        zos.putNextEntry(ZipEntry(actual).also(configure))
    }

    fun entry(name: String, data: ByteArray): TestZips {
        open(name); zos.write(data); zos.closeEntry(); return this
    }

    fun entry(name: String, text: String) = entry(name, text.toByteArray())

    fun dir(name: String): TestZips {
        zos.putNextEntry(ZipEntry(if (name.endsWith("/")) name else "$name/")); zos.closeEntry(); return this
    }

    /** A directory entry (name ends with "/") that, unusually, carries a deflated payload of [size] zeros. */
    fun dirWithPayload(name: String, size: Long): TestZips {
        zos.putNextEntry(ZipEntry(if (name.endsWith("/")) name else "$name/"))
        val chunk = ByteArray(1 shl 16)
        var left = size
        while (left > 0) { val n = minOf(left, chunk.size.toLong()).toInt(); zos.write(chunk, 0, n); left -= n }
        zos.closeEntry()
        return this
    }

    /** A STORED entry (no compression). */
    fun stored(name: String, data: ByteArray): TestZips {
        open(name) {
            it.method = ZipEntry.STORED
            it.size = data.size.toLong()
            it.compressedSize = data.size.toLong()
            it.crc = java.util.zip.CRC32().also { c -> c.update(data) }.value
        }
        zos.write(data); zos.closeEntry(); return this
    }

    /** An entry of [size] zero bytes, streamed so large sizes stay cheap to build. */
    fun zeros(name: String, size: Long): TestZips {
        open(name)
        val chunk = ByteArray(1 shl 16)
        var left = size
        while (left > 0) { val n = minOf(left, chunk.size.toLong()).toInt(); zos.write(chunk, 0, n); left -= n }
        zos.closeEntry()
        return this
    }

    fun build(): ByteArray {
        zos.close()
        val out = bytes.toByteArray()
        for ((from, to) in patches) {
            var i = 0
            while (i <= out.size - from.size) {
                if (from.indices.all { out[i + it] == from[it] }) {
                    to.copyInto(out, i); i += from.size
                } else i++
            }
        }
        return out
    }

    companion object {
        /** Sets general-purpose flag bits on the first local header (offset 6), e.g. 1 = encrypted, 8 = data descriptor. */
        fun withFirstEntryFlags(zip: ByteArray, bits: Int): ByteArray =
            zip.copyOf().also { it[6] = (it[6].toInt() or bits).toByte() }

        /** Index of the [n]th (0-based) occurrence of a 4-byte ZIP signature such as PK. */
        fun indexOfSignature(zip: ByteArray, b2: Int, b3: Int, n: Int = 0): Int {
            var seen = 0
            for (i in 0..zip.size - 4) {
                if (zip[i] == 0x50.toByte() && zip[i + 1] == 0x4B.toByte() && zip[i + 2].toInt() == b2 && zip[i + 3].toInt() == b3) {
                    if (seen++ == n) return i
                }
            }
            return -1
        }

        fun zip(block: TestZips.() -> Unit): ByteArray = TestZips().apply(block).build()
    }
}

/** In-memory [Staging]: hashes while reading, enforces the cap, and the handle is the bytes. */
class MemoryStaging : Staging {
    override fun stage(input: InputStream, maxBytes: Long): StagedBlob {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw PackageRefused(Refusal.TOO_LARGE, "staged blob")
            digest.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return StagedBlob(hex, total, out.toByteArray())
    }
}
