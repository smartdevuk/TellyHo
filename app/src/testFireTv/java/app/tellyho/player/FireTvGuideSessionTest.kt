package app.tellyho.player

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvGuideSessionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val library get() = compose.activity.library

    @Before fun reset() { resetGuidePreferences(compose.activity) }
    @After fun close() = compose.runOnIdle {
        compose.activity.playback.stop()
        library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    }

    private fun press(key: Int) = compose.runOnIdle {
        val time = SystemClock.uptimeMillis()
        val window = compose.activity.window.decorView
        window.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
        window.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, 10))
    }

    @Test fun rightOpensTheFirstChannelAndBackingOutPreservesTheProgrammeInTheOtherGuide() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            compose.activity.playback.play(channels.first())
            compose.activity.playback.guide(true)
        }
        compose.waitUntil(10000) { library.state.value.items.size == 8 && compose.activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithContentDescription("Channel 3 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        val player = compose.runOnIdle { requireNotNull(findPlayer(compose.activity.window.decorView)) }
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        compose.runOnIdle { assertSame(player, findPlayer(compose.activity.window.decorView)) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.mainClock.advanceTimeBy(250)
        compose.waitUntil(10000) { library.state.value.items.size == 2 }
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("Sports"))
        compose.onNodeWithContentDescription("Channel 7 FHD").assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        assertEquals(8, library.state.value.items.size)
        assertTrue(library.guideDefaults().selectedGroups.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Programme 4").assertIsFocused()
        compose.runOnIdle {
            assertSame(player, findPlayer(compose.activity.window.decorView))
            assertEquals("channel-1", compose.activity.playback.state.value.playing?.item?.id)
        }
    }

    @Test fun selectCommitsOnlyTheFinalGroupAndRightAfterReopeningStartsOnItsFirstChannel() {
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { library.state.value.items.size == 8 }
        compose.onNodeWithContentDescription("Channel 5 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("All channels"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(10000) { library.state.value.items.size == 2 }
        compose.onNodeWithContentDescription("Channel groups").assertDoesNotExist()
        compose.onNodeWithContentDescription("Channel 7 FHD").assertIsFocused()
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle {
            assertEquals(listOf("channel-7", "channel-8"), library.state.value.items.map { it.id })
            assertEquals("Sports", library.guideDefaults().category)
            assertEquals(listOf("Sports"), FireTvGroups.load(library.guidePreferences, "").recent)
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Channel 8 FHD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("Sports"))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Channel 7 FHD").assertIsFocused()
        compose.runOnIdle { assertNull(compose.activity.playback.state.value.playing) }
    }

    @Test fun changingHeartsInAllChannelsLeavesTheOtherRowsAndSchedulesInPlace() {
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { library.state.value.items.size == 8 }
        val before = library.state.value
        compose.onNodeWithContentDescription("Channel 4 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.runOnIdle { library.favourite(before.items[3]) }
        compose.waitUntil(10000) { library.state.value.items[3].favourite }
        assertEquals("channel-4", library.state.value.favourites.single().itemId)
        assertSame(before.items[4], library.state.value.items[4])
        assertSame(before.programmes, library.state.value.programmes)
        compose.onNodeWithContentDescription("Channel 4 FHD").assertIsFocused()
        compose.runOnIdle { library.favourite(before.items[3]) }
        compose.waitUntil(10000) { library.state.value.favourites.isEmpty() }
        assertFalse(library.state.value.items[3].favourite)
        compose.onNodeWithContentDescription("Channel 4 FHD").assertIsFocused()
    }

    @Test fun removingTheLastFavouriteReturnsToAllChannelsAndClearsTheOldGroup() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            library.repository.store.toggleFavourite(channels.last())
            library.filter { it.copy(favourites = true, category = "Sports") }
        }
        compose.waitUntil(10000) { library.state.value.items.singleOrNull()?.id == "channel-8" }
        compose.runOnIdle { library.favourite(library.state.value.items.single()) }
        compose.waitUntil(10000) { library.state.value.items.size == 8 }
        assertFalse(library.guideDefaults().favourites)
        assertTrue(library.guideDefaults().selectedGroups.isEmpty())
        assertTrue(library.state.value.favourites.isEmpty())
        compose.onNodeWithContentDescription("Channel 8 FHD").assertIsFocused()
    }

    @Test fun minuteTickKeepsChannelObjectsWhileRefreshingTheVisibleListings() {
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { library.state.value.items.size == 8 }
        val before = library.state.value.items
        compose.runOnIdle {
            library.repository.store.writableDatabase.execSQL("UPDATE programmes SET title='Updated programme' WHERE sourceId='fixture'")
            library.refreshClock()
        }
        compose.waitUntil(10000) { library.state.value.programmes.values.any { it.firstOrNull()?.title == "Updated programme" } }
        assertSame(before, library.state.value.items)
        compose.runOnIdle {
            library.repository.store.writableDatabase.execSQL("UPDATE items SET name='Renamed' WHERE id='channel-1'")
            library.repository.changed()
        }
        compose.waitUntil(10000) { library.state.value.items.firstOrNull()?.name == "Renamed" }
    }

    @Test fun pagesAppendOnceAndADeepJumpUsesTheBrowserGroup() {
        compose.runOnIdle {
            val store = library.repository.store
            seedGuide(compose.activity)
            val channels = (1..257).map { Channel(id = "id-$it", sourceId = "fixture", key = "item-$it",
                name = "Station $it", order = it, category = if (it < 251) "Music" else "News") }
            store.stage(channels)
            store.commitCatalogue("fixture")
            library.filter { Filters(category = "Music", favourites = false) }
        }
        compose.waitUntil(10000) { library.state.value.items.size == 120 }
        compose.runOnIdle { library.more(); library.more() }
        compose.waitUntil(10000) { library.state.value.items.size == 240 }
        compose.runOnIdle { library.more() }
        compose.waitUntil(10000) { library.state.value.guideEnd }
        assertEquals((1..250).map { "id-$it" }, library.state.value.items.map { it.id })
        compose.runOnIdle { library.filter { it.copy(catchup = true) } }
        compose.waitUntil(10000) { library.state.value.items.isEmpty() && library.state.value.displayedGuideFilters?.catchup == true }
        compose.runOnIdle { library.filter { it.copy(catchup = false) } }
        compose.waitUntil(10000) { library.state.value.items.size == 250 }
        assertEquals("id-245", library.state.value.items[244].id)
        compose.runOnIdle { library.openTvGuide(Filters(favourites = false, category = "News"), 5) }
        compose.waitUntil(10000) { library.state.value.items.size == 7 }
        assertEquals((251..257).map { "id-$it" }, library.state.value.items.map { it.id })
        compose.runOnIdle { library.openTvGuide(Filters(favourites = false, category = "Music"), 244) }
        compose.waitUntil(10000) { library.state.value.items.size == 250 }
        assertEquals("id-245", library.state.value.items[244].id)
    }
}
