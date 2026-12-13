package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.LinkColor
import com.trajectorypro.solo.formkit.color.Rgba
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.TypeToken
import kotlin.math.roundToInt

/**
 * The FormKit colour tokens (`form.json`, spec T.1). [surfaceHex] is the same surface as a CSS
 * hex string: the contrast guard reads colours as text (spec T.4 step 4: hex or `rgb()` only).
 */
@Immutable
data class FormColors(
    val surface: Color,
    val text: Color,
    val textMuted: Color,
    val border: Color,
    val accent: Color,
    val accentText: Color,
    val danger: Color,
    val surfaceHex: String,
) {
    companion object {
        val Light = FormColors(
            surface = Color(0xFFFFFFFF),
            text = Color(0xFF0F172A),
            textMuted = Color(0xFF64748B),
            border = Color(0xFFD1D5DB),
            accent = Color(0xFF3B82F6),
            accentText = Color(0xFFFFFFFF),
            danger = Color(0xFFDC2626),
            surfaceHex = "#ffffff",
        )

        val Dark = FormColors(
            surface = Color(0xFF0F172A),
            text = Color(0xFFF1F5F9),
            textMuted = Color(0xFF94A3B8),
            border = Color(0xFF334155),
            accent = Color(0xFF3B82F6),
            accentText = Color(0xFFFFFFFF),
            danger = Color(0xFFF87171),
            surfaceHex = "#0f172a",
        )
    }
}

/** The colours in use. Defaults to [FormColors.Light] outside a [FormTheme]. */
val LocalFormColors = staticCompositionLocalOf { FormColors.Light }

/**
 * The link colour (spec T.6): [accent] when it reads at 4.5:1 on [surface], else accent mixed toward
 * [text] in OKLab in tenths until it does, else [text]. Same rule and rounding as the web's
 * `linkColor` ([LinkColor]); alpha is ignored, theme colours are opaque.
 */
fun linkColor(accent: Color, text: Color, surface: Color): Color =
    LinkColor.of(accent.rgba(), text.rgba(), surface.rgba()).let { Color(CssColor.toArgb(it)) }

private fun Color.rgba(): Rgba = Rgba((red * 255).roundToInt(), (green * 255).roundToInt(), (blue * 255).roundToInt(), 1.0)

/** Type scale in sp (spec T.1): 1 rem = 16 sp, so the system font scale applies (spec T.3). */
fun TypeToken.sp(): TextUnit = when (this) {
    TypeToken.XS -> 12.sp
    TypeToken.SM -> 14.sp
    TypeToken.MD -> 16.sp
    TypeToken.LG -> 18.sp
    TypeToken.XL -> 24.sp
    TypeToken.XL2 -> 32.sp
    TypeToken.XL3 -> 40.sp
}

/** Spacing in dp (spec L.8, P.2): spacing does not follow the font scale. */
fun SpaceToken.dp(): Dp = when (this) {
    SpaceToken.NONE -> 0.dp
    SpaceToken.XS -> 4.dp
    SpaceToken.SM -> 8.dp
    SpaceToken.MD -> 16.dp
    SpaceToken.LG -> 24.dp
    SpaceToken.XL -> 40.dp
}

/** Fixed metrics of spec L.8. */
object FormMetrics {
    /** Minimum touch target of controls, options and buttons; never reduced. */
    val TouchTarget = 44.dp
    val ControlRadius = 6.dp
    val ControlPaddingY = 8.dp
    val ControlPaddingX = 12.dp

    /** Text line-length cap, in `ch` of the block's own font. */
    const val TEXT_MEASURE_CH = 70f
    const val LINE_HEIGHT_BODY = 1.4f
    const val LINE_HEIGHT_HEADING = 1.2f
}

/** Light or dark FormKit colours for [content]. Solo has no theme API, so there is no Pilot bridge (spec T.2). */
@Composable
fun FormTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFormColors provides if (dark) FormColors.Dark else FormColors.Light, content = content)
}
