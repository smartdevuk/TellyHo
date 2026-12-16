package app.tellyho.player

import android.os.SystemClock
import android.view.ViewConfiguration
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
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

    private fun show(programme: Programme? = null, data: FireTvPlayerData = FireTvPlayerData()) {
        playback = Playback(compose.activity, (compose.activity.application as TellyHoApplication).repository)
        val state = PlaybackState(playing = Playing(current, programme), fullscreen = true, isPlaying = true, playWhenReady = true)
        compose.setContent { TellyHoTheme {
            PlayerOverlay(playback, state, Modifier.fillMaxSize(), listOf(current, previous), remote = data) { guideRequests++ }
        } }
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
    }
    private fun press(code: Int) = compose.runOnIdle { compose.activity.pressRemoteKey(code) }
    @After fun releasePlayer() { if (::playback.isInitialized) compose.runOnIdle { playback.release() } }

    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun showClassic() = show(data = FireTvPlayerData(preferences = FireTvRemoteSettings(preset = FireTvPreset.Classic)))

    @Test fun selectShowsRecentChannelsAndControlsUntilBackOrInactivity() {
        show()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Watch Sport").assertIsFocused()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Pause").assertIsFocused()
        back()
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Watch Sport").assertIsFocused()
        compose.mainClock.advanceTimeBy(8000)
        compose.onNodeWithContentDescription("Watch Sport").assertDoesNotExist()
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        assertNull(playback.state.value.playing)
    }

    @Test fun rightRecallsOnlyThePreviousConfirmedChannel() {
        show(data = FireTvPlayerData(previous = previous))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { assertEquals(previous.id, playback.state.value.playing?.item?.id) }
    }

    @Test fun aMissingPreviousChannelGivesFeedbackWithoutInterruptingThePicture() {
        show()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("No previous channel yet").assertIsDisplayed()
        assertNull(playback.state.value.playing)
    }

    @Test fun keepingUpPressedShowsCandidatesAndOnlyTunesOnRelease() {
        val film = previous.copy(id = "film", name = "Films")
        show(data = FireTvPlayerData(channels = listOf(current, previous, film)))
        val key = KeyEvent.KEYCODE_DPAD_UP
        val down = SystemClock.uptimeMillis()
        val hold = ViewConfiguration.getLongPressTimeout().toLong() + 200
        fun step(event: KeyEvent) = compose.runOnIdle { compose.activity.window.decorView.dispatchKeyEvent(event) }
        step(dpadEvent(key, KeyEvent.ACTION_DOWN, down))
        compose.onNodeWithText("Sport").assertIsDisplayed()
        step(dpadEvent(key, KeyEvent.ACTION_DOWN, down, hold, repeat = 1))
        compose.onNodeWithText("Films").assertIsDisplayed()
        assertNull(playback.state.value.playing)
        step(dpadEvent(key, KeyEvent.ACTION_UP, down, hold + 30))
        compose.runOnIdle { assertEquals(film.id, playback.state.value.playing?.item?.id) }
    }

    @Test fun backCancelsSurfingEvenWhenTheDirectionKeyIsReleasedLater() {
        show(data = FireTvPlayerData(channels = listOf(current, previous)))
        val down = SystemClock.uptimeMillis()
        val view = compose.activity.window.decorView
        compose.runOnIdle { view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, down)) }
        compose.onNodeWithText("Sport").assertIsDisplayed()
        back()
        compose.runOnIdle { view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_UP, down, 700)) }
        compose.onNodeWithText("Release to watch").assertDoesNotExist()
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        assertNull(playback.state.value.playing)
    }

    @Test fun holdingSelectOpensQuickActionsOnceAndBackRestoresVideo() {
        show()
        val code = KeyEvent.KEYCODE_DPAD_CENTER
        val down = SystemClock.uptimeMillis()
        val hold = ViewConfiguration.getLongPressTimeout().toLong() + 40
        fun step(event: KeyEvent) = compose.runOnIdle { compose.activity.window.decorView.dispatchKeyEvent(event) }
        step(dpadEvent(code, KeyEvent.ACTION_DOWN, down))
        step(dpadEvent(code, KeyEvent.ACTION_DOWN, down, hold, repeat = 1))
        compose.onNodeWithText("Add favourite").assertIsFocused()
        step(dpadEvent(code, KeyEvent.ACTION_UP, down, hold + 15))
        compose.onNodeWithText("Quick actions").assertIsDisplayed()
        compose.onNodeWithText("Recent channels").assertDoesNotExist()
        back()
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("Quick actions").assertIsDisplayed()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("Quick actions").assertDoesNotExist()
        assertNull(playback.state.value.playing)
    }

    @Test fun openingChannelVersionsReturnsToTheSameActionWithoutTuning() {
        val alternate = current.copy(id = "low", name = "News SD")
        show(data = FireTvPlayerData(variants = { listOf(alternate) }))
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("Other channel versions").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Other channel versions").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("News SD").assertIsFocused()
        back()
        compose.onNodeWithText("Other channel versions").assertIsFocused()
        assertNull(playback.state.value.playing)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("News SD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(alternate.id, playback.state.value.playing?.item?.id) }
    }

    @Test fun browserHoldingSelectWithoutARepeatOnlyTogglesFavourite() {
        val favourites = mutableListOf<String>()
        show(data = FireTvPlayerData(channels = listOf(current, previous), favourite = { favourites.add(it.id) }))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        val down = SystemClock.uptimeMillis()
        val hold = ViewConfiguration.getLongPressTimeout().toLong() + 10
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_DOWN, down))
            view.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_UP, down, hold))
        }
        assertEquals(listOf(previous.id), favourites)
        compose.onNodeWithContentDescription("Channel browser").assertIsFocused()
        assertNull(playback.state.value.playing)
    }

    @Test fun channelBrowserOpensGroupsAndKeepsItsPositionThroughBack() {
        var guideTarget: Channel? = null
        show(data = FireTvPlayerData(channels = listOf(current, previous), groups = listOf("Family", "Favourites"),
            selectedGroup = "Family", openGuideAt = { guideTarget = it }))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel browser").assertIsFocused().assert(hasStateDescription("News"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("Family"))
        back()
        compose.onNodeWithContentDescription("Channel browser").assert(hasStateDescription("Sport"))
        back()
        compose.onNodeWithContentDescription("Video player").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel browser").assert(hasStateDescription("Sport"))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(previous.id, guideTarget?.id)
        assertNull(playback.state.value.playing)
    }

    private fun hold(code: Int) {
        val down = SystemClock.uptimeMillis()
        val elapsed = ViewConfiguration.getLongPressTimeout().toLong() + 50
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_DOWN, down))
            view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_UP, down, elapsed))
        }
    }

    @Test fun pagesAndHeldKeysReachTheEdgesWithoutOpeningAStreamAndRightKeepsTheExactTarget() {
        val lineup = List(13_052) { index -> current.copy(id = "id$index", name = "Channel $index") }
        var chosen: Channel? = null
        show(data = FireTvPlayerData(channels = lineup, openGuideAt = { chosen = it }))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        val browser = compose.onNodeWithContentDescription("Channel browser")
        browser.assert(hasStateDescription("Channel 0"))
        val pageSize = compose.onAllNodesWithText("Channel ", substring = true).fetchSemanticsNodes().size
        assertTrue(pageSize > 1)
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        browser.assert(hasStateDescription(lineup[pageSize].name))
        hold(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        browser.assert(hasStateDescription(lineup.last().name))
        compose.onNodeWithText(lineup.last().name).assertIsDisplayed()
        hold(KeyEvent.KEYCODE_MEDIA_REWIND)
        browser.assert(hasStateDescription(lineup.first().name))
        hold(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(lineup.last().id, chosen?.id)
        assertNull(playback.state.value.playing)
    }

    @Test fun groupPinPreservesHighlightAndReordersOnlyWhenReturning() {
        val names = List(232) { "Group $it" }
        var pinned by mutableStateOf(emptySet<String>())
        val anchors = mutableMapOf<String, String>()
        compose.setContent { TellyHoTheme {
            val data = FireTvPlayerData(channels = listOf(current), groups = pinned.toList() + (names - pinned),
                selectedGroup = names[116], pinnedGroups = pinned, pinnableGroups = names.toSet(),
                togglePin = { pinned = pinned + it }, loadGroup = { fail("Unexpected group change") })
            FireTvChannelBrowser(current.id, data, anchors, { fail("Unexpected tune") }, { fail("Unexpected guide") }, {})
        } }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        val groups = compose.onNodeWithContentDescription("Channel groups")
        groups.assert(hasStateDescription(names[116]))
        compose.onNodeWithText("Hold Select to pin group").assertIsDisplayed()
        hold(KeyEvent.KEYCODE_DPAD_CENTER)
        groups.assert(hasStateDescription(names[116]))
        compose.onNodeWithText("Hold Select to unpin group").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_UP)
        groups.assert(hasStateDescription(names[115]))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        groups.assert(hasStateDescription(names.first()))
        back()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        groups.assert(hasStateDescription(names[116]))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        groups.assert(hasStateDescription(names.first()))
    }

    @Test fun removingAFavouriteLeavesTheNearestChannelFocused() {
        val list = List(35) { current.copy(id = "station$it", name = "Station $it") }
        var items by mutableStateOf(list)
        val anchors = mutableMapOf<String, String>()
        compose.setContent { TellyHoTheme {
            val data = FireTvPlayerData(channels = items, selectedGroup = "Favourites",
                favouriteIds = items.mapTo(hashSetOf()) { it.id }, favourite = { removed -> items = items - removed })
            FireTvChannelBrowser(list[20].id, data, anchors, { fail("Unexpected tune") }, { fail("Unexpected guide") }, {})
        } }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        val browser = compose.onNodeWithContentDescription("Channel browser")
        browser.assert(hasStateDescription(list[21].name))
        compose.onNodeWithText("Hold Select to remove favourite").assertIsDisplayed()
        hold(KeyEvent.KEYCODE_DPAD_CENTER)
        browser.assertIsFocused().assert(hasStateDescription(list[22].name))
        assertEquals(34, items.size)
    }

    @Test fun classicSelectShowsPlaybackControlsAndASecondSelectOpensTheGuide() {
        showClassic()
        compose.onNodeWithContentDescription("Pause").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        assertEquals(0, guideRequests)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, guideRequests)
    }

    @Test fun classicDownShowsRecentChannelsUntilBackAndReturnsFocusToTheShortcut() {
        showClassic()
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
    @Test fun catchupMenuStillOpensTheGuideInsteadOfLiveShortcuts() {
        show(Programme("offline", "news", "Earlier bulletin", 1_000, 3_601_000))
        press(KeyEvent.KEYCODE_MENU)
        assertEquals(1, guideRequests)
        compose.onNodeWithText("Quick actions").assertDoesNotExist()
        assertNull(playback.state.value.playing)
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
        resetGuidePreferences(compose.activity)
    } }

    @Test fun groupsPreviewBesideTheOriginalPlayerAndRightOpensTheHighlightedGroup() {
        val activity = compose.activity
        val store = activity.library.repository.store
        val names = listOf("North Star", "Pacific Sport", "Vista", "World Report", "Arc Cinema", "Wild Planet",
            "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena")
        val titles = listOf("The deep blue", "Saturday night football", "The little things", "Around the world",
            "The long way home", "In the shadow of the mountain", "On the waterfront", "Custom classics",
            "Our solar system", "Opening night", "The secret life of bees", "Final whistle")
        val now = System.currentTimeMillis()
        compose.runOnIdle {
            resetGuidePreferences(activity)
            val channels = seedGuide(activity).mapIndexed { index, row -> row.copy(name = names[index]) } +
                (1..232).map { Channel(id = "station-$it", sourceId = "fixture", key = "station-$it",
                    order = it + 8, name = "Regional TV $it", category = "Regional television $it") }
            store.stage(channels)
            store.commitCatalogue("fixture")
            store.writableDatabase.execSQL("DELETE FROM programmes WHERE sourceId='fixture'")
            val listings = channels.take(8).flatMapIndexed { index, channel ->
                (0..5).map { offset ->
                    val start = now - 900_000 + offset * 1_800_000L
                    Programme("fixture", channel.epg, titles[(index + offset) % titles.size], start, start + 1_800_000,
                        "A journey to the remotest corners of the planet in search of the world's most elusive wildlife.")
                }
            }
            store.stageGuide(listings, "fixture")
            store.commitGuide("fixture", "fixture", 3)
            activity.library.reload()
            activity.playback.play(channels.first())
            activity.playback.guide(true)
        }
        compose.waitUntil(15000) {
            compose.waitForIdle()
            activity.library.state.value.categories.size == 234 && activity.playback.state.value.error.isNotBlank()
        }
        compose.onNodeWithContentDescription(names.first()).assertIsFocused()
        val video = compose.runOnIdle { requireNotNull(findPlayer(activity.window.decorView)) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNode(hasText(titles.first()) and isFocused()).assertIsDisplayed()
        compose.runOnIdle { captureApp(activity, "fire-tv-guide-playing") }
        press(KeyEvent.KEYCODE_BACK)
        val drawer = compose.onNodeWithContentDescription("Channel groups").assertIsFocused().fetchSemanticsNode()
        assertTrue(drawer.size.height >= 500)
        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
        compose.waitUntil(5000) { compose.onAllNodesWithText("240").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            assertSame(video, findPlayer(activity.window.decorView))
            captureApp(activity, "fire-tv-guide-workspace")
            val position = IntArray(2)
            video.getLocationInWindow(position)
            assertTrue(position[0] >= drawer.boundsInRoot.right)
        }
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        compose.onNodeWithContentDescription("Channel groups").assert(!hasStateDescription("All channels"))
        press(KeyEvent.KEYCODE_MEDIA_REWIND)
        compose.onNodeWithContentDescription("Channel groups").assert(hasStateDescription("All channels"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.mainClock.advanceTimeBy(250)
        compose.waitUntil(10000) {
            compose.waitForIdle()
            activity.library.state.value.items.size == 6
        }
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("Entertainment"))
        compose.onNodeWithContentDescription(names[6]).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(activity.library.guideDefaults().selectedGroups.isEmpty())
            assertSame(video, findPlayer(activity.window.decorView))
            captureApp(activity, "fire-tv-guide-group-preview")
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Channel groups").assertDoesNotExist()
        compose.onNodeWithContentDescription(names.first()).assertIsFocused().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("Entertainment", activity.library.guideDefaults().category)
            assertSame(video, findPlayer(activity.window.decorView))
            assertEquals("channel-1", activity.playback.state.value.playing?.item?.id)
            val position = IntArray(2)
            video.getLocationInWindow(position)
            assertTrue(position[0] < 25)
            activity.playback.stop()
        }
        compose.onNodeWithContentDescription(names.first()).assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("Entertainment"))
        compose.waitUntil(5000) { compose.onAllNodesWithText("240").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { captureApp(activity, "fire-tv-guide-drawer") }
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithContentDescription("Channel groups").assert(hasStateDescription("All channels"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(10000) {
            compose.waitForIdle()
            activity.library.state.value.items.size >= 120
        }
        assertEquals("", activity.library.state.value.filters.category)
        compose.onNodeWithContentDescription("Channel groups").assertIsDisplayed().assert(hasStateDescription("All channels"))
        compose.onNodeWithContentDescription(names.first()).assertIsFocused()
        compose.runOnIdle { captureApp(activity, "fire-tv-guide-beside") }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription(names[1]).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused().assert(hasStateDescription("All channels"))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Channel groups").assertDoesNotExist()
        compose.onNodeWithContentDescription(names.first()).assertIsFocused()
        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun backOpensGuideFromAnErrorAndRemoteSelectionKeepsItOpen() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            compose.activity.playback.play(channels.first())
        }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 8 && compose.activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithText("Retry").assertIsFocused()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNode(hasText("Programme 1") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNode(hasText("Programme 2") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNode(hasText("Programme 3") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("Channel 3 FHD").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNode(hasText("Programme 3") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNode(hasText("Programme 2") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals("channel-2", compose.activity.playback.state.value.playing?.item?.id)
            assertTrue(compose.activity.playback.state.value.guide)
        }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Channel groups").assertIsFocused()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()
        compose.runOnIdle { assertFalse(compose.activity.playback.state.value.fullscreen) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Stay").assertIsFocused().performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionCenter) }
        compose.onNodeWithText("Exit").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(compose.activity.isFinishing)
            assertEquals("channel-2", compose.activity.playback.state.value.playing?.item?.id)
        }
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
