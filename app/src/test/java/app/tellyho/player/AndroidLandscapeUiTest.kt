package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w844dp-h390dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidLandscapeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun fullscreenLandscapeKeepsThreeGuideRowsUsableBelowThePinnedPreview() {
        val hour = System.currentTimeMillis() / 3_600_000 * 3_600_000
        val channels = (1..6).map { Channel(id = "$it", sourceId = "tv", key = "$it", name = "Channel $it FHD", epg = "$it", catchupDays = 3) }
        val programmes = channels.associate { "tv:${it.epg}" to listOf(Programme("tv", it.epg, "Programme ${it.key}", hour, hour + 3_600_000)) }
        var played = ""
        compose.setContent { TellyHoTheme { Column(Modifier.fillMaxSize().padding(10.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.width(287.dp).aspectRatio(16f / 9).background(Color.Black), contentAlignment = Alignment.Center) { Text("Pinned video preview", color = Muted) }
                Column { Text("Channel 1 FHD"); Text("Double-tap video to return", color = Muted) }
            }
            GuideScreen(LibraryState(section = Section.Guide, items = channels, programmes = programmes, guideStart = hour), true, {}, { channel, _ -> played = channel.id }, {}, {}, {})
        } } }

        compose.onNodeWithText("Programme 3").assertIsDisplayed()
        val file = File("build/previews/android-guide-landscape.png"); file.parentFile?.mkdirs()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap)); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
        compose.onNodeWithText("Programme 3").performClick()

        assertEquals("3", played)
    }
}
