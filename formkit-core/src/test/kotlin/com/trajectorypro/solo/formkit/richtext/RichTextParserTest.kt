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
}
