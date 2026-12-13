package com.trajectorypro.solo.formkit.richtext

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class RichTextParserTest {
    private fun paras(html: String, ws: Boolean = false) =
        RichTextParser.parse(html, ws).blocks.map { it as RichBlock.Para }

    @Test fun boldAndItalic() {
        val spans = paras("<strong>a</strong> <em>b</em>").single().spans
        assertEquals(listOf(Span("a", bold = true), Span(" "), Span("b", italic = true)), spans)
    }

    @Test fun otherInlineStyles() {
        val s = paras("<b>x</b><s>y</s><u>z</u><code>c</code>").single().spans
        assertEquals(listOf(Span("x", bold = true), Span("y", strike = true), Span("z", underline = true), Span("c", code = true)), s)
    }

    @Test fun colorStyle() {
        assertEquals("#ff0000", paras("<span style=\"color: #ff0000\">x</span>").single().spans.single().color)
        assertNull(paras("<span style=\"background-color: red\">x</span>").single().spans.single().color)
        assertEquals("red", paras("<p style=\"color:red\">x</p>").single().spans.single().color)
    }

    @Test fun paragraphsAndBr() {
        val p = paras("<p>one</p><p>two<br>three</p>")
        assertEquals(2, p.size)
        assertEquals("one", p[0].spans.single().text)
        assertEquals("two\nthree", p[1].spans.single().text)
    }

    @Test fun unorderedList() {
        val p = paras("<ul><li>a</li><li>b</li></ul>")
        assertEquals(ParaKind.LI(false, 1, 0), p[0].kind)
        assertEquals(ParaKind.LI(false, 2, 0), p[1].kind)
    }

    @Test fun nestedOrderedNumbering() {
        val p = paras("<ol><li>a<ol><li>x</li><li>y</li></ol></li><li>b</li></ol>")
        assertEquals(
            listOf(
                ParaKind.LI(true, 1, 0) to "a",
                ParaKind.LI(true, 1, 1) to "x",
                ParaKind.LI(true, 2, 1) to "y",
                ParaKind.LI(true, 2, 0) to "b",
            ),
            p.map { it.kind to it.spans.joinToString("") { s -> s.text } },
        )
    }

    @Test fun liWithParagraphKeepsMarker() {
        val p = paras("<ul><li><p>a</p></li></ul>")
        assertEquals(listOf(ParaKind.LI(false, 1, 0) to "a"), p.map { it.kind to it.spans.single().text })
    }

    @Test fun nestedOrderedLiWithParagraphs() {
        val p = paras("<ol>\n<li>\n<p>a</p>\n<ol><li><p>b</p></li></ol></li><li><h3>c</h3></li></ol>")
        assertEquals(
            listOf(
                ParaKind.LI(true, 1, 0) to "a",
                ParaKind.LI(true, 1, 1) to "b",
                ParaKind.LI(true, 2, 0) to "c",
            ),
            p.map { it.kind to it.spans.joinToString("") { s -> s.text } },
        )
    }

    @Test fun textKeepsWhitespace() {
        assertEquals("Line 1\nLine 2   x", paras("Line 1\nLine 2   x", ws = true).single().spans.single().text)
    }

    @Test fun headerCollapsesWhitespace() {
        assertEquals("Line 1 Line 2 x", paras("Line 1\nLine 2   x", ws = false).single().spans.single().text)
    }

    @Test fun headingLevel() {
        assertEquals(ParaKind.H(2), paras("<h2>t</h2>").single().kind)
    }

    @Test fun entitiesDecodeOnce() {
        assertEquals("a & b < c", paras("a &amp; b &lt; c").single().spans.single().text)
        assertEquals("&lt;", paras("&amp;lt;").single().spans.single().text)
    }

    @Test fun ruleQuotePre() {
        val b = RichTextParser.parse("<blockquote>q</blockquote><hr><pre>a\n  b</pre>", false).blocks
        assertEquals(RichBlock.Para(ParaKind.QUOTE, listOf(Span("q"))), b[0])
        assertEquals(RichBlock.Rule, b[1])
        assertEquals(RichBlock.Para(ParaKind.PRE, listOf(Span("a\n  b"))), b[2])
    }

    @Test fun blockSeparatorWhitespaceDropped() {
        assertEquals(2, paras("<p>a</p>\n  <p>b</p>", ws = true).size)
    }
 
    private fun parseSpans(html: String, ids: Set<String> = emptySet()) =
        (RichTextParser.parse(html, false, ids).blocks.single() as RichBlock.Para).spans

    @Test fun dataSizeIsRead() {
        assertEquals(com.trajectorypro.solo.formkit.model.TypeToken.LG, parseSpans("<span data-size=\"lg\">x</span>").single().size)
    }

    @Test fun unknownDataSizeIsIgnored() {
        assertNull(parseSpans("<span data-size=\"huge\">x</span>").single().size)
    }

    // ── Inline size per screen (data-size-tablet, data-size-phone) ──

    private val LG = com.trajectorypro.solo.formkit.model.TypeToken.LG
    private val MD = com.trajectorypro.solo.formkit.model.TypeToken.MD
    private val SM = com.trajectorypro.solo.formkit.model.TypeToken.SM
    private val XL = com.trajectorypro.solo.formkit.model.TypeToken.XL
    private val BASE = com.trajectorypro.solo.formkit.layout.Tier.BASE
    private val TABLET = com.trajectorypro.solo.formkit.layout.Tier.TABLET
    private val PHONE = com.trajectorypro.solo.formkit.layout.Tier.PHONE

    private fun sizesOf(html: String) = parseSpans(html).single().let { s -> listOf(s.sizeAt(BASE), s.sizeAt(TABLET), s.sizeAt(PHONE)) }

    @Test fun allThreeScreensAreRead() {
        val s = parseSpans("<span data-size=\"lg\" data-size-tablet=\"md\" data-size-phone=\"sm\">x</span>").single()
        assertEquals(Span("x", size = LG, sizeTablet = MD, sizePhone = SM), s)
        assertEquals(listOf(LG, MD, SM), sizesOf("<span data-size=\"lg\" data-size-tablet=\"md\" data-size-phone=\"sm\">x</span>"))
    }

    @Test fun desktopOnlyIsUnchangedAndAppliesEverywhere() {
        assertEquals(Span("x", size = LG), parseSpans("<span data-size=\"lg\">x</span>").single())
        assertEquals(listOf(LG, LG, LG), sizesOf("<span data-size=\"lg\">x</span>"))
    }

    @Test fun phoneInheritsTabletThenDesktop() {
        assertEquals(listOf(XL, MD, MD), sizesOf("<span data-size=\"xl\" data-size-tablet=\"md\">x</span>"))
        assertEquals(listOf(XL, XL, SM), sizesOf("<span data-size=\"xl\" data-size-phone=\"sm\">x</span>"))
    }

    @Test fun anOverrideAloneLeavesTheOtherScreensAtTheBlockSize() {
        assertEquals(listOf(null, null, MD), sizesOf("<span data-size-phone=\"md\">x</span>"))
        assertEquals(listOf(null, SM, SM), sizesOf("<span data-size-tablet=\"sm\">x</span>"))
    }

    @Test fun anInvalidScreenValueIsDroppedAndTheOthersKept() {
        assertEquals(listOf(LG, LG, SM), sizesOf("<span data-size=\"lg\" data-size-tablet=\"huge\" data-size-phone=\"sm\">x</span>"))
        assertEquals(listOf(null, null, null), sizesOf("<span data-size=\"a\" data-size-tablet=\"b\" data-size-phone=\"\">x</span>"))
    }

    @Test fun aNestedSpanWinsOnTheScreensItSetsAndInheritsTheRest() {
        // Like the CSS: the inner span's own rule applies where it has one; elsewhere the outer size shows.
        val html = "<span data-size=\"xl\" data-size-tablet=\"lg\"><span data-size-phone=\"sm\">x</span></span>"
        assertEquals(listOf(XL, LG, SM), sizesOf(html))
        val inner = "<span data-size-tablet=\"md\"><span data-size=\"sm\">x</span></span>"
        assertEquals(listOf(SM, SM, SM), sizesOf(inner))
    }

    @Test fun noteLinkWithKnownIdBecomesNote() {
        val s = parseSpans("<a data-note=\"n1\">x</a>", setOf("n1")).single()
        assertEquals("n1", s.note)
        assertNull(s.link)
    }

    @Test fun noteLinkWithUnknownIdIsPlainText() {
        val s = parseSpans("<a data-note=\"n1\">x</a>").single()
        assertNull(s.note)
        assertNull(s.link)
        val t = parseSpans("<a href=\"https://x.y\" data-note=\"n2\">x</a>", setOf("n1")).single()
        assertNull(t.note)
        assertNull(t.link)
    }

    @Test fun noteWinsOverHref() {
        val s = parseSpans("<a href=\"https://x.y\" data-note=\"n1\">x</a>", setOf("n1")).single()
        assertEquals("n1", s.note)
        assertNull(s.link)
    }

    @Test fun webLinkStillWorksAndUnsafeHrefIsPlain() {
        assertEquals("https://x.y", parseSpans("<a href=\"https://x.y\">x</a>").single().link)
        assertNull(parseSpans("<a href=\"javascript:alert(1)\">x</a>").single().link)
    }
}
