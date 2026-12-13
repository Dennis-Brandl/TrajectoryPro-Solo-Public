package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.richtext.ParaKind
import com.trajectorypro.solo.formkit.richtext.RichBlock
import com.trajectorypro.solo.formkit.richtext.RichText
import com.trajectorypro.solo.formkit.richtext.Span

/** A run of paragraphs drawn as one text, or a rule (`<hr>`) between runs. */
sealed interface RichSegment {
    data class Text(val text: AnnotatedString) : RichSegment
    data object Rule : RichSegment
}

/**
 * Maps [RichText] to annotated strings (spec R.1). Every span carries an explicit colour: its
 * authored colour after [guard] (spec T.4: a dropped colour leaves the text and its other styling),
 * else [baseColor], the block's own (guarded) colour or the theme text colour. A sized span takes
 * [sizeOf] its token on [tier] (spec R.1 inline size, per screen like the block's size). Web links become [LinkAnnotation.Url] (the parser has
 * already dropped every scheme but http, https and mailto); note links, which the parser keeps only
 * for a known note id, become [LinkAnnotation.Clickable] tagged `note:<id>` that call [openNote].
 * Both are underlined in [linkColor] unless the author coloured the text (spec T.6). [style] is the
 * block's text style; with it, a paragraph holding a larger sized span gets a taller line.
 */
fun RichText.toSegments(
    guard: (String?) -> Color?,
    baseColor: Color,
    linkColor: Color,
    sizeOf: (TypeToken) -> TextUnit,
    openNote: (String) -> Unit,
    style: TextStyle? = null,
    tier: Tier = Tier.BASE,
): List<RichSegment> {
    val look = Look(guard, baseColor, linkColor, sizeOf, openNote, style, tier)
    val out = ArrayList<RichSegment>()
    var pending = ArrayList<RichBlock.Para>()
    fun flush() {
        if (pending.isNotEmpty()) out.add(RichSegment.Text(paragraphs(pending, look)))
        pending = ArrayList()
    }
    for (b in blocks) when (b) {
        is RichBlock.Para -> pending.add(b)
        RichBlock.Rule -> { flush(); out.add(RichSegment.Rule) }
    }
    flush()
    return out
}

// Browser default heading sizes inside rich content, relative to the block's own size.
private fun headingEm(level: Int) = when (level) {
    1 -> 2f
    2 -> 1.5f
    3 -> 1.17f
    4 -> 1f
    5 -> 0.83f
    else -> 0.67f
}

private const val LIST_INDENT_EM = 1.5f

/** What [toSegments] draws with. */
private class Look(
    val guard: (String?) -> Color?,
    val baseColor: Color,
    val linkColor: Color,
    val sizeOf: (TypeToken) -> TextUnit,
    val openNote: (String) -> Unit,
    val style: TextStyle?,
    /** The screen the form is drawn for: picks each span's inline size (spec R.1). */
    val tier: Tier,
) {
    /**
     * A paragraph holding a span larger than the block's font gets the block's line height (in em)
     * of that larger size, so the big text has room as a CSS line box would give it. Compose's line
     * height is per paragraph, not per line: every line of that paragraph grows. `Unspecified` keeps
     * the block's own line height.
     */
    fun lineHeightOf(spans: List<Span>): TextUnit {
        val base = style?.fontSize ?: return TextUnit.Unspecified
        val factor = style.lineHeight
        if (!base.isSp || !factor.isEm) return TextUnit.Unspecified
        val largest = spans.mapNotNull { s -> s.sizeAt(tier)?.let(sizeOf)?.takeIf { it.isSp }?.value }.maxOrNull()
        if (largest == null || largest <= base.value) return TextUnit.Unspecified
        return (largest * factor.value).sp
    }
}

private fun paragraphs(paras: List<RichBlock.Para>, look: Look): AnnotatedString = buildAnnotatedString {
    val baseColor = look.baseColor
    for (p in paras) {
        val kind = p.kind
        val lineHeight = look.lineHeightOf(p.spans)
        val paraStyle = when (kind) {
            is ParaKind.LI -> {
                val start = (kind.depth * LIST_INDENT_EM)
                ParagraphStyle(
                    textIndent = TextIndent(firstLine = start.em, restLine = (start + LIST_INDENT_EM).em),
                    lineHeight = lineHeight,
                )
            }
            else -> ParagraphStyle(lineHeight = lineHeight)
        }
        val blockStyle = when (kind) {
            is ParaKind.H -> SpanStyle(fontSize = headingEm(kind.level).em, fontWeight = FontWeight.Bold)
            ParaKind.PRE -> SpanStyle(fontFamily = FontFamily.Monospace)
            else -> null
        }
        withStyle(paraStyle) {
            if (blockStyle != null) pushStyle(blockStyle)
            if (kind is ParaKind.LI) {
                withStyle(SpanStyle(color = baseColor)) { append(if (kind.ordered) "${kind.number}. " else "• ") }
            }
            for (s in p.spans) span(s, look)
            if (blockStyle != null) pop()
        }
    }
}

private fun AnnotatedString.Builder.span(s: Span, look: Look) {
    val decorations = listOfNotNull(
        TextDecoration.LineThrough.takeIf { s.strike },
        TextDecoration.Underline.takeIf { s.underline },
    )
    val authored = s.color?.let(look.guard)
    val style = SpanStyle(
        color = authored ?: look.baseColor,
        fontSize = s.sizeAt(look.tier)?.let(look.sizeOf) ?: TextUnit.Unspecified,
        fontWeight = if (s.bold) FontWeight.Bold else null,
        fontStyle = if (s.italic) FontStyle.Italic else null,
        fontFamily = if (s.code) FontFamily.Monospace else null,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
    )
    // A link keeps an authored colour; otherwise it takes the link colour. It is always underlined.
    val linkColor = authored ?: look.linkColor
    val linkStyles = TextLinkStyles(style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    val note = s.note
    val link = when {
        note != null -> LinkAnnotation.Clickable(tag = "note:$note", styles = linkStyles) { look.openNote(note) }
        s.link != null -> LinkAnnotation.Url(s.link!!, linkStyles)
        else -> null
    }
    if (link != null) {
        withLink(link) { withStyle(style.copy(color = linkColor)) { append(s.text) } }
    } else {
        withStyle(style) { append(s.text) }
    }
}

/**
 * Draws [rich] in [style]. [baseColor] is the colour of text without an authored span colour.
 * [modifier] goes on the root, which is the text itself when there is no rule.
 */
@Composable
fun RichTextView(
    rich: RichText,
    style: TextStyle,
    baseColor: Color,
    modifier: Modifier = Modifier,
) {
    val env = LocalFormEnv.current
    val colors = env.colors
    val segments = remember(rich, env, baseColor, style) {
        rich.toSegments(env::authoredColor, baseColor, env.linkColor, { it.sp() }, env.openNote, style, env.tier)
    }
    val drawStyle = style.copy(color = baseColor)
    when {
        segments.isEmpty() -> Box(modifier)
        segments.size == 1 && segments[0] is RichSegment.Text ->
            BasicText((segments[0] as RichSegment.Text).text, modifier, drawStyle)
        else -> Column(modifier) {
            for (seg in segments) when (seg) {
                is RichSegment.Text -> BasicText(seg.text, Modifier.fillMaxWidth(), drawStyle)
                RichSegment.Rule -> Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
            }
        }
    }
}
