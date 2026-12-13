package com.trajectorypro.solo.formkit.richtext

import com.trajectorypro.solo.formkit.model.TypeToken
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Allow-list sanitiser (spec R.1) from authored HTML to a neutral span model.
 *
 * Nothing is ever re-serialised: the jsoup tree is walked and only text, the allow-listed tags'
 * meaning, `href` (http/https/mailto) and the `color` style declaration are carried over, so there is
 * no markup left for a mutation-XSS trick to survive in. Any failure returns an empty result.
 */
object RichTextParser {
    private val DROP_WITH_CONTENT = setOf("script", "style", "iframe", "object", "embed", "template", "noscript", "svg", "math")
    private val ALLOWED_SCHEMES = setOf("http", "https", "mailto")
    private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
    private val WS_RUN = Regex("[ \\t\\n\\r\\u000C]+")

    fun parse(html: String, preserveWhitespace: Boolean, noteIds: Set<String> = emptySet()): RichText = try {
        val body = Jsoup.parseBodyFragment(html).body()
        val w = Walker(preserveWhitespace, noteIds)
        w.children(body, Style(), Ctx())
        w.flush()
        RichText(w.out.toList())
    } catch (_: Exception) {
        RichText(emptyList())
    } catch (_: StackOverflowError) {
        RichText(emptyList())
    }

    private data class Style(
        val bold: Boolean = false, val italic: Boolean = false, val strike: Boolean = false,
        val underline: Boolean = false, val code: Boolean = false, val link: String? = null,
        val color: String? = null,
        val size: TypeToken? = null, val note: String? = null,
        val sizeTablet: TypeToken? = null, val sizePhone: TypeToken? = null,
    ) {
        /**
         * The style inside an element carrying [desktop], [tablet] and [phone] (each already checked;
         * null when absent). The element's own value wins on each screen (phone ?? tablet ?? desktop),
         * and a screen it sets nothing for keeps this style's value, as the CSS does for a nested span.
         * Tablet/phone are stored only where they differ from the screen above, so a desktop-only span
         * stays `Span(size = …)`.
         */
        fun withSizes(desktop: TypeToken?, tablet: TypeToken?, phone: TypeToken?): Style {
            if (desktop == null && tablet == null && phone == null) return this
            val d = desktop ?: size
            val t = tablet ?: desktop ?: (sizeTablet ?: size)
            val p = phone ?: tablet ?: desktop ?: (sizePhone ?: sizeTablet ?: size)
            return copy(size = d, sizeTablet = t.takeIf { it != d }, sizePhone = p.takeIf { it != t })
        }
    }

    /** Block context: the kind a paragraph gets when none is opened explicitly, list depth, and pre. */
    private data class Ctx(val base: ParaKind = ParaKind.P, val listDepth: Int = 0, val inPre: Boolean = false)

    private class Walker(val preserve: Boolean, val noteIds: Set<String>) {
        val out = ArrayList<RichBlock>()
        private val buf = ArrayList<Span>()
        private var kind: ParaKind? = null
        private var implicitKind: ParaKind = ParaKind.P

        fun flush() {
            val k = kind ?: implicitKind
            val explicit = kind != null
            kind = null
            if (buf.isEmpty()) return
            val keepWs = preserve || k == ParaKind.PRE
            val spans = if (keepWs) merge(buf) else normalize(buf)
            buf.clear()
            if (spans.isEmpty()) return
            // Whitespace between block elements ("</p>\n<p>") is not a paragraph of its own.
            if (!explicit && spans.all { it.text.isBlank() }) return
            out.add(RichBlock.Para(k, spans))
        }

        private fun open(k: ParaKind, ctx: Ctx) {
            // A list item whose first content is a block child (<li><p>..</p></li>) hands its marker to that child.
            val pending = kind as? ParaKind.LI
            if (pending != null && buf.all { it.text.isBlank() }) buf.clear()
            val carry = if (pending != null && buf.isEmpty() && k !is ParaKind.LI) pending else null
            flush()
            kind = carry ?: k
            implicitKind = ctx.base
        }

        fun children(parent: Node, st: Style, ctx: Ctx) {
            var listNo = 0
            for (n in parent.childNodes()) {
                if (n is TextNode) {
                    text(n.wholeText, st, ctx)
                } else if (n is Element) {
                    if (n.normalName() == "li") listNo++
                    element(n, st, ctx, listNo)
                }
            }
        }

        private fun text(raw: String, st: Style, ctx: Ctx) {
            if (raw.isEmpty()) return
            implicitKind = ctx.base
            val t = if (preserve || ctx.inPre) raw.replace("\r\n", "\n").replace('\r', '\n') else WS_RUN.replace(raw, " ")
            buf.add(span(t, st))
        }

        private fun span(t: String, s: Style) =
            Span(t, s.bold, s.italic, s.strike, s.underline, s.code, s.link, s.color, s.size, s.note, s.sizeTablet, s.sizePhone)

