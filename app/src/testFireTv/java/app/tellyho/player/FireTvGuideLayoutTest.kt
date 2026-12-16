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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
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
    private val narrow = mutableStateOf(false)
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
        val groups = (1..232).map { "Regional television · $it" }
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
        val starred = channels.single { it.favourite }
        val saved = Favourite(sourceId = starred.sourceId, name = starred.name, epg = starred.epg, preferredKey = starred.key,
            quality = "HD", catchup = false, order = 0, itemId = starred.id, channel = starred)
        val library = LibraryState(section = Section.Guide, items = channels, categories = groups,
            favourites = listOf(saved, saved.copy(id = "extra", itemId = channels[2].id, channel = channels[2])),
            filters = Filters(favourites = false, category = groups[80]), guideStart = hour, programmes = programmes)
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                Box(Modifier.fillMaxSize().padding(start = when {
                    narrow.value -> 395.dp
                    preview.value -> 10.dp
                    else -> 10.dp
                }, end = 10.dp, top = if (preview.value) 155.dp else 10.dp, bottom = 10.dp)) {
                    GuideScreen(library, preview.value, {}, { _, _ -> error("Unexpected tune") }, {}, {}, {},
                        playingId = channels.first().id, tvSession = session, returnToVideo = {}, setupFavourites = {})
                }
            }
        }
        compose.onNodeWithContentDescription(channels.first().name).assertIsFocused()
        compose.onNodeWithText("Hold Select  ·  Favourite").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        val hint = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Hold Select  ·  Unfavourite").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(hint) }
        assertTrue(!hint.single().hasVisualOverflow && !hint.single().isLineEllipsized(0))
        capture("favourites")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val grid = compose.onNodeWithContentDescription("TV guide grid").fetchSemanticsNode()
        assertTrue(grid.size.height > 400)
        val timeline = compose.onNodeWithContentDescription("Guide timeline").fetchSemanticsNode()
        val range = timeline.config[androidx.compose.ui.semantics.SemanticsProperties.HorizontalScrollAxisRange]
        val span = timeline.size.width * 48f * 60 / (range.maxValue() + timeline.size.width)
        assertTrue("Guide spans $span minutes", span in 116f..135f)
        compose.onNodeWithText("Quick menu").assertIsDisplayed()
        capture("channels")
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assertIsFocused()
        compose.onNodeWithText("Set up favourites").assertIsDisplayed()
        capture("tools")
        press(KeyEvent.KEYCODE_MENU)
        compose.runOnIdle { preview.value = true }
        compose.onNodeWithText("← Channels  ·  Hold for past").assertIsDisplayed()
        compose.onNodeWithText("Quick menu").assertIsDisplayed()
        val eighth = compose.onNodeWithContentDescription(channels[7].name).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(eighth.size.height.toFloat(), eighth.boundsInRoot.height, 1f)
        capture("preview")
        compose.runOnIdle { narrow.value = true }
        compose.onNodeWithText("Quick menu").assertIsDisplayed()
        compose.onNodeWithText("Favourites").assertIsDisplayed()
        compose.onNodeWithText("Catch-up").assertIsDisplayed()
        capture("narrow")
        compose.runOnIdle { narrow.value = false }
        press(KeyEvent.KEYCODE_MENU)
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        capture("compact-filters")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        val next = compose.onNodeWithText(groups[81]).assertIsDisplayed().fetchSemanticsNode()
        compose.onNodeWithText("82 / 232").assertIsDisplayed()
        assertEquals(next.size.height.toFloat(), next.boundsInRoot.height, 1f)
        capture("groups")
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        compose.onNodeWithContentDescription("Channel groups").assert(!hasStateDescription(groups[81]))
        press(KeyEvent.KEYCODE_MEDIA_REWIND)
        compose.onNodeWithContentDescription("Channel groups").assert(hasStateDescription(groups[81]))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { assertEquals(channels[1].id, session.highlighted?.first?.id) }
    }
}
