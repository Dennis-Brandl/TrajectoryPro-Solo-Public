package com.trajectorypro.solo.library.zip

import java.io.EOFException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

sealed interface ZipEntryData {
    val name: String

    class Json(override val name: String, val bytes: ByteArray) : ZipEntryData
    class Image(override val name: String, val staged: StagedBlob) : ZipEntryData
}

enum class EntryUse { JSON, IMAGE, IGNORE_SILENT, IGNORE_WARN }

data class ZipRead(val entries: List<ZipEntryData>, val warnings: List<String>)

/** L5: absolute, drive letter, a `..` segment, a backslash or a NUL. */
fun isUnsafeEntryName(name: String): Boolean {
    if (name.startsWith("/")) return true
    if (name.length >= 2 && name[1] == ':' && name[0].isLetter()) return true
    if ('\\' in name || '\u0000' in name) return true
    return name.split('/').any { it == ".." }
}

/**
 * Reads a package ZIP under hard limits. Header sizes are never trusted: every inflated byte is
 * counted, including those of ignored entries (which are drained). JSON entries are held in memory
 * until parsed, so they also share [ZipLimits.maxTotalJsonBytes].
 */
object SafeZipReader {
    fun read(input: InputStream, limits: ZipLimits, staging: Staging, keep: (String) -> EntryUse): ZipRead {
        val entries = ArrayList<ZipEntryData>()
        val warnings = ArrayList<String>()
        val seen = HashSet<String>()
        var total = 0L
        var jsonTotal = 0L
        var count = 0
        fun addTotal(n: Int) {
            total += n
            if (total > limits.maxTotalBytes) throw PackageRefused(Refusal.TOO_LARGE, "total")
        }
        fun addJson(n: Int) {
            addTotal(n)
            jsonTotal += n
            if (jsonTotal > limits.maxTotalJsonBytes) throw PackageRefused(Refusal.TOO_LARGE, "json total")
        }
        try {
            val tail = TailStream(input)
            ZipInputStream(tail).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (++count > limits.maxEntries) throw PackageRefused(Refusal.TOO_LARGE, "entries")
                    val name = entry.name
                    if (isUnsafeEntryName(name)) throw PackageRefused(Refusal.UNSAFE_PATH, name)
                    if (entry.isDirectory) {
                        // A directory name may still carry a deflated payload; it counts like any entry.
                        CountingStream(zis, Long.MAX_VALUE, ::addTotal).drain()
                        continue
                    }

                    val use = if (name in seen) EntryUse.IGNORE_WARN else { seen += name; keep(name) }
                    val cap = when (use) {
                        EntryUse.JSON -> limits.maxJsonEntryBytes
                        EntryUse.IMAGE -> limits.maxImageEntryBytes
                        else -> Long.MAX_VALUE
                    }
                    val stream = CountingStream(zis, cap, if (use == EntryUse.JSON) ::addJson else ::addTotal)
                    when (use) {
                        EntryUse.JSON -> entries += ZipEntryData.Json(name, stream.readAllBytes())
                        EntryUse.IMAGE -> {
                            val blob = staging.stage(stream, limits.maxImageEntryBytes)
                            stream.drain()
                            entries += ZipEntryData.Image(name, blob)
                        }
                        EntryUse.IGNORE_WARN -> { stream.drain(); warnings += "Ignored unknown file $name." }
                        EntryUse.IGNORE_SILENT -> stream.drain()
                    }
                }
                // ZipInputStream treats EOF or a non-entry signature as "no more entries", so a
                // download cut at an entry boundary looks complete. Require the end record.
                tail.drainRest(::addTotal)
                if (!tail.hasEndRecord()) throw PackageRefused(Refusal.DAMAGED, "no end of central directory")
            }
        } catch (e: PackageRefused) {
            throw e
        } catch (e: ZipException) {
            throw damagedOrUnsafe(e)
        } catch (e: EOFException) {
            throw PackageRefused(Refusal.DAMAGED, e.message)
        } catch (e: IllegalArgumentException) { // malformed entry-name encoding
            throw PackageRefused(Refusal.DAMAGED, e.message)
        }
        return ZipRead(entries, warnings)
    }

    // Android 14+ ZipInputStream throws on bad entry paths ("Invalid zip entry path: ...").
    private fun damagedOrUnsafe(e: ZipException): PackageRefused =
        if (e.message?.contains("entry path", ignoreCase = true) == true) {
            PackageRefused(Refusal.UNSAFE_PATH, e.message)
        } else {
            PackageRefused(Refusal.DAMAGED, e.message)
        }

    /** Passes bytes through while keeping the last bytes seen, where an end-of-central-directory record must sit. */
    private class TailStream(private val src: InputStream) : InputStream() {
        private val ring = ByteArray(RING)
        private var written = 0L

        private fun record(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) ring[(written++ % RING).toInt()] = b[i]
        }

        override fun read(): Int {
            val b = src.read()
            if (b >= 0) { ring[(written++ % RING).toInt()] = b.toByte() }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = src.read(b, off, len)
            if (r > 0) record(b, off, r)
            return r
        }

        fun drainRest(onBytes: (Int) -> Unit) {
            val buf = ByteArray(8192)
            while (true) {
                val r = src.read(buf)
                if (r < 0) return
                record(buf, 0, r)
                onBytes(r)
            }
        }

        fun hasEndRecord(): Boolean {
            val n = minOf(written, RING.toLong()).toInt()
            val start = written - n
            val tail = ByteArray(n) { ring[((start + it) % RING).toInt()] }
            for (p in n - 22 downTo 0) {
                if (tail[p] == 0x50.toByte() && tail[p + 1] == 0x4B.toByte() &&
                    tail[p + 2] == 5.toByte() && tail[p + 3] == 6.toByte()
                ) {
                    val comment = (tail[p + 20].toInt() and 0xFF) or ((tail[p + 21].toInt() and 0xFF) shl 8)
                    if (p + 22 + comment == n) return true
                }
            }
            return false
        }

        private companion object { const val RING = 22 + 65535 }
    }

    /** Counts bytes read from one entry; enforces the per-entry cap and reports to the total. */
    private class CountingStream(
        private val src: ZipInputStream,
        private val cap: Long,
        private val onBytes: (Int) -> Unit,
    ) : InputStream() {
        private var n = 0L

        private fun account(read: Int) {
            if (read <= 0) return
            n += read
            onBytes(read)
            if (n > cap) throw PackageRefused(Refusal.TOO_LARGE, "entry")
        }

        override fun read(): Int {
            val b = src.read()
            if (b >= 0) account(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = src.read(b, off, len)
            account(r)
            return r
        }

        override fun close() { /* the shared ZipInputStream stays open */ }

        fun drain() {
            val buf = ByteArray(8192)
            while (read(buf, 0, buf.size) >= 0) { /* count and discard */ }
        }
    }
}
