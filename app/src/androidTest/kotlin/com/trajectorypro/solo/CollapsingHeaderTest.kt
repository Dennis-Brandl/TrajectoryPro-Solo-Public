package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.run.CollapsingHeader
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** FW-M1: while the header is hidden (keyboard up in a short window), the first drag scrolls the content. */
@RunWith(AndroidJUnit4::class)
class CollapsingHeaderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aHiddenHeaderDoesNotSwallowTheFirstDrag() {
        lateinit var scroll: ScrollState
        compose.setContent {
            scroll = rememberScrollState()
            Box(Modifier.fillMaxWidth().height(300.dp)) {
                CollapsingHeader(
                    collapsible = true,
                    hidden = true,
                    resetKey = null,
                    header = { Box(Modifier.fillMaxWidth().height(200.dp)) },
                    content = {
                        Column(Modifier.fillMaxSize().testTag("body").verticalScroll(scroll)) {
                            Box(Modifier.fillMaxWidth().height(2000.dp))
                        }
                    },
                )
            }
        }
        compose.waitForIdle()
        // A drag shorter than the (hidden) header: before the fix it only "collapsed" the already-hidden header.
        compose.onNodeWithTag("body").performTouchInput {
            down(center)
            moveBy(Offset(0f, -100.dp.toPx()), delayMillis = 50)
            moveBy(Offset(0f, -50.dp.toPx()), delayMillis = 50)
            up()
        }
        compose.waitForIdle()
        assertTrue("content scrolled ${scroll.value} px on the first drag", scroll.value > 0)
    }
}
