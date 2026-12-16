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
import androidx.compose.ui.input.key.Key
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
    private val toggled = mutableListOf<Channel>()
    private val library = mutableStateOf(LibraryState())
    private val tvSession = FireTvGuideSession()
    private val preview = mutableStateOf(false)
    private var fullScreenRestored = false
    private var setupOpened = false

    private fun showGuide(fullscreen: Boolean = true, limit: Int = 120, anchor: Long = start,
                          deferFilter: Boolean = false, more: () -> Unit = {}) {
        preview.value = fullscreen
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
                    GuideScreen(library.value, preview.value, { update ->
                        val current = library.value
                        val filters = update(current.filters)
                        library.value = if (deferFilter) current.copy(filters = filters)
                            else current.copy(filters = filters, displayedGuideFilters = filters.copy(limit = 0))
                    }, { channel, _ -> played.add(channel) }, { toggled.add(it) }, { at ->
                        val state = library.value
                        library.value = state.copy(guideStart = at, guideJump = state.guideJump + 1, guideAnchor = guideAnchor(at))
                    }, more, viewportTime = {},
                        playingId = channels.first().id, tvSession = tvSession, returnToVideo = { fullScreenRestored = true },
                        setupFavourites = { setupOpened = true })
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

    private fun hold(key: Int, repeats: Int = 1) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val down = SystemClock.uptimeMillis()
        val elapsed = ViewConfiguration.getLongPressTimeout() + 10L
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, down))
        repeat(repeats) { index ->
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, down, elapsed + 160L * index, index + 1))
        }
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, down, elapsed + 160L * repeats))
    }

    @Test fun aBlankChannelFillsTheViewportAndMissingListingsStartWhereTheLastTitleEnds() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val left = compose.onNodeWithText("Early Channel 1").fetchSemanticsNode().boundsInRoot
        val last = compose.onNodeWithText("Later Channel 1").fetchSemanticsNode().boundsInRoot
        val blanks = compose.onAllNodesWithText("No programme information").fetchSemanticsNodes().map { it.boundsInRoot }
        assertTrue(blanks.any { it.top == last.top && it.left in last.right..last.right + 3f && it.width > 50f })
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        val blank = compose.onNode(hasText("No programme information") and isFocused()).fetchSemanticsNode().boundsInRoot
        assertEquals(left.left, blank.left, 1f)
        assertTrue(blank.width > (last.right - left.left) + 50f)
    }

    @Test fun scrollingMovesThroughIntermediateFramesAndRetargetsWithoutWaitingForThePreviousRow() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        fun top() = compose.onNodeWithContentDescription("Channel 3").fetchSemanticsNode().boundsInRoot.top
        val startY = top()
        compose.mainClock.autoAdvance = false
        try {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.mainClock.advanceTimeBy(32)
            val movingY = top()
            assertTrue("Expected a partial row, got $startY to $movingY", movingY < startY && movingY > startY - 39f)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.mainClock.advanceTimeBy(32)
            assertTrue(top() < movingY)
            compose.mainClock.advanceTimeBy(300)
            assertEquals(startY - 78f, top(), 1f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithContentDescription("Channel 5").assertIsFocused().assertIsDisplayed()
    }

    @Test fun verticalMovesKeepTheTimeSlotAcrossLongShowsMissingListingsAndOffscreenRows() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Feature film").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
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

    @Test fun leftAtTheStartOfTheAvailableScheduleStopsAndHoldingFromThePastWalksBackThroughShows() {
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
        hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 2)
        compose.onNodeWithText("Early Channel 6").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Early Channel 5").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun verticalMovementNeverPansToTheBeginningOfANearlyFinishedLongProgramme() {
        showGuide(anchor = start - 18 * 3_600_000L)
        compose.runOnIdle {
            val film = Programme("test", "epg-2", "Film ending soon", start - 3_600_000, start + 4 * 60_000)
            library.value = library.value.copy(programmes = library.value.programmes + ("test:epg-2" to listOf(film)))
        }
        fun horizontalPosition() = compose.onNodeWithContentDescription("Guide timeline")
            .fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        val original = horizontalPosition()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Film ending soon").assertIsFocused().assertIsDisplayed()
        assertEquals(original, horizontalPosition(), 1f)
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        assertEquals(original, horizontalPosition(), 1f)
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

    @Test fun scrollingThroughALargeGuideKeepsTheTimeAndTheFocusedChannelOnScreen() {
        showGuide()
        val lineup = (1..13_000).map { i -> channels.first().copy(id = "station$i", name = "Station $i", epg = "station$i") }
        val listings = lineup.take(96).associate { channel ->
            "test:${channel.epg}" to (0..95).map { i ->
                val from = start + i * 1_800_000L
                Programme("test", channel.epg, "${channel.name} show $i", from, from + 1_800_000L)
            }
        }
        compose.runOnIdle {
            library.value = library.value.copy(items = lineup, programmes = listings, guideEnd = true)
            tvSession.focusChannel(lineup.first().id, start + 1_800_000L)
        }
        fun checkRow(row: Int) {
            compose.onNodeWithText("Station $row show 1").assertIsFocused().assertIsDisplayed()
            assertEquals(row - 1, tvSession.row)
            assertEquals(start + 1_800_000L, tvSession.timeline)
        }
        checkRow(1)
        repeat(8) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        checkRow(9)
        repeat(48) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        checkRow(57)
        repeat(32) { press(KeyEvent.KEYCODE_DPAD_UP) }
        checkRow(25)
        // Model a 2.5 second hold with the first repeat at 500 ms and 20 repeats per second.
        val downTime = SystemClock.uptimeMillis()
        fun dispatch(action: Int, elapsedMs: Long, repeatCount: Int = 0) = compose.runOnIdle {
            compose.activity.window.decorView.dispatchKeyEvent(
                dpadEvent(KeyEvent.KEYCODE_DPAD_DOWN, action, downTime, elapsedMs, repeatCount))
        }
        dispatch(KeyEvent.ACTION_DOWN, 0)
        for (repeatCount in 1..41) dispatch(KeyEvent.ACTION_DOWN, 450L + repeatCount * 50L, repeatCount)
        dispatch(KeyEvent.ACTION_UP, 2520)
        checkRow(25 + 36)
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
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 4").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun loadingAndCorrectingListingsKeepsFocusInTheSelectedTimeSlot() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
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

    @Test fun pagingAndOpeningToolsNeverLeaveTheSelectedTimeSlotOrRestartTheStream() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Favourites").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        compose.runOnIdle {
            assertTrue(tvSession.row > 0)
            assertEquals(start + 1_800_000L, tvSession.timeline)
        }
        press(KeyEvent.KEYCODE_MEDIA_REWIND)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(fullScreenRestored)
        assertTrue(played.isEmpty())
    }

    @Test fun sameTimeSurvivesGuideLayoutChangesAndRemovalOfTheSelectedChannel() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNodeWithText("Later Channel 4").assertIsFocused()
        compose.runOnIdle { preview.value = false }
        compose.onNodeWithText("Later Channel 4").assertIsFocused()
        compose.runOnIdle { library.value = library.value.copy(items = channels - channels[3]) }
        compose.onNodeWithText("Later Channel 5").assertIsFocused()
        compose.runOnIdle { preview.value = true }
        compose.onNodeWithText("Later Channel 5").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun bothAnEarlyRepeatAndARemoteWithoutRepeatEventsGoBackExactlyOneShowInThePast() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val time = SystemClock.uptimeMillis()
            val key = KeyEvent.KEYCODE_DPAD_LEFT
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time, 60, repeat = 2))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, 90))
        }
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val time = SystemClock.uptimeMillis()
            val key = KeyEvent.KEYCODE_DPAD_LEFT
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, ViewConfiguration.getLongPressTimeout() + 60L))
        }
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
    }

    @Test fun failedPaginationCanBeRetriedWithoutLeavingTheProgramme() {
        var requests = 0
        showGuide(limit = 2) { requests++ }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.runOnIdle { library.value = library.value.copy(guidePageError = 1) }
        compose.onNodeWithText("Feature film").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(2, requests)
        compose.runOnIdle { library.value = library.value.copy(items = channels, guideEnd = true) }
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Later Channel 4").assertIsFocused()
    }

    @Test fun missingProgrammeNeverTunesLiveAndAListingAppearingDuringSelectCannotActivate() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        val down = SystemClock.uptimeMillis()
        compose.runOnIdle {
            compose.activity.window.decorView.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_DOWN, down))
            val news = Programme("test", "epg-3", "New listing", start, start + 3_600_000)
            library.value = library.value.copy(programmes = library.value.programmes + ("test:epg-3" to listOf(news)))
        }
        compose.onNodeWithText("New listing").assertIsFocused()
        compose.runOnIdle {
            compose.activity.window.decorView.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_UP, down, 90))
        }
        compose.onNodeWithText("Watch live").assertDoesNotExist()
        compose.runOnIdle { library.value = library.value.copy(programmes = library.value.programmes - "test:epg-3") }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Watch live").assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun reselectingTheLiveChannelRestoresThePictureWithoutRetuning() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(fullScreenRestored)
        assertTrue(played.isEmpty())
    }

    @Test fun holdingSelectOnAShowOrChannelTogglesTheSameFavouriteExactlyOnceWithoutTuning() {
        showGuide()
        hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 3)
        assertEquals(listOf(channels.first()), toggled)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 3)
        compose.onNodeWithText("Early Channel 1").assertIsFocused()
        assertEquals(listOf(channels.first(), channels.first()), toggled)
        assertTrue(played.isEmpty() && !fullScreenRestored)
    }

    @Test fun menuOpensGroupsAndRightReturnsToTheSameProgrammeWithoutTuning() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        press(KeyEvent.KEYCODE_MENU)
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later Channel 1").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun advancingPastTheLastKnownShowKeepsTheCursorUntilFurtherListingsArrive() {
        showGuide()
        repeat(4) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        compose.runOnIdle {
            val news = Programme("test", "epg-1", "Breaking news", start + 420 * 60_000L, start + 450 * 60_000L)
            val programmes = library.value.programmes
            library.value = library.value.copy(programmes = programmes + ("test:epg-1" to (programmes.getValue("test:epg-1") + news)))
        }
        compose.onNodeWithText("Breaking news").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Evening Channel 1").assertIsFocused()
    }

    @Test fun explicitlyMovingUpFromTheFirstChannelCanReachTheGuideBarAndReturn() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Favourites").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Channel 1").assertIsFocused()
    }

    @Test fun backFromPastAndFutureGoesToNowOnTheSameChannelThenOpensGroupsWithoutTuning() {
        showGuide()
        val hour = 3_600_000L
        val now = System.currentTimeMillis()
        val selected = channels[4]
        val past = Programme("test", selected.epg, "Earlier show", now - 2 * hour, now - hour)
        val onAir = Programme("test", selected.epg, "Live now", now - hour, now + hour)
        val future = Programme("test", selected.epg, "Later show", now + hour, now + 2 * hour)
        compose.runOnIdle {
            library.value = library.value.copy(guideAnchor = guideAnchor(now), guideStart = now,
                guideJump = 1, programmes = mapOf("test:${selected.epg}" to listOf(past, onAir, future)))
            tvSession.focusNow(selected.id)
        }
        fun assertLive() {
            compose.onNodeWithText("Live now").assertIsFocused().assertIsDisplayed()
            val timeline = compose.onNodeWithContentDescription("Guide timeline")
                .fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            val width = timeline.maxValue() + compose.onNodeWithContentDescription("Guide timeline").fetchSemanticsNode().size.width
            val start = library.value.guideAnchor + (timeline.value() / width * 48 * hour).toLong()
            assertTrue("Live marker should appear near the start", now - start in 5 * 60_000..12 * 60_000)
            assertTrue(!tvSession.groups && played.isEmpty())
        }
        assertLive()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Later show").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        assertLive()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription(selected.name).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertLive()
        hold(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Earlier show").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        assertLive()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription(selected.name).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertLive()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertLive()
    }

    @Test fun backFromAFutureGapReanchorsEvenWhenTheScheduleHasNotArrived() {
        showGuide()
        val now = System.currentTimeMillis()
        val future = now + 3 * 3_600_000L
        compose.runOnIdle {
            library.value = library.value.copy(guideAnchor = guideAnchor(future), guideStart = future,
                guideJump = 1, programmes = emptyMap())
            tvSession.focusChannel(channels[2].id, future)
        }
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        assertEquals(channels[2].id, tvSession.position?.channelId)
        assertTrue(requireNotNull(tvSession.timeline) in now..System.currentTimeMillis())
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun heldLeftStepsThroughFutureShowsAndRequiresANewHoldToPassNow() {
        showGuide()
        val clock = System.currentTimeMillis()
        val hour = 3_600_000L
        val row = channels[5]
        val oldest = Programme("test", row.epg, "Morning", clock - 3 * hour, clock - 2 * hour)
        val earlier = Programme("test", row.epg, "Earlier", clock - 2 * hour, clock - hour)
        val live = Programme("test", row.epg, "Current show", clock - hour, clock + hour)
        val next = Programme("test", row.epg, "Next", clock + hour, clock + 2 * hour)
        val afternoon = Programme("test", row.epg, "Afternoon", clock + 2 * hour, clock + 3 * hour)
        val later = Programme("test", row.epg, "Evening news", clock + 7 * hour, clock + 8 * hour)
        compose.runOnIdle {
            library.value = library.value.copy(guideAnchor = guideAnchor(clock), guideStart = clock, guideJump = 1,
                programmes = mapOf("test:${row.epg}" to listOf(oldest, earlier, live, next, afternoon, later)))
            tvSession.focusChannel(row.id, later.start)
        }
        compose.onNodeWithText("Evening news").assertIsFocused().assertIsDisplayed()
        hold(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Afternoon").assertIsFocused().assertIsDisplayed()
        hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 5)
        compose.onNodeWithText("Current show").assertIsFocused().assertIsDisplayed()
        assertTrue(tvSession.atNow(System.currentTimeMillis()))
        hold(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Earlier").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Morning").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Current show").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription(row.name).assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun missingListingsNeverLetAHeldLeftSkipPastNow() {
        showGuide()
        val clock = System.currentTimeMillis()
        val row = channels[2]
        compose.runOnIdle {
            library.value = library.value.copy(guideAnchor = guideAnchor(clock), guideStart = clock, guideJump = 1,
                programmes = emptyMap())
            tvSession.focusChannel(row.id, clock + 3_600_000L)
        }
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 6)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        assertTrue(requireNotNull(tvSession.timeline) in clock..System.currentTimeMillis())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription(row.name).assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun menuFromADeepProgrammeTogglesFiltersAndRestoresTheOriginalChannelAndTime() {
        showGuide()
        val favouriteChannel = channels.last()
        val favourite = Favourite(sourceId = favouriteChannel.sourceId, name = favouriteChannel.name, epg = favouriteChannel.epg,
            preferredKey = favouriteChannel.key, quality = "HD", catchup = true, order = 0, channel = favouriteChannel)
        compose.runOnIdle {
            val filters = Filters(favourites = false, category = "Sport")
            library.value = library.value.copy(filters = filters, displayedGuideFilters = filters.copy(limit = 0), favourites = listOf(favourite))
        }
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(6) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNodeWithText("Later Channel 7").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assert(hasStateDescription("Favourites"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertTrue(library.value.filters.favourites)
            library.value = library.value.copy(items = listOf(favouriteChannel))
        }
        compose.onNodeWithText("Later Channel 8").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Quick menu").assert(hasStateDescription("Catch-up only"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertTrue(library.value.filters.favourites && library.value.filters.catchup)
            library.value = library.value.copy(items = emptyList())
        }
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { library.value = library.value.copy(items = listOf(favouriteChannel)) }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertTrue(!library.value.filters.catchup)
            library.value = library.value.copy(items = channels)
        }
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Later Channel 7").assertIsFocused()
        assertEquals("Sport", library.value.filters.category)
        assertTrue(!setupOpened && played.isEmpty())
    }

    @Test fun emptyFavouritesStartsSetupAndLeavesTheCurrentFilterUntouched() {
        showGuide()
        compose.runOnIdle { library.value = library.value.copy(filters = Filters(favourites = false)) }
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNodeWithContentDescription("Channel 4").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertTrue(setupOpened)
            assertTrue(!library.value.filters.favourites)
            tvSession.focusGrid()
            setupOpened = false
        }
        compose.onNodeWithContentDescription("Channel 4").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Quick menu").assert(hasStateDescription("Set up favourites"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(setupOpened)
        assertTrue(played.isEmpty())
    }

    @Test fun anExplicitProgrammeJumpOverridesTheLastChannelRememberedForThisFilter() {
        showGuide()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Channel 2").assertIsFocused()
        compose.runOnIdle {
            tvSession.focusChannel(channels.last().id, start + 30 * 60_000)
        }
        compose.onNodeWithText("Later Channel 8").assertIsFocused().assertIsDisplayed()
        compose.runOnIdle { tvSession.focusChannel(channels.first().id) }
        compose.onNodeWithContentDescription("Channel 1").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @Test fun catchupRoundTripRestoresAnOffscreenPageAfterTheNewRowsHaveLoaded() {
        showGuide(deferFilter = true)
        val stations = (1..250).map { i -> Channel(id = "deep-$i", sourceId = "test", key = "station$i",
            name = "Station $i", catchupDays = if (i <= 5) 3 else 0) }
        fun loaded(rows: List<Channel>, filters: Filters) = compose.runOnIdle {
            library.value = library.value.copy(items = rows, filters = filters, displayedGuideFilters = filters.copy(limit = 0))
        }
        val all = Filters(favourites = false, limit = 360)
        loaded(stations, all)
        compose.runOnIdle { tvSession.focusChannel(stations[202].id) }
        compose.onNodeWithContentDescription("Station 203").assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        val page = compose.runOnIdle { tvSession.row }
        assertTrue(page > 203)
        compose.onNodeWithContentDescription(stations[page].name).assertIsFocused().assertIsDisplayed()
        fun toggleCatchup() {
            press(KeyEvent.KEYCODE_MENU)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Opening channels…").assertIsDisplayed()
        }
        toggleCatchup()
        assertTrue(library.value.filters.catchup)
        loaded(stations.take(5), all.copy(catchup = true, limit = 120))
        compose.onNodeWithContentDescription("Station 1").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        toggleCatchup()
        assertTrue(!library.value.filters.catchup)
        loaded(stations, all)
        compose.onNodeWithContentDescription(stations[page].name).assertIsFocused().assertIsDisplayed()
        press(KeyEvent.KEYCODE_MEDIA_REWIND)
        compose.onNodeWithContentDescription("Station 203").assertIsFocused().assertIsDisplayed()
        assertTrue(played.isEmpty())
    }

    @Test fun aLateFilterResultCannotStealTheQuickMenuRemoteOrLoseTheSelectedProgramme() {
        showGuide()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        repeat(4) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.onNodeWithText("Later Channel 5").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        fun catchupSelected() = compose.onNodeWithContentDescription("Quick menu")
            .assertIsFocused().assert(hasStateDescription("Catch-up only"))
        catchupSelected()
        compose.runOnIdle { library.value = library.value.copy(items = emptyList()) }
        catchupSelected()
        compose.runOnIdle { library.value = library.value.copy(items = channels) }
        catchupSelected()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Later Channel 5").assertIsFocused()
        assertTrue(played.isEmpty())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun menuInGroupsSearchesAcrossTheWholeLineupAndAppliesMultiplePicksFromWithinTheGrid() {
        showGuide()
        val names = (1..232).map { "Local group $it" }
        val source = "group-search-test"
        FireTvGroups.load(compose.activity.getSharedPreferences("guide", 0), source).toggle(names[117])
        val filters = Filters(favourites = false, source = source, search = "earlier search")
        compose.runOnIdle {
            library.value = library.value.copy(filters = filters, displayedGuideFilters = filters.copy(limit = 0), categories = names)
        }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText(names[117]).assertIsDisplayed()
        fun moveFrom(label: String, key: Key) = compose.onNodeWithText(label).assertIsFocused().performKeyInput { pressKey(key) }
        compose.onNodeWithText("Search groups").assertIsFocused().assert(hasSetTextAction().not())
        moveFrom("Search groups", Key.DirectionDown)
        moveFrom("Select multiple", Key.DirectionDown)
        moveFrom("All groups", Key.DirectionUp)
        moveFrom("Select multiple", Key.DirectionUp)
        moveFrom("Search groups", Key.DirectionDown)
        moveFrom("Select multiple", Key.DirectionCenter)
        moveFrom("Selected (0)", Key.DirectionDown)
        moveFrom(names[117], Key.DirectionCenter)
        moveFrom(names[117], Key.DirectionRight)
        moveFrom(names[0], Key.DirectionCenter)
        compose.onNodeWithText(names[0]).assertIsFocused().performKeyInput { pressKey(Key.Menu) }
        compose.onNodeWithText("Select multiple").assertDoesNotExist()
        compose.onNodeWithContentDescription("Channel 1").assertIsFocused()
        assertEquals(setOf(names[117], names[0]), library.value.filters.selectedGroups)
        assertEquals("", library.value.filters.search)
        assertTrue(played.isEmpty())
    }

    @Test fun holdingSelectPinsOnceWithoutReorderingAndTheNextOpenUsesTheSavedOrder() {
        showGuide()
        val names = (1..232).map { "Local group $it" }
        val source = "group-pin-test"
        val preferences = compose.activity.getSharedPreferences("guide", 0)
        val filters = Filters(favourites = false, source = source, category = names[116])
        compose.runOnIdle {
            library.value = library.value.copy(filters = filters, displayedGuideFilters = filters.copy(limit = 0), categories = names)
        }
        fun group(name: String) = compose.onNodeWithContentDescription("Channel groups")
            .assertIsFocused().assert(hasStateDescription(name))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        group(names[116])
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        group(names[117])
        fun hold(key: Int) = compose.runOnIdle {
            val view = compose.activity.window.decorView
            val time = SystemClock.uptimeMillis()
            val timeout = ViewConfiguration.getLongPressTimeout() + 20L
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time, timeout, repeat = 1))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, timeout + 70))
        }
        hold(KeyEvent.KEYCODE_DPAD_CENTER)
        group(names[117])
        compose.onNodeWithContentDescription("Pinned").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        group(names[118])
        hold(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        group(names.last())
        compose.onNodeWithText(names.last()).assertIsDisplayed()
        hold(KeyEvent.KEYCODE_MEDIA_REWIND)
        group("Search or combine groups")
        compose.onNodeWithText("Search or combine groups").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Channel 1").assertIsFocused()
        val saved = FireTvGroups.load(preferences, source)
        assertEquals(names[117], saved.ordered(names).first())
        assertEquals(listOf(names[117]), saved.pinned)
        assertEquals(filters, library.value.filters)
        compose.runOnIdle {
            val all = filters.copy(category = "")
            library.value = library.value.copy(filters = all, displayedGuideFilters = all.copy(limit = 0))
        }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        group("All channels")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        group(names[117])
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(names[117], library.value.filters.category)
        assertTrue(played.isEmpty())
    }
}
