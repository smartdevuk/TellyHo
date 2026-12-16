package app.tellyho.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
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
            compose.activity.playback.stop()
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

    private fun waitForSection(section: Section, ready: (LibraryState) -> Boolean = { true }) {
        val activity = compose.activity
        try {
            compose.waitUntil(10000) {
                compose.waitForIdle()
                val state = activity.library.state.value
                state.section == section && !state.loading && ready(state)
            }
        } catch (timeout: ComposeTimeoutException) {
            val state = activity.library.state.value
            throw AssertionError("Expected $section, got ${state.section} with ${state.items.size} items, loading=${state.loading}", timeout)
        }
    }

    @Test fun rightEntersTheHighlightedSectionAndOnlyLeavingTheGuideReleasesTheStream() {
        val activity = compose.activity
        compose.runOnIdle {
            val channels = seedGuide(activity)
            activity.playback.play(channels.first())
            activity.playback.guide(true)
        }
        waitForSection(Section.Guide) { it.items.size == 8 && activity.playback.state.value.error.isNotEmpty() }
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        compose.onNodeWithContentDescription("Discover").assertDoesNotExist()
        compose.onNodeWithContentDescription("Live search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Live TV").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Films").assertIsFocused()
        compose.runOnIdle {
            assertEquals(Section.Guide, activity.library.state.value.section)
            assertNotNull(findPlayer(activity.window.decorView))
            assertEquals("channel-1", activity.playback.state.value.playing?.item?.id)
        }

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        waitForSection(Section.Movies)
        compose.onNodeWithText("Search films").assertIsFocused().assert(hasSetTextAction().not())
        compose.runOnIdle {
            assertNull(activity.playback.state.value.playing)
            assertNull(findPlayer(activity.window.decorView))
        }
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Films").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Series").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.Series)
        compose.onNodeWithContentDescription("Series").assertIsFocused()
        compose.onNodeWithText("My List").assertIsDisplayed()
        compose.onNodeWithText("Search series").assertIsNotFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Search series").assertIsFocused().assert(hasSetTextAction().not())
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Series").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("My List").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.MyList)
        compose.onNodeWithContentDescription("My List").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Browse films").assertIsFocused()
        compose.onNodeWithText("Discover").assertDoesNotExist()
    }

    @Test fun selectCanPreviewSeveralSectionsAndGuideOnlyTakesFocusOnRight() {
        compose.runOnIdle {
            seedGuide(compose.activity)
            compose.activity.library.navigate(Section.Home)
        }
        waitForSection(Section.Home)
        compose.onNodeWithContentDescription("Home").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.Guide) { it.items.size == 8 }
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsNotFocused()
        compose.onNodeWithText("My List").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.Movies)
        compose.onNodeWithContentDescription("Films").assertIsFocused()
        compose.onNodeWithText("Search films").assertIsNotFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        waitForSection(Section.Guide) { it.items.size == 8 }
        compose.onNodeWithText("Programme 1").assertIsFocused()
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 1").assertIsFocused()
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.runOnIdle { assertNull(compose.activity.playback.state.value.playing) }
    }

    @Test fun oneSearchDestinationKeepsItsKeyboardClosedUntilSelectInTheContent() {
        waitForSection(Section.Home)
        compose.onNodeWithContentDescription("Search").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.Search)
        compose.onNodeWithContentDescription("Search").assertIsFocused()
        val input = compose.onNodeWithText("Search your TV, films and series")
        input.assertIsNotFocused().assert(hasSetTextAction().not())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        input.assertIsFocused().assert(hasSetTextAction().not())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test fun selectAfterPreviewKeepsGroupsBesideTheTopChannelAndRightEntersItsLiveProgramme() {
        val activity = compose.activity
        compose.runOnIdle { seedGuide(activity) }
        waitForSection(Section.Guide) { it.items.size == 8 }
        compose.onNodeWithContentDescription("Channel 5 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_BACK)
        val drawer = compose.onNodeWithContentDescription("Channel groups")
        drawer.assertIsFocused().assert(hasStateDescription("All channels"))
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.mainClock.advanceTimeBy(250)
        waitForSection(Section.Guide) { it.items.size == 2 }
        drawer.assertIsFocused().assert(hasStateDescription("Sports"))
        assertTrue(activity.library.guideDefaults().selectedGroups.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitForSection(Section.Guide) { it.filters.category == "Sports" && it.items.size == 2 }
        val first = compose.onNodeWithContentDescription("Channel 7 FHD")
        drawer.assertIsDisplayed().assert(hasStateDescription("Sports"))
        first.assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        drawer.assertIsFocused().assert(hasStateDescription("Sports"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        first.assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        drawer.assertDoesNotExist()
        compose.onNodeWithText("Programme 7").assertIsFocused()
        compose.runOnIdle { assertNull(activity.playback.state.value.playing) }
    }

    @Test fun previewingGroupsIsTemporaryAndOnlyTheLastChoiceCanCommit() {
        val library = compose.activity.library
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForSection(Section.Guide) { it.items.size == 8 }
        val before = library.state.value
        val saved = library.guideDefaults()
        val sport = before.filters.copy(category = "Sports", favourites = false)
        val entertainment = sport.copy(category = "Entertainment")
        compose.runOnIdle {
            library.previewTvGroup(sport)
            assertEquals(before.filters, library.state.value.filters)
            assertSame(before.items, library.state.value.items)
        }
        waitForSection(Section.Guide) { it.items.size == 2 }
        assertEquals(saved, library.guideDefaults())
        assertEquals("Programme 7", library.state.value.guideListings(library.state.value.items.first()).first().title)
        compose.runOnIdle {
            library.cancelTvGroupPreview()
            assertEquals(before.filters, library.state.value.filters)
            assertSame(before.items, library.state.value.items)
            library.previewTvGroup(entertainment)
            library.previewTvGroup(sport)
            library.commitTvGroup(entertainment)
            library.cancelTvGroupPreview()
        }
        waitForSection(Section.Guide) { it.items.size == 6 }
        assertEquals("Entertainment", library.guideDefaults().category)
        assertTrue(library.state.value.items.all { it.category == "Entertainment" })
        assertEquals(listOf("Entertainment"), FireTvGroups.load(library.guidePreferences, "").recent)
        compose.runOnIdle { assertNull(compose.activity.playback.state.value.playing) }
    }

    @Test fun leavingFullScreenOnDemandPlaybackDoesNotLeaveAPlayerInTheCatalogue() {
        val activity = compose.activity
        compose.runOnIdle {
            activity.library.navigate(Section.Series)
            activity.playback.play(Channel(id = "fixture-episode", sourceId = "offline", key = "0", type = "episode", name = "Pilot"))
        }
        waitForSection(Section.Series) { activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithText("Retry").assertIsFocused()
        compose.runOnIdle {
            assertTrue(activity.playback.state.value.fullscreen)
            assertNotNull(findPlayer(activity.window.decorView))
        }
        press(KeyEvent.KEYCODE_BACK)
        compose.runOnIdle {
            assertEquals(Section.Series, activity.library.state.value.section)
            assertFalse(activity.playback.state.value.fullscreen)
            assertNull(activity.playback.state.value.playing)
            assertNull(findPlayer(activity.window.decorView))
        }
        compose.onNodeWithContentDescription("Series").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Search series").assertIsFocused()
    }

    @Test fun backFromAFilmRestoresItsPosterAndScrollPosition() {
        val activity = compose.activity
        compose.runOnIdle {
            val store = activity.library.repository.store
            store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('fixture','Local films','xtream','unavailable-test-connection')")
            store.stage((1..60).map {
                Channel(id = "film-$it", sourceId = "fixture", key = "$it", type = "movie", added = 100L - it,
                    name = "Local film " + it.toString().padStart(2, '0'), imdbRating = 80)
            })
            store.commitCatalogue("fixture", setOf("movie"))
            activity.library.navigate(Section.Movies)
        }
        waitForSection(Section.Movies) { it.items.size == 60 }
        compose.onNodeWithContentDescription("Films").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Search films").assertIsFocused()
        val grid = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and hasAnyDescendant(hasText("Local film 01"))
        compose.onNode(grid).performScrollToIndex(32)
        val poster = compose.onNodeWithText("Local film 33")
        poster.performSemanticsAction(SemanticsActions.RequestFocus)
        val top = poster.assertIsFocused().fetchSemanticsNode().boundsInRoot.top
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Play").performClick()
        waitForSection(Section.Movies) { activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithText("Retry").assertIsFocused()
        compose.onNodeWithText("Search films").assertDoesNotExist()
        press(KeyEvent.KEYCODE_BACK)
        compose.runOnIdle {
            assertNull(activity.playback.state.value.playing)
            assertNull(findPlayer(activity.window.decorView))
        }
        assertEquals(top, poster.assertIsFocused().fetchSemanticsNode().boundsInRoot.top, 2f)
    }

    @Test fun menuOnTheGuideRailOpensFiltersAndBackRestoresTheSelectedProgramme() {
        val activity = compose.activity
        compose.runOnIdle { seedGuide(activity) }
        waitForSection(Section.Guide) { it.items.size == 8 }
        compose.onNodeWithContentDescription("Channel 5 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 5").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Programme 5").assertIsFocused()
        compose.runOnIdle { assertNull(activity.playback.state.value.playing) }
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
        assertTrue(library.state.value.filters.catchup)
    }

    @Test fun holdingLeftBrowsesEarlierGapsThenBackRestoresLiveBeforeLeftEntersTheChannelGroupsAndMenu() {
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
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        left(KeyEvent.ACTION_DOWN, duration + 50, repeat = 2)
        left(KeyEvent.ACTION_UP, duration + 100)
        compose.onNode(hasText("No programme information") and isFocused()).assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Programme 5").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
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
