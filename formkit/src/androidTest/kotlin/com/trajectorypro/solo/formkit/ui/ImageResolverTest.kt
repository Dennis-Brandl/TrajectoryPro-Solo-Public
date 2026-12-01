package com.trajectorypro.solo.formkit.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The default resolver's `data:` decoding (plain JUnit: no UI, so no compose rule). */
@RunWith(AndroidJUnit4::class)
class ImageResolverTest {
    private fun bytes(src: String) = DefaultImageResolver.resolve(src) as ByteArray?

    @Test
    fun base64IsDecoded() {
        assertArrayEquals("Hello".toByteArray(), bytes("data:text/plain;base64,SGVsbG8="))
    }

    @Test
    fun base64WithPercentEncodedPaddingIsDecoded() {
        assertArrayEquals("Hello".toByteArray(), bytes("data:text/plain;base64,SGVsbG8%3D"))
    }

    @Test
    fun percentEncodedBytesAreDecoded() {
        assertArrayEquals("a b<>".toByteArray(), bytes("data:text/plain,a%20b%3C%3e"))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x00), bytes("data:application/octet-stream,%FF%00"))
    }

    @Test
    fun aLiteralPlusStaysAPlus() {
        assertArrayEquals("a+b".toByteArray(), bytes("data:text/plain,a+b"))
    }

    @Test
    fun aMalformedPercentIsKeptLiterally() {
        assertArrayEquals("100%".toByteArray(), bytes("data:text/plain,100%"))
        assertArrayEquals("%zz".toByteArray(), bytes("data:text/plain,%zz"))
        assertArrayEquals("%4".toByteArray(), bytes("data:text/plain,%4"))
    }

    @Test
    fun aSignIsNotAHexDigit() {
        assertArrayEquals("%-1".toByteArray(), bytes("data:text/plain,%-1"))
        assertArrayEquals("%+f".toByteArray(), bytes("data:text/plain,%+f"))
    }

    @Test
    fun aNonBmpCharacterSurvivesAsUtf8() {
        val grin = "\uD83D\uDE00"
        assertArrayEquals(("x" + grin + "y").toByteArray(Charsets.UTF_8), bytes("data:text/plain,x" + grin + "y"))
    }

    @Test
    fun noCommaGivesNull() {
        assertNull(DefaultImageResolver.resolve("data:image/png;base64"))
    }

    @Test
    fun badBase64GivesNull() {
        assertNull(DefaultImageResolver.resolve("data:image/png;base64,@@@@"))
    }

    @Test
    fun otherStringsGiveNull() {
        assertNull(DefaultImageResolver.resolve("No image selected"))
        assertNull(DefaultImageResolver.resolve("pump.jpg"))
        assertNull(DefaultImageResolver.resolve(""))
    }
}
