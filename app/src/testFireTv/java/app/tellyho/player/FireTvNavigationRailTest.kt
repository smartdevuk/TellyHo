package app.tellyho.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvNavigationRailTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun freshGuide() { resetGuidePreferences(compose.activity) }

    @After fun clearGuide() {
        compose.runOnIdle {
            compose.activity.library.repository.store.deleteSource("fixture")
            resetGuidePreferences(compose.activity)
        }
    }

    private fun press(code: Int) = compose.runOnIdle {
        val downTime = SystemClock.uptimeMillis()
        val view = compose.activity.window.decorView
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_DOWN, downTime))
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_UP, downTime, 10))
    }

    @Test fun reopeningThePlayerGuideKeepsTheGroupBehindTheFavouritesToggle() {
        val library = compose.activity.library
        fun waitFor(vararg ids: String) {
            val expected = ids.toList()
            try {
                compose.waitUntil(10000) {
                    compose.waitForIdle()
                    library.state.value.items.map { it.id } == expected
                }
            } catch (timeout: ComposeTimeoutException) {
                val state = library.state.value
                throw AssertionError("Expected $expected, got ${state.items.map { it.id }} for ${state.filters}", timeout)
            }
        }
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            library.repository.store.toggleFavourite(channels.first())
            library.filter { it.copy(category = "Sports", favourites = false, catchup = true) }
        }
        waitFor("channel-7", "channel-8")
        compose.onNodeWithText("Favourites").performClick()
        waitFor("channel-1")

        compose.runOnIdle { library.navigate(Section.Home); library.openGuide() }
        waitFor("channel-1")
        compose.onNodeWithText("Favourites").assertIsSelected().performClick()
        waitFor("channel-7", "channel-8")
        org.junit.Assert.assertTrue(library.state.value.filters.catchup)
    }

    @Test fun holdingLeftStopsAtTheChannelThenNewPressesEnterGroupsAndTheMainMenu() {
        compose.runOnIdle { seedGuide(compose.activity) }
        val channel = "Channel 5 FHD"
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription(channel).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(channel).performSemanticsAction(SemanticsActions.RequestFocus)

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 5").assertIsFocused()
        val downTime = SystemClock.uptimeMillis()
        val duration = ViewConfiguration.getLongPressTimeout().toLong() + 100
        fun left(action: Int, elapsed: Long, repeat: Int = 0) = compose.runOnIdle {
            compose.activity.window.decorView.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_LEFT, action, downTime, elapsed, repeat))
        }
        left(KeyEvent.ACTION_DOWN, 0)
        left(KeyEvent.ACTION_DOWN, duration, repeat = 1)
        compose.onNodeWithContentDescription(channel).assertIsFocused()
        left(KeyEvent.ACTION_DOWN, duration + 50, repeat = 2)
        left(KeyEvent.ACTION_UP, duration + 100)
        compose.onNodeWithContentDescription(channel).assertIsFocused()

        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithContentDescription("Home").assertIsFocused()
    }
}
