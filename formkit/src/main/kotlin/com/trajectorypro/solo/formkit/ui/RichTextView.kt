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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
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
 * else [baseColor], the block's own (guarded) colour or the theme text colour. Links become
 * [LinkAnnotation.Url]; the parser has already dropped every scheme but http, https and mailto.
 */
fun RichText.toSegments(guard: (String?) -> Color?, baseColor: Color, linkColor: Color): List<RichSegment> {
    val out = ArrayList<RichSegment>()
    var pending = ArrayList<RichBlock.Para>()
    fun flush() {
        if (pending.isNotEmpty()) out.add(RichSegment.Text(paragraphs(pending, guard, baseColor, linkColor)))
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

private fun paragraphs(
    paras: List<RichBlock.Para>,
    guard: (String?) -> Color?,
    baseColor: Color,
    linkColor: Color,
): AnnotatedString = buildAnnotatedString {
    for (p in paras) {
        val kind = p.kind
        val paraStyle = when (kind) {
            is ParaKind.LI -> {
                val start = (kind.depth * LIST_INDENT_EM)
                ParagraphStyle(textIndent = TextIndent(firstLine = start.em, restLine = (start + LIST_INDENT_EM).em))
            }
            else -> ParagraphStyle()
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
            for (s in p.spans) span(s, guard, baseColor, linkColor)
            if (blockStyle != null) pop()
        }
    }
}

private fun AnnotatedString.Builder.span(s: Span, guard: (String?) -> Color?, baseColor: Color, linkColor: Color) {
    val decorations = listOfNotNull(
        TextDecoration.LineThrough.takeIf { s.strike },
        TextDecoration.Underline.takeIf { s.underline },
    )
    val authored = s.color?.let(guard)
    val style = SpanStyle(
        color = authored ?: baseColor,
        fontWeight = if (s.bold) FontWeight.Bold else null,
        fontStyle = if (s.italic) FontStyle.Italic else null,
        fontFamily = if (s.code) FontFamily.Monospace else null,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
    )
    if (s.link != null) {
        // A link keeps an authored colour; otherwise it takes the accent and is underlined.
        val linkStyle = SpanStyle(color = authored ?: linkColor, textDecoration = TextDecoration.Underline)
        withLink(LinkAnnotation.Url(s.link!!, TextLinkStyles(style = linkStyle))) {
            withStyle(style.copy(color = authored ?: linkColor)) { append(s.text) }
        }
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
    val segments = remember(rich, env, baseColor) {
        rich.toSegments(env::authoredColor, baseColor, colors.accent)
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
