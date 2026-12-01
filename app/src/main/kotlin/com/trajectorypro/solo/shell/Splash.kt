package com.trajectorypro.solo.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.R
import com.trajectorypro.solo.about.AppInfo

/** The picture's own edge colour, so it sits on the screen without a frame. */
private val SPLASH_BACKGROUND = Color(0xFF02102A)
private val SPLASH_TEXT = Color(0xFFDDE3F0)

/**
 * The start-up screen ("Trajectory Pro · Mission Solo") with the version, copyright and licence. It lies over the
 * app, which loads underneath, takes every touch while it shows, and stays until [onContinue] (the Continue button).
 */
@Composable
fun SplashScreen(versionLine: String, onContinue: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(SPLASH_BACKGROUND)
            .pointerInput(Unit) { detectTapGestures {} } // takes the touches; not clickable, so its lines stay separate
            .testTag("splash"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painterResource(R.drawable.splash_mission_solo),
                contentDescription = "Trajectory Pro Mission Solo",
                contentScale = ContentScale.Fit,
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            SplashLine(versionLine, "splash-version", MaterialTheme.typography.titleMedium)
            SplashLine(AppInfo.COPYRIGHT, "splash-copyright")
            SplashLine(AppInfo.LICENSE, "splash-license")
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onContinue,
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = SPLASH_BACKGROUND),
                modifier = Modifier.widthIn(min = 160.dp).testTag("splash-continue"),
            ) { Text("Continue") }
        }
    }
}

@Composable
private fun SplashLine(text: String, tag: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium) {
    Text(text, Modifier.padding(vertical = 2.dp).testTag(tag), color = SPLASH_TEXT, style = style, textAlign = TextAlign.Center)
}
