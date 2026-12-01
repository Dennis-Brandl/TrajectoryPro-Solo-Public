package com.trajectorypro.solo.formkit.richtext

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

class RichTextSecurityTest {
    private fun spans(html: String, ws: Boolean = true) =
        RichTextParser.parse(html, ws).blocks.filterIsInstance<RichBlock.Para>().flatMap { it.spans }

    @Test fun scriptRemovedWithContent() = assertEquals("ok", spans("<script>alert(1)</script>ok").single().text)

    @Test fun imgGivesNothing() = assertTrue(spans("<img src=x onerror=alert(1)>").isEmpty())

    @Test fun javascriptLinkDropped() {
        val s = spans("<a href=\"javascript:alert(1)\">x</a>").single()
        assertEquals("x", s.text)
        assertNull(s.link)
    }

    @Test fun obfuscatedSchemes() {
        for (h in listOf(" JaVaScRiPt:alert(1)", "java\tscript:alert(1)", "java\nscript:x", "&#106;avascript:x", "data:text/html,x", "vbscript:x", "//evil.test", "/rel")) {
            val s = spans("<a href=\"$h\">x</a>").single()
            assertNull(s.link, h)
        }
    }

    @Test fun embeddedTabCrLfCannotHideADangerousScheme() {
        for (h in listOf("java&#9;script:alert(1)", "java&#10;script:x", "java&#13;script:x", "ja\tva\r\nscript:x", "\t javascript:x", "data&#9;:text/html,x")) {
            assertNull(spans("<a href=\"$h\">x</a>").single().link, h)
        }
    }

    @Test fun innerSpacesOfALinkAreKeptAndEndsTrimmed() {
        assertEquals("https://x.test/a b", spans("<a href=\"  https://x.test/a b \">x</a>").single().link)
        assertEquals("https://x.test/ab", spans("<a href=\"https://x.test/a&#9;b\">x</a>").single().link)
        assertNull(spans("<a href=\"java script:x\">x</a>").single().link)
    }

    @Test fun iframeGivesNothing() = assertTrue(spans("<iframe src=\"https://x.test\">t</iframe>").isEmpty())

    @Test fun otherRemovedWithContent() {
        for (t in listOf("style", "object", "template", "noscript", "svg", "math"))
            assertTrue(spans("<$t>t<b>u</b></$t>").isEmpty(), t)
    }

    @Test fun embedIsVoidAndDrawsNothing() = assertTrue(spans("<embed src=\"x.swf\">").isEmpty())

    @Test fun divUnwrapped() = assertEquals("t", spans("<div onclick=\"alert(1)\">t</div>").single().text)

    @Test fun marqueeUnwrapped() = assertEquals("t", spans("<marquee>t</marquee>").single().text)

    @Test fun httpsAndMailtoKept() {
        assertEquals("https://x.test", spans("<a href=\"https://x.test\">x</a>").single().link)
        assertEquals("mailto:a@b.test", spans("<a href=\"mailto:a@b.test\">x</a>").single().link)
    }

    @Test fun noMarkupLeaksIntoText() {
        val t = spans("<b onmouseover=x>hi</b><svg><script>alert(1)</script></svg>").joinToString("") { it.text }
        assertEquals("hi", t)
    }

    @Test fun oneMegabyteIsFast() {
        val html = "<p>Hello <b>bold</b> &amp; <a href=\"https://x.test\">link</a> text</p>\n".repeat(1_000_000 / 70)
        val t0 = System.nanoTime()
        val r = RichTextParser.parse(html, true)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(r.blocks.isNotEmpty())
        assertTrue(ms < 2000, "1MB rich text parse took ${ms}ms")
    }

    private fun timed(html: String, label: String) {
        val t0 = System.nanoTime()
        val r = RichTextParser.parse(html, true)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(r.blocks.isNotEmpty(), label)
        assertTrue(ms < 2000, "$label 1MB parse took ${ms}ms")
    }

    @Test fun oneMegabyteOfBrIsFast() = timed("x<br>".repeat(200_000), "br")

    @Test fun oneMegabyteOfSpansIsFast() = timed("<span>x</span>".repeat(70_000), "span")

    @Test fun deepNestingFailsClosedOrParses() {
        val r = RichTextParser.parse("<b>".repeat(200_000) + "x", true)
        assertTrue(r.blocks.size <= 1)
    }
}
