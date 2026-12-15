package app.tellyho.player

import androidx.activity.ComponentActivity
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After fun clean() {
        compose.runOnIdle {
            val repository = compose.activity.library.repository
            repository.preferences.edit().remove("sort.Movies").remove("sort.Series").commit()
            repository.store.deleteSource("fixture")
        }
    }

    private fun openLibrary() {
        compose.runOnIdle {
            val library = compose.activity.library
            val store = library.repository.store
            val channels = seedGuide(compose.activity)
            val names = listOf("BBC One HD", "Sky Sports Football", "ITV1 HD", "Channel 4", "ITV2 FHD", "BBC Two", "Local seven", "Local eight")
            val showsLive = listOf("Wild Isles", "Championship Football", "The Chase", "Grand Designs", "Family Guy", "Inside the Factory")
            val now = System.currentTimeMillis()
            store.stage(channels.mapIndexed { index, channel -> channel.copy(name = names[index]) })
            store.commitCatalogue("fixture")
            store.stageGuide(showsLive.mapIndexed { index, title ->
                val start = now - (9 + index * 17L) % 58 * 60_000
                Programme("fixture", channels[index].epg, title, start, start + 3_600_000)
            }, "latest")
            store.commitGuide("fixture", "latest", 3)
            channels.forEachIndexed { index, channel -> store.recordLive(channel.id, now - index) }
            val films = listOf("The Crossing", "Wind & Water", "Northern Lights", "A Quiet Harbour").mapIndexed { i, name ->
                Channel("m$i", "fixture", "film$i", "movie", name, year = "2025", genres = "Drama", duration = 6_000_000, imdbRating = if (i == 2) 81 else 0)
            }
            val shows = listOf("At the Edge", "Out of Town", "Night Skies", "The Last Mile").mapIndexed { i, name ->
                Channel("s$i", "fixture", "series$i", "series", name, year = "2026", genres = "Adventure")
            }
            store.stage(films + shows)
            store.commitCatalogue("fixture", setOf("movie", "series"))
            store.progress(films[0], 1_800_000L, 6_000_000L)
            store.progress(films[1], 4_140_000L, 6_000_000L)
            library.navigate(Section.Home)
        }
        compose.waitUntil(10000) { compose.activity.library.state.value.films.size == 4 }
    }

    @Test fun aFilmCanBeFoundSavedAndOpenedInMyListFromThePhone() {
        openLibrary()
        compose.onNodeWithText("Continue watching").assertIsDisplayed()
        compose.onNodeWithText("Recent channels").assertIsDisplayed()
        compose.onNodeWithText("Wild Isles").assertIsDisplayed()
        val lastChannel = compose.onNodeWithText("Inside the Factory").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(lastChannel.bottom < compose.onNodeWithText("Continue watching").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Local seven").assertDoesNotExist()
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-home") }
        compose.onNodeWithContentDescription("Search").performClick()
        compose.waitUntil(10000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasSetTextAction()).performTextInput("Northern")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(160))
        compose.waitUntil(10000) { compose.activity.library.state.value.items.singleOrNull()?.id == "m2" }
        val filters = compose.onNodeWithContentDescription("Search filters")
        filters.performScrollToNode(hasText("Offline"))
        compose.onNode(hasText("Offline") and hasAnyAncestor(hasContentDescription("Search filters"))).performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { programmeScope == "downloads" && items.isEmpty() } }
        compose.onNodeWithText("Search your downloaded films, episodes and catch-up.").assertIsDisplayed()
        filters.performScrollToNode(hasText("Films & series"))
        compose.onNodeWithText("Films & series").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { programmeScope == "media" && items.singleOrNull()?.id == "m2" } }
        compose.onNodeWithText("Northern Lights").performClick()
        compose.onNodeWithContentDescription("Add to my list").performClick()
        compose.waitUntil(10000) { "m2" in compose.activity.library.state.value.savedIds }
        compose.onNodeWithContentDescription("Close title details").performClick()
        compose.onNodeWithContentDescription("Home").performClick()
        compose.runOnIdle { assertEquals(Section.Home, compose.activity.library.state.value.section) }
        compose.waitUntil(10000) { !compose.activity.library.state.value.loading }
        compose.onNodeWithContentDescription("My list").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.MyList && !loading && myList.any { it.id == "m2" } } }
        compose.onNodeWithText("Northern Lights").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Remove from my list").assertIsDisplayed()
    }

    @Test fun offlineIsATabAndHomeKeepsAccessToDiscoveryAndLiveChannels() {
        openLibrary()
        compose.onNodeWithContentDescription("My list").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.MyList && !loading } }
        compose.onNodeWithText("Discover").assertIsDisplayed().performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.Discover && !loading } }
        compose.onNodeWithContentDescription("Offline").assertIsDisplayed().performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.Offline && !loading } }
        compose.onNodeWithContentDescription("Home").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.Home && !loading } }
        compose.onNodeWithText("Live TV").assertIsDisplayed().performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.run { section == Section.Live && items.size == 8 } }
    }

    @Test fun aPhoneCanChooseImdbOrderAndReturnToItWithoutChangingSeriesOrder() {
        openLibrary()
        compose.onNodeWithContentDescription("Films").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 4 }
        compose.onNodeWithText("Recently added").performClick()
        compose.onNodeWithText("IMDb rating").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.firstOrNull()?.id == "m2" }
        compose.onNodeWithContentDescription("Series").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.firstOrNull()?.type == "series" }
        compose.onNodeWithText("Recently added").assertIsDisplayed()
        compose.onNodeWithContentDescription("Films").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.firstOrNull()?.id == "m2" }
        compose.onNodeWithText("IMDb rating").assertIsDisplayed()
    }

    @Test fun thePhoneFilmGridOpensTheRightTitle() {
        openLibrary()
        compose.onNodeWithContentDescription("Films").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 4 }
        compose.onNodeWithText("Northern Lights").assertIsDisplayed()
        compose.onNodeWithText("IMDb 8.1").assertIsDisplayed()
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-films") }
        compose.onNodeWithText("Wind & Water").performClick()
        compose.onNodeWithText("Watch from start").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VersionPickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun missingProgrammeStillOffersOneTapLivePlaybackWithoutScrollingAcross() {
        val channels = (1..6).map { Channel("live$it", "tv", "key$it", name = "Station $it") }
        var selected: Channel? = null
        val state = LibraryState(sources = listOf(Source("tv", "TV", "xtream")), recent = channels)
        compose.setContent { TellyHoTheme {
            HomeScreen(state, { channel, programme -> assertNull(programme); selected = channel }, {}, {}, {})
        } }
        compose.onNodeWithText("Station 1").assertIsDisplayed()
        compose.onNodeWithText("Station 6").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(channels.last(), selected) }
    }

    @Test fun downloadingAMergedFilmOffersTheSourceWithoutStartingPlayback() {
        val plex = Channel("p", "server", "1", "movie", "The Crossing", quality = "4K", imdbRating = 77)
        val iptv = Channel("i", "iptv", "2", "movie", "The Crossing", quality = "HD")
        val state = LibraryState(detail = plex.copy(copies = listOf(plex, iptv)),
            sources = listOf(Source("server", "Cinema", "plex"), Source("iptv", "TV", "xtream")))
        var requested: Channel? = null
        compose.setContent { TellyHoTheme {
            DetailsDialog(state, { fail("Film was closed") }, download = { requested = it }) { _, _ -> fail("Played instead of saving") }
        } }
        compose.onNodeWithText("IMDb 7.7").assertIsDisplayed()
        compose.onNodeWithText("Download for offline").performClick()
        compose.onNodeWithText("Download from").assertIsDisplayed()
        compose.onNodeWithText("IPTV · TV · HD").performClick()
        compose.runOnIdle { assertEquals("i", requested?.id) }
    }

    @Test fun anEpisodeCanBeQueuedWithoutClosingTheSeasonAndAReadyCopyOpensOffline() {
        val series = Channel("s", "tv", "show", "series", "At the Edge")
        val episode = Channel("e1", "tv", "first", "episode", "First light", season = 1, episode = 1)
        val next = episode.copy(id = "e2", key = "second", name = "Rainfall", episode = 2)
        val state = LibraryState(detail = series, sources = listOf(Source("tv", "TV", "xtream")), episodes = listOf(episode, next))
        var selected = ""
        var open = false
        var dismissed = false
        compose.setContent { TellyHoTheme {
            DetailsDialog(state, { dismissed = true }, offlineStatus = mapOf("e2" to OfflineStatus.Ready),
                download = { selected = it.id }, openOffline = { open = true }) { _, _ -> fail("Unexpected playback") }
        } }
        compose.onNodeWithContentDescription("Download for offline · First light").performClick()
        compose.runOnIdle { assertEquals("e1", selected); assertFalse(dismissed) }
        compose.onNodeWithContentDescription("Ready offline · Rainfall").performClick()
        compose.runOnIdle { assertTrue(open); assertTrue(dismissed) }
    }

    @Test fun playUsesTheSelectedVersionWithOtherCopiesStillAvailable() {
        val plex = Channel("a", "server", "1", "movie", "The Crossing", quality = "4K")
        val iptv = Channel("b", "channels", "2", "movie", "The Crossing", quality = "HD")
        val title = plex.copy(copies = listOf(plex, iptv))
        val state = LibraryState(detail = title, sources = listOf(Source("server", "Cinema", "plex"), Source("channels", "Travel", "xtream")))
        var selected: Channel? = null
        var dismissed = false
        compose.setContent { TellyHoTheme { DetailsDialog(state, { dismissed = true }) { item, _ -> selected = item } } }
        compose.onNodeWithText("Change source · Plex · Cinema · 4K").performClick()
        compose.onNodeWithText("IPTV · Travel · HD").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertTrue(dismissed)
            assertEquals("b", selected?.id)
            assertEquals(2, selected?.versions?.size)
        }
    }
}
