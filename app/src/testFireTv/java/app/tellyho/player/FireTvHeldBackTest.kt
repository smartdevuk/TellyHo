package app.tellyho.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvHeldBackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val holdDuration = ViewConfiguration.getLongPressTimeout().toLong() + 100

    private fun openPlayingGuide() {
        compose.runOnIdle {
            val channel = seedGuide(compose.activity).first()
            compose.activity.playback.play(channel)
            compose.activity.playback.guide(true)
        }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.isNotEmpty() && compose.activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
    }

    private fun back(action: Int, start: Long, elapsed: Long = 0, repeat: Int = 0, flags: Int = 0) {
        compose.runOnIdle {
            compose.activity.window.decorView.dispatchKeyEvent(KeyEvent(start, start + elapsed, action,
                KeyEvent.KEYCODE_BACK, repeat, 0, -1, 0, flags, InputDevice.SOURCE_DPAD))
        }
    }

    @After fun clearLibrary() = compose.runOnIdle {
        compose.activity.playback.stop()
        compose.activity.library.repository.store.deleteSource("fixture")
    }

    @Test fun holdingBackOverTheGuideRestoresTheSameVideoAndReleasingItKeepsFullscreen() {
        openPlayingGuide()
        val video = compose.runOnIdle { requireNotNull(findPlayer(compose.activity.window.decorView)) }
        val start = SystemClock.uptimeMillis()
        back(KeyEvent.ACTION_DOWN, start)
        back(KeyEvent.ACTION_DOWN, start, holdDuration, repeat = 1, flags = KeyEvent.FLAG_LONG_PRESS)
        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        back(KeyEvent.ACTION_UP, start, holdDuration + 50)

        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(compose.activity.playback.state.value.fullscreen)
            assertEquals("channel-1", compose.activity.playback.state.value.playing?.item?.id)
            assertSame(video, findPlayer(compose.activity.window.decorView))
        }
    }

    @Test fun tappingBackShowsGroupsAndHoldingBackWithoutKeyRepeatsReturnsToVideo() {
        openPlayingGuide()
        val tap = SystemClock.uptimeMillis()
        back(KeyEvent.ACTION_DOWN, tap)
        back(KeyEvent.ACTION_UP, tap, 10)
        compose.onNodeWithContentDescription("Channel groups").assertIsDisplayed()

        val hold = SystemClock.uptimeMillis()
        back(KeyEvent.ACTION_DOWN, hold)
        back(KeyEvent.ACTION_UP, hold, holdDuration)
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        compose.runOnIdle { assertTrue(compose.activity.playback.state.value.fullscreen) }
        val reopen = SystemClock.uptimeMillis()
        back(KeyEvent.ACTION_DOWN, reopen)
        back(KeyEvent.ACTION_UP, reopen, 10)
        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
        compose.onNodeWithContentDescription("Channel groups").assertDoesNotExist()
    }
}
