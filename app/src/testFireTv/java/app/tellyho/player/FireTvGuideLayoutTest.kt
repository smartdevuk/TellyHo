package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvGuideLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val preview = mutableStateOf(false)
    private val session = FireTvGuideSession()

    private fun press(code: Int) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val time = SystemClock.uptimeMillis()
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_DOWN, time))
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_UP, time, 50))
    }

    private fun capture(name: String) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val file = File("build/previews/fire-tv-guide-$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun guideToolsAndTheActiveGroupRemainVisibleInBothGuideSizes() {
        val groups = (1..100).map { "Regional television · $it" }
        val channels = listOf("North Star", "Pacific Sport", "Vista", "World Report", "Arc Cinema", "Wild Planet",
            "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena").mapIndexed { i, name ->
            Channel(id = "demo$i", sourceId = "demo", key = "$i", name = name, category = groups[80],
                epg = "epg$i", catchupDays = if (i % 2 == 0) 5 else 0, favourite = i == 1)
        }
        val now = System.currentTimeMillis()
        val hour = now / 3_600_000L * 3_600_000L
        val titles = listOf("After Dark", "Championship semi-final", "Weekend away", "Around the world in sixty minutes",
            "The long way home", "Mountains of the Moon", "Live at the pier", "Custom classics",
            "Beyond the Milky Way", "Opening night", "The secret life of bees", "Final whistle")
        val programmes = channels.mapIndexed { index, channel ->
            val duration = listOf(30L, 60L, 45L, 90L)[index % 4] * 60_000
            "demo:${channel.epg}" to (0..8).map { offset ->
                val start = hour + duration * offset
                Programme("demo", channel.epg, titles[(index + offset) % titles.size], start, start + duration)
            }
        }.toMap()
        val library = LibraryState(section = Section.Guide, items = channels, categories = groups,
            filters = Filters(favourites = false, category = groups[80]), guideStart = hour, programmes = programmes)
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                Box(Modifier.fillMaxSize().padding(start = if (preview.value) 68.dp else 10.dp, end = 10.dp,
                    top = if (preview.value) 165.dp else 10.dp, bottom = 10.dp)) {
                    GuideScreen(library, preview.value, {}, { _, _ -> error("Unexpected tune") }, {}, {}, {},
                        playingId = channels.first().id, tvSession = session, returnToVideo = {})
                }
            }
        }
        compose.onNodeWithContentDescription(channels.first().name).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val grid = compose.onNodeWithContentDescription("TV guide grid").fetchSemanticsNode()
        assertTrue(grid.size.height > 400)
        compose.onNodeWithText("Guide tools").assertIsDisplayed()
        capture("channels")
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Guide tools").assertIsFocused()
        capture("tools")
        press(KeyEvent.KEYCODE_MENU)
        compose.runOnIdle { preview.value = true }
        compose.onNodeWithText("Hold ←  Channels").assertIsDisplayed()
        compose.onNodeWithText("Guide tools").assertIsDisplayed()
        press(KeyEvent.KEYCODE_MENU)
        repeat(6) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        val next = compose.onNodeWithText(groups[81]).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(next.size.height.toFloat(), next.boundsInRoot.height, 1f)
        capture("groups")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { assertEquals(channels[1].id, session.highlighted?.first?.id) }
    }
}
