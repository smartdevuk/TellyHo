package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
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
@OptIn(ExperimentalTestApi::class)
class FireTvOverlayLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val channels = listOf("North Star", "Pacific Sport", "Vista", "World Report", "Arc Cinema", "Wild Planet",
        "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena", "Coastal Discovery HD")
        .mapIndexed { i, name -> Channel(id = "demo$i", sourceId = "demo", key = "$i", epg = "tv$i", name = name) }
    private val now = System.currentTimeMillis()
    private val programmes = listOf("After Dark · Inside the Northern Lights", "Championship semi-final", "Weekend away",
        "Around the world in sixty minutes", "The long way home", "Mountains of the Moon", "Live at the pier",
        "Custom classics", "Beyond the Milky Way", "Opening night", "The secret life of bees", "Final whistle",
        "An expedition to the islands at the edge of the world").mapIndexed { i, title ->
        "demo:tv$i" to listOf(Programme("demo", "tv$i", title, now - (i + 1) * 200_000L, now + 1_100_000L))
    }.toMap()

    private fun show(overlay: @Composable () -> Unit) {
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    Image(painterResource(R.drawable.home_signal), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    overlay()
                }
            }
        }
    }

    private fun capture(name: String) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val file = File("build/previews/fire-tv-$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun SemanticsNodeInteraction.assertFullyVisible() {
        val node = assertIsDisplayed().fetchSemanticsNode()
        assertEquals(node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        assertEquals(node.size.width.toFloat(), node.boundsInRoot.width, 1f)
    }

    @Test @Config(application = TellyHoApplication::class)
    fun movingFromOpenControlsToEitherGuideKeepsTheVideoClearAndErrorsVisible() {
        val playback = Playback(compose.activity, (compose.activity.application as TellyHoApplication).repository)
        val remote = FireTvPlayerData(preferences = FireTvRemoteSettings(preset = FireTvPreset.Classic))
        var state by mutableStateOf(PlaybackState(playing = Playing(channels.first(), null),
            fullscreen = true, playWhenReady = true, isPlaying = true))
        try {
            show {
                PlayerOverlay(playback, state, Modifier.fillMaxSize().background(Color.White), remote = remote) {}
            }
            compose.onNodeWithContentDescription("Video player").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
            fun assertClearPreview() {
                compose.onNodeWithContentDescription("Pause").assertDoesNotExist()
                compose.onNodeWithContentDescription("Back to fullscreen video").assertDoesNotExist()
                compose.onNodeWithContentDescription("Enter fullscreen").assertDoesNotExist()
                compose.runOnIdle {
                    val view = compose.activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    val pixel = bitmap.getPixel(view.width / 2, view.height / 2)
                    bitmap.recycle()
                    assertEquals(android.graphics.Color.WHITE, pixel)
                }
            }
            compose.runOnIdle { state = state.copy(guide = true) }
            assertClearPreview()
            compose.runOnIdle { state = state.copy(guide = false, fullscreen = false, playing = Playing(channels[1], null)) }
            assertClearPreview()
            compose.runOnIdle { state = state.copy(error = "Couldn’t play", isPlaying = false) }
            compose.onNodeWithText("Retry").assertIsDisplayed()
        } finally {
            compose.runOnIdle { playback.release() }
        }
    }

    @Test fun recentCardsScrollFullyIntoViewAndKeepTheirPositionDuringAHistoryRefresh() {
        var recent by mutableStateOf(channels)
        val shortcuts = listOf("Pause" to Icons.Outlined.Pause, "Favourite" to Icons.Outlined.FavoriteBorder,
            "TV guide" to Icons.Outlined.GridView, "Restart" to Icons.Outlined.Replay, "Options" to Icons.Outlined.Tune)
            .map { (name, icon) -> FireTvShortcut(name, icon) { fail("Unexpected $name") } }
        show {
            FireTvRecentChannels(recent, channels.first().id, { fail("Unexpected tune") }, { fail("Unexpected dismissal") },
                programmes = programmes, playing = channels.first(), actions = shortcuts)
        }
        fun card(channel: Channel) = compose.onNodeWithContentDescription("Watch ${channel.name}")
        card(channels[1]).assertIsFocused().assertFullyVisible()
        compose.onNodeWithText("Options").assertIsDisplayed()
        capture("recent")
        for (channel in channels.drop(1)) {
            card(channel).assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        }
        compose.runOnIdle { recent = channels.reversed() }
        card(channels.last()).assertIsFocused().assertFullyVisible()
        capture("recent-end")
        card(channels.last()).performKeyInput { pressKey(Key.DirectionLeft) }
        card(channels[channels.lastIndex - 1]).assertIsFocused()
    }

    @Test fun lateHistoryFillsTheEmptyRailWithoutStealingFocusFromPlaybackActions() {
        var recent by mutableStateOf(channels.take(1))
        val shortcuts = listOf(FireTvShortcut("Pause", Icons.Outlined.Pause) { fail("Unexpected pause") })
        show {
            FireTvRecentChannels(recent, channels.first().id, { fail("Unexpected tune") }, { fail("Unexpected dismissal") },
                programmes = programmes, playing = channels.first(), actions = shortcuts)
        }
        compose.onNodeWithText("Pause").assertIsFocused()
        compose.runOnIdle { recent = channels }
        compose.onNodeWithContentDescription("Watch Pacific Sport").assertIsDisplayed()
        compose.onNodeWithText("Pause").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        compose.onAllNodes(hasContentDescription("Watch ", substring = true) and isFocused()).assertCountEquals(1)
    }

    @Test fun browserKeepsTheLastRowFullyVisibleWhenProgrammeInformationArrives() {
        var loaded by mutableStateOf(false)
        val anchors = mutableMapOf<String, String>()
        show {
            val data = FireTvPlayerData(channels = channels, groups = listOf("Favourites"), selectedGroup = "Favourites",
                programmes = if (loaded) programmes else emptyMap(), favouriteIds = setOf("demo9", "demo12"))
            FireTvChannelBrowser(channels.first().id, data, anchors, { fail("Unexpected tune") },
                { fail("Unexpected guide") }, { fail("Unexpected dismissal") })
        }
        val browser = compose.onNodeWithContentDescription("Channel browser")
        repeat(channels.size) { browser.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) } }
        compose.runOnIdle { loaded = true }
        browser.assertIsFocused()
        compose.onNodeWithText(channels.last().name).assertIsSelected().assertFullyVisible()
        compose.onNodeWithText(programmes.getValue("demo:tv12").first().title).assertIsDisplayed()
        capture("browser")
        browser.performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText(channels[channels.lastIndex - 1].name).assertIsSelected()
    }
}
