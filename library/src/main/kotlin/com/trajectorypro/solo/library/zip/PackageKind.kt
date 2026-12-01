package com.trajectorypro.solo.library.zip

/** Decides what a picked file is (design call L6). */
object PackageKind {
    enum class Kind { MASTER_X, MASTER, LIBRARY_X, REFUSED_V2, UNKNOWN_ZIP, UNKNOWN }

    fun of(displayName: String?, head: ByteArray): Kind {
        val name = displayName?.lowercase(java.util.Locale.ROOT)
        if (name != null) {
            if (".wfenvir" in name || ".wfaction" in name) return Kind.REFUSED_V2
            when {
                name.endsWith(".wfmasterx") -> return Kind.MASTER_X
                name.endsWith(".wfmaster") -> return Kind.MASTER
                name.endsWith(".wflibx") -> return Kind.LIBRARY_X
            }
        }
        if (isZipMagic(head)) return Kind.UNKNOWN_ZIP
        if (startsWithBrace(head)) return Kind.MASTER
        return Kind.UNKNOWN
    }

    private fun isZipMagic(h: ByteArray) =
        h.size >= 4 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
            (h[2] == 3.toByte() || h[2] == 5.toByte() || h[2] == 7.toByte()) &&
            (h[3] == 4.toByte() || h[3] == 6.toByte() || h[3] == 8.toByte())

    private fun startsWithBrace(h: ByteArray): Boolean {
        var i = 0
        if (h.size >= 3 && h[0] == 0xEF.toByte() && h[1] == 0xBB.toByte() && h[2] == 0xBF.toByte()) i = 3
        while (i < h.size && (h[i] == ' '.code.toByte() || h[i] == '\t'.code.toByte() ||
                h[i] == '\r'.code.toByte() || h[i] == '\n'.code.toByte())) i++
        return i < h.size && h[i] == '{'.code.toByte()
    }
}
