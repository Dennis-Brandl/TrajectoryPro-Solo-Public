package com.trajectorypro.solo.library.zip

import com.trajectorypro.solo.library.zip.PackageKind.Kind
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class PackageKindTest {
    private val none = ByteArray(0)
    private val zip = byteArrayOf(0x50, 0x4B, 3, 4, 0)

    @Test fun extensionsAnyCase() {
        assertEquals(Kind.MASTER_X, PackageKind.of("a.WFmasterX", none))
        assertEquals(Kind.MASTER_X, PackageKind.of("a.wfmasterx", none))
        assertEquals(Kind.MASTER, PackageKind.of("a.WFMASTER", none))
        assertEquals(Kind.LIBRARY_X, PackageKind.of("A.wflibX", none))
    }

    @Test fun v2PackagesRefused() {
        assertEquals(Kind.REFUSED_V2, PackageKind.of("Kitchen.WFenvirBundleX", zip))
        assertEquals(Kind.REFUSED_V2, PackageKind.of("X.WFactionLibX", zip))
        assertEquals(Kind.REFUSED_V2, PackageKind.of("e.wfenvir", none))
    }

    @Test fun unknownName() {
        assertEquals(Kind.UNKNOWN, PackageKind.of("photo.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertEquals(Kind.UNKNOWN, PackageKind.of(null, none))
    }

    @Test fun sniffing() {
        assertEquals(Kind.UNKNOWN_ZIP, PackageKind.of(null, zip))
        assertEquals(Kind.MASTER, PackageKind.of(null, "{\"a\":1}".toByteArray()))
        assertEquals(Kind.MASTER, PackageKind.of(null, "  \n{".toByteArray()))
    }
}
