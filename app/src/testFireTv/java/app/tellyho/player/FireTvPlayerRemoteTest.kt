package app.tellyho.player

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private fun ComponentActivity.pressRemoteKey(code: Int) {
    window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvPlayerRemoteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var playback: Playback
    private var guideRequests = 0
    private val current = Channel(id = "one-tv", sourceId = "offline", key = "1", name = "News")
    private val previous = Channel(id = "two-tv", sourceId = "offline", key = "2", name = "Sport")

    private fun show(programme: Programme? = null) {
        playback = Playback(compose.activity, (compose.activity.application as TellyHoApplication).repository)
        val state = PlaybackState(playing = Playing(current, programme), fullscreen = true, isPlaying = true, playWhenReady = true)
        compose.setContent { TellyHoTheme {
            PlayerOverlay(playback, state, Modifier.fillMaxSize(), listOf(current, previous)) { guideRequests++ }
        } }
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
    }
    private fun press(code: Int) = compose.runOnIdle { compose.activity.pressRemoteKey(code) }
    @After fun releasePlayer() { if (::playback.isInitialized) compose.runOnIdle { playback.release() } }

    @Test fun selectShowsPlaybackControlsAndASecondSelectOpensTheGuide() {
        show()
        compose.onNodeWithContentDescription("Pause").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        assertEquals(0, guideRequests)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, guideRequests)
    }

    @Test fun downShowsRecentChannelsUntilBackAndReturnsFocusToTheShortcut() {
        show()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Watch Sport").assertIsFocused()
        compose.mainClock.advanceTimeBy(6000)
        compose.onNodeWithContentDescription("Watch Sport").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Watch Sport").assertDoesNotExist()
        compose.onNodeWithText("Recent channels").assertIsFocused()
        assertNull(playback.state.value.playing)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Watch Sport").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals(previous.id, playback.state.value.playing?.item?.id)
            assertTrue(playback.state.value.fullscreen)
        }
    }
    @Test fun catchupCanTuneItsOwnLiveChannelFromTheRecentRail() {
        show(Programme("offline", "news", "Earlier bulletin", 1_000, 3_601_000))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Watch News").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals(current.id, playback.state.value.playing?.item?.id)
            assertNull(playback.state.value.playing?.programme)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvGuideRemoteTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private fun press(code: Int) = compose.runOnIdle { compose.activity.pressRemoteKey(code) }
    @After fun clearLibrary() { compose.runOnIdle {
        compose.activity.playback.stop()
        compose.activity.library.repository.store.deleteSource("fixture")
    } }

    @Test fun menuOpensGuideOnPlayingChannelAndRemoteSelectionKeepsItOpen() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            compose.activity.playback.play(channels.first())
        }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 6 && compose.activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Channel 2 FHD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 2").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Programme 2").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals("channel-2", compose.activity.playback.state.value.playing?.item?.id)
            assertTrue(compose.activity.playback.state.value.guide)
        }
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()
        compose.runOnIdle { assertFalse(compose.activity.playback.state.value.fullscreen) }
    }

    @Test fun thePhysicalPlayPauseButtonTogglesOnlyOncePerPress() {
        compose.runOnIdle {
            val playback = compose.activity.playback
            playback.play(Channel(id = "media-button", sourceId = "offline", key = "0", name = "Offline"))
            playback.player.playWhenReady = true
            compose.activity.pressRemoteKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            assertFalse(playback.player.playWhenReady)
            compose.activity.pressRemoteKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            assertTrue(playback.player.playWhenReady)
        }
    }
}
