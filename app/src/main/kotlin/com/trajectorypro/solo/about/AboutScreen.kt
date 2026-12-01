package com.trajectorypro.solo.about

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** The open-source components inside the app and their licences (About). */
internal val COMPONENTS = listOf(
    "Android Jetpack: Compose, Room, Navigation, Media3, Biometric, DataStore, JavaScriptEngine (Apache License 2.0)",
    "Kotlin, kotlinx.coroutines, kotlinx.serialization (Apache License 2.0)",
    "Coil and OkHttp, for pictures (Apache License 2.0)",
    "jsoup, for formatted text (MIT License)",
    "QuickJS (MIT License) through quickjs-kt (Apache License 2.0), for scripts on devices without Android's script sandbox",
)

/** About (Home's ⓘ): name, version, copyright, licence and the open-source components. */
@Composable
fun AboutScreen(versionLine: String, onBack: () -> Unit) {
    InfoPage("About", "about", onBack) {
        Text(AppInfo.NAME, style = MaterialTheme.typography.headlineSmall)
        Para(versionLine, Modifier.testTag("about-version"))
        Para("Runs TrajectoryPro workflows step by step on this device. Everything you enter stays on this device.")
        Heading("Copyright and licence")
        Para(AppInfo.COPYRIGHT, Modifier.testTag("about-copyright"))
        Para(
            "${AppInfo.LICENSE} (the \"License\"); you may not use this app except in compliance with the License. " +
                "Unless required by applicable law or agreed to in writing, software distributed under the License is " +
                "distributed on an \"AS IS\" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or " +
                "implied. See the License for the specific language governing permissions and limitations under the License.",
            Modifier.testTag("about-license"),
        )
        LinkButton("Read the licence", AppInfo.LICENSE_URL, "about-license-open")
        Heading("Built with")
        COMPONENTS.forEach { Bullet(it) }
    }
}