        private fun element(e: Element, parent: Style, ctx: Ctx, listNo: Int) {
            val tag = e.normalName()
            if (tag in DROP_WITH_CONTENT) return
            var st = parent
            when (tag) {
                "strong", "b" -> st = st.copy(bold = true)
                "em", "i" -> st = st.copy(italic = true)
                "s" -> st = st.copy(strike = true)
                "u" -> st = st.copy(underline = true)
                "code" -> st = st.copy(code = true)
                "a" -> st = if (e.hasAttr("data-note")) {
                    val id = e.attr("data-note")
                    st.copy(note = if (id in noteIds) id else null, link = null)
                } else {
                    st.copy(link = safeHref(e.attr("href")))
                }
            }
            // Inline size per screen: each attribute is checked on its own (a value outside the seven
            // steps is ignored, the others kept).
            st = st.withSizes(sizeAttr(e, "data-size"), sizeAttr(e, "data-size-tablet"), sizeAttr(e, "data-size-phone"))
            // The colour declaration is honoured on any element.
            styleColor(e.attr("style"))?.let { st = st.copy(color = it) }

            when (tag) {
                "br" -> { implicitKind = ctx.base; buf.add(span("\n", st)) }
                "hr" -> { flush(); out.add(RichBlock.Rule) }
                "p" -> block(e, st, ctx, if (ctx.base == ParaKind.QUOTE) ParaKind.QUOTE else ParaKind.P)
                "h1", "h2", "h3", "h4", "h5", "h6" -> block(e, st, ctx, ParaKind.H(tag[1] - '0'))
                "blockquote" -> {
                    flush()
                    children(e, st, ctx.copy(base = ParaKind.QUOTE))
                    flush()
                }
                "pre" -> {
                    open(ParaKind.PRE, ctx)
                    children(e, st, ctx.copy(inPre = true))
                    flush()
                }
                "ul", "ol" -> {
                    flush()
                    children(e, st, ctx.copy(listDepth = ctx.listDepth + 1))
                    flush()
                }
                "li" -> {
                    val ordered = e.parent()?.normalName() == "ol"
                    // Depth counts enclosing lists minus one: a top-level list item is 0.
                    open(ParaKind.LI(ordered, listNo, (ctx.listDepth - 1).coerceAtLeast(0)), ctx)
                    children(e, st, ctx)
                    flush()
                }
                "div", "table", "tr", "section", "article", "header", "footer", "dl", "dd", "dt", "figure" -> {
                    flush()
                    children(e, st, ctx)
                    flush()
                }
                else -> children(e, st, ctx) // span and unknown elements unwrap to their text
            }
        }

        private fun block(e: Element, st: Style, ctx: Ctx, k: ParaKind) {
            open(k, ctx)
            children(e, st, ctx)
            flush()
        }

        /** Linear merge of adjacent same-style spans (a StringBuilder per run, never repeated concatenation). */
        private fun merge(spans: List<Span>): List<Span> {
            val r = ArrayList<Span>()
            var proto: Span? = null
            val sb = StringBuilder()
            for (s in spans) {
                if (s.text.isEmpty()) continue
                if (proto != null && proto.copy(text = "") == s.copy(text = "")) {
                    sb.append(s.text)
                } else {
                    if (proto != null) r.add(proto.copy(text = sb.toString()))
                    proto = s
                    sb.setLength(0)
                    sb.append(s.text)
                }
            }
            if (proto != null) r.add(proto.copy(text = sb.toString()))
            return r
        }

        /** HTML whitespace collapsing across span boundaries and around forced line breaks. */
        private fun normalize(spans: List<Span>): List<Span> {
            val r = ArrayList<Span>()
            var atStart = true // previous output ended with whitespace, a break, or nothing
            for (s in spans) {
                if (s.text == "\n") {
                    trimTrailing(r)
                    r.add(s)
                    atStart = true
                    continue
                }
                var t = s.text
                if (atStart) t = t.trimStart(' ')
                if (t.isEmpty()) continue
                r.add(s.copy(text = t))
                atStart = t.endsWith(' ')
            }
            trimTrailing(r)
            return merge(r)
        }

        private fun trimTrailing(r: ArrayList<Span>) {
            while (r.isNotEmpty()) {
                val l = r.last()
                if (l.text == "\n") return
                val t = l.text.trimEnd(' ')
                if (t.isEmpty()) r.removeAt(r.size - 1) else { r[r.size - 1] = l.copy(text = t); return }
            }
        }
    }

    private fun sizeAttr(e: Element, name: String): TypeToken? =
        if (e.hasAttr(name)) TypeToken.fromKey(e.attr(name)) else null

    internal fun safeHref(raw: String): String? {
        // Like a browser: trim leading/trailing C0 controls and spaces, and drop tab/CR/LF anywhere. Inner
        // spaces stay, so a malformed link is not silently rewritten (a space in a scheme is no scheme).
        val cleaned = raw.trim { it.code <= 0x20 }.filterNot { it == '\t' || it == '\r' || it == '\n' }
        val scheme = SCHEME.find(cleaned)?.groupValues?.get(1)?.lowercase() ?: return null
        return if (scheme in ALLOWED_SCHEMES) cleaned else null
    }

    internal fun styleColor(style: String): String? {
        if (style.isBlank()) return null
        var found: String? = null
        for (decl in style.split(';')) {
            val i = decl.indexOf(':')
            if (i < 0) continue
            if (decl.substring(0, i).trim().equals("color", ignoreCase = true)) {
                val v = decl.substring(i + 1).trim()
                val lower = v.lowercase()
                if (v.isNotEmpty() && v.length <= 64 && "url(" !in lower && "expression" !in lower && '\\' !in v) found = v
            }
        }
        return found
    }
}
