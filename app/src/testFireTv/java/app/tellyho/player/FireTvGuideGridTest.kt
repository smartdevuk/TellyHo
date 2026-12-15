package app.tellyho.player

import android.app.Application
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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

internal fun dpadEvent(code: Int, action: Int, downTime: Long, elapsed: Long = 0, repeat: Int = 0) =
    KeyEvent(downTime, downTime + elapsed, action, code, repeat, 0, -1, 0,
        if (repeat == 1) KeyEvent.FLAG_LONG_PRESS else 0, InputDevice.SOURCE_DPAD)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvGuideGridTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val start = 1_767_225_600_000L
    private val channels = (1..8).map {
        Channel(id = "id-$it", sourceId = "test", key = "$it", epg = "epg-$it", name = "Channel $it")
    }
    private val played = mutableListOf<Channel>()
    private val library = mutableStateOf(LibraryState())

    private fun showGuide(fullscreen: Boolean = true, limit: Int = 120, anchor: Long = start, more: () -> Unit = {}) {
        fun show(channel: Channel, name: String, from: Int, until: Int) =
            Programme("test", channel.epg, name, start + from * 60_000L, start + until * 60_000L)
        val schedule = channels.mapIndexed { index, channel ->
            "test:${channel.epg}" to when (index) {
                1 -> listOf(show(channel, "Feature film", 0, 180))
                2 -> emptyList()
                else -> listOf(show(channel, "Early ${channel.name}", 0, 30), show(channel, "Later ${channel.name}", 30, 60),
                    show(channel, "Evening ${channel.name}", 360, 420))
            }
        }.toMap()
        library.value = LibraryState(items = channels.take(limit), filters = Filters(limit = limit),
            programmes = schedule, guideStart = start, guideAnchor = anchor)
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                Box(Modifier.height(220.dp)) {
                    GuideScreen(library.value, fullscreen, {}, { channel, _ -> played.add(channel) }, {}, {}, more)
                }
            }
        }
        if (fullscreen) compose.onNodeWithContentDescription("Channel 1").assertIsFocused()
    }

    private fun press(key: Int) = compose.runOnIdle {
        val downTime = SystemClock.uptimeMillis()
        val view = compose.activity.window.decorView
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, downTime))
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, downTime, 10))
    }

    @Test fun verticalMovesKeepTheTimeSlotAcrossLongShowsMissingListingsAndOffscreenRows() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Feature film").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("No programme information").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("No programme information").assertIsFocused()
        for (row in 4..8) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("Later Channel $row").assertIsFocused().assertIsDisplayed()
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 8").assertIsFocused()
        for (row in 7 downTo 4) {
            press(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithText("Later Channel $row").assertIsFocused().assertIsDisplayed()
        }
        assertTrue(played.isEmpty())
    }

    @Test fun onlyAHeldLeftReturnsFromTheTimelineToItsChannel() {
        showGuide()
        for (row in 2..6) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithContentDescription("Channel $row").assertIsFocused().assertIsDisplayed()
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Early Channel 6").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Early Channel 6").assertIsFocused()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.onNodeWithText("Evening Channel 6").assertIsFocused()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val downTime = SystemClock.uptimeMillis()
            val duration = ViewConfiguration.getLongPressTimeout().toLong() + 100
            view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.ACTION_DOWN, downTime))
            view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.ACTION_UP, downTime, duration))
        }
        compose.onNodeWithContentDescription("Channel 6").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithContentDescription("Channel 5").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun horizontalMovesScrollTheSelectedProgrammeIntoViewAndStayOnItsChannel() {
        showGuide()
        compose.runOnIdle {
            val state = library.value
            val update = Programme("test", "epg-1", "News update", start + 25 * 60_000L, start + 40 * 60_000L)
            val listings = (state.programmes.getValue("test:epg-1") + update).sortedBy { it.start }
            library.value = state.copy(programmes = state.programmes + ("test:epg-1" to listings))
        }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.onNodeWithText("News update").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Evening Channel 1").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("News update").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun aHeldDownKeyKeepsMovingThroughProgrammesBetweenDisplayFrames() {
        showGuide(fullscreen = false, anchor = start - 18 * 3_600_000L)
        compose.onNodeWithText("Later Channel 1").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        compose.runOnIdle {
            val window = compose.activity.window.decorView
            val downTime = SystemClock.uptimeMillis()
            fun dispatch(action: Int, repeatCount: Int, elapsed: Long) {
                window.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_DOWN, action, downTime, elapsed, repeatCount))
            }
            dispatch(KeyEvent.ACTION_DOWN, 0, 0)
            dispatch(KeyEvent.ACTION_DOWN, 1, 500)
            dispatch(KeyEvent.ACTION_DOWN, 2, 550)
            dispatch(KeyEvent.ACTION_UP, 0, 575)
        }
        compose.onNodeWithText("Later Channel 4").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun downAtThePageBoundaryContinuesInTheTimelineWhenMoreChannelsArrive() {
        var moreRequests = 0
        showGuide(limit = 2) {
            moreRequests++
            val state = library.value
            library.value = state.copy(filters = state.filters.copy(limit = state.filters.limit + 120))
        }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Feature film").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Feature film").assertIsFocused()
        assertEquals(1, moreRequests)
        compose.runOnIdle { library.value = library.value.copy(items = channels) }
        compose.onNodeWithText("No programme information").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 4").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun loadingAndCorrectingListingsKeepsFocusInTheSelectedTimeSlot() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNodeWithText("No programme information").assertIsFocused()
        val first = Programme("test", "epg-3", "Early bulletin", start, start + 30 * 60_000L)
        val next = Programme("test", "epg-3", "Late bulletin", first.end, start + 60 * 60_000L)
        fun refresh(first: Programme, next: Programme) = compose.runOnIdle {
            val state = library.value
            library.value = state.copy(programmes = state.programmes + ("test:epg-3" to listOf(first, next)))
        }
        refresh(first, next)
        compose.onNodeWithText("Late bulletin").assertIsFocused().assertIsDisplayed()
        val correctedStart = next.start - 60_000L
        refresh(first.copy(end = correctedStart), next.copy(start = correctedStart))
        compose.onNodeWithText("Late bulletin").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 4").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun aPartiallyLoadedChannelKeepsTheSelectedTimeWhileItsListingAppearsAndDisappears() {
        showGuide(fullscreen = false, anchor = start - 18 * 3_600_000L)
        val early = Programme("test", "epg-3", "Breakfast", start - 180 * 60_000L, start - 120 * 60_000L)
        val late = Programme("test", "epg-3", "Evening news", start + 300 * 60_000L, start + 330 * 60_000L)
        val onTime = Programme("test", "epg-3", "Afternoon news", start + 15 * 60_000L, start + 45 * 60_000L)
        fun update(vararg listings: Programme) = compose.runOnIdle {
            val state = library.value
            library.value = state.copy(programmes = state.programmes + ("test:epg-3" to listings.toList()))
        }
        fun horizontalPosition() = compose.onNodeWithContentDescription("Guide timeline")
            .fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        update(early, late)
        compose.onNodeWithText("Later Channel 1").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Feature film").assertIsFocused()
        val originalPosition = horizontalPosition()

        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        assertEquals(originalPosition, horizontalPosition(), 1f)
        update(early, onTime, late)
        compose.onNodeWithText("Afternoon news").assertIsFocused().assertIsDisplayed()
        update(early, late)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 4").assertIsFocused().assertIsDisplayed()
        assertEquals(originalPosition, horizontalPosition(), 1f)
        assertTrue(played.isEmpty())
    }

    @Test fun aDenseChannelBuildsOnlyNearbyProgrammeCellsAndCanScrollToTheNextScreen() {
        val anchor = start - 18 * 3_600_000L
        showGuide(anchor = anchor)
        val dense = (0 until 288).map { slot ->
            val time = anchor + slot * 600_000L
            Programme("test", "epg-1", "Bulletin $slot", time, time + 600_000L)
        }
        compose.runOnIdle {
            val state = library.value
            library.value = state.copy(programmes = state.programmes + ("test:epg-1" to dense))
        }
        fun composedBulletins() = compose.onAllNodesWithText("Bulletin ", substring = true).fetchSemanticsNodes().size

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Bulletin 108").assertIsFocused().assertIsDisplayed()
        assertTrue("A 48-hour row composed ${composedBulletins()} bulletins", composedBulletins() < 48)
        repeat(30) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.onNodeWithText("Bulletin 138").assertIsFocused().assertIsDisplayed()
        assertTrue("Offscreen bulletins accumulated while scrolling", composedBulletins() < 48)
    }
}
