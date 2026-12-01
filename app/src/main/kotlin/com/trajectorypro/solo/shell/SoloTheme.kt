package com.trajectorypro.solo.shell

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.trajectorypro.solo.formkit.ui.FormTheme
import com.trajectorypro.solo.settings.Settings
import com.trajectorypro.solo.settings.Theme

/**
 * Material light or dark from [Settings.theme] (the system's setting for `SYSTEM`), the text size scaled by
 * [Settings.textScale] on top of the system font scale, and FormKit in the same light or dark.
 */
@Composable
fun SoloTheme(settings: Settings, content: @Composable () -> Unit) {
    val dark = when (settings.theme) {
        Theme.SYSTEM -> isSystemInDarkTheme()
        Theme.LIGHT -> false
        Theme.DARK -> true
    }
    val density = LocalDensity.current
    val scaled = Density(density.density, density.fontScale * settings.textScale)
    CompositionLocalProvider(LocalDensity provides scaled) {
        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            FormTheme(dark = dark, content = content)
        }
    }
}
