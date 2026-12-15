package app.tellyho.player

import android.os.Looper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun freshGuide() { resetGuidePreferences(compose.activity) }
    @After fun clearLibrary() { compose.runOnIdle {
        compose.activity.library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    } }

    @Test fun homeReplacesSixFavouritesWithOnlyTheLatestSixWatchedChannelsAndTheirCurrentShows() {
        val library = compose.activity.library
        val store = library.repository.store
        lateinit var channels: List<Channel>
        compose.runOnIdle {
            channels = seedGuide(compose.activity)
            channels.forEach { store.toggleFavourite(it) }
            val now = System.currentTimeMillis()
            store.stageGuide(channels.map { Programme("fixture", it.epg, "Live ${it.key}", now - 60_000, now + 600_000) }, "live")
            store.commitGuide("fixture", "live", 3)
            library.navigate(Section.Home)
        }
        compose.waitUntil(10_000) { compose.activity.library.state.value.homeChannels.isNotEmpty() }
        assertEquals(channels.take(6).map { it.id }, library.state.value.homeChannels.map { it.id })

        library.repository.recordLive(channels.first().id)
        compose.waitUntil(10_000) { compose.activity.library.state.value.recent.size == 1 }
        assertEquals(channels.first().id, library.state.value.homeChannels.single().id)

        compose.runOnIdle {
            val now = System.currentTimeMillis()
            channels.forEachIndexed { index, channel -> store.recordLive(channel.id, now + index) }
            library.repository.changed()
        }
        compose.waitUntil(10_000) { compose.activity.library.state.value.recent.size == channels.size }
        val state = library.state.value
        assertEquals(channels.takeLast(6).reversed().map { it.id }, state.homeChannels.map { it.id })
        val scheduled = if (BuildConfig.IS_FIRE_TV) channels else channels.takeLast(6)
        assertEquals(scheduled.associate { "fixture:${it.epg}" to "Live ${it.key}" }, state.homeProgrammes.mapValues { it.value.single().title })
    }

    @Test fun advanceListingsComeFromLocalStorageAndRefreshEvenWhenTheChannelsHaveNotChanged() {
        val library = compose.activity.library
        val store = library.repository.store
        val hour = 3_600_000L
        val start = library.state.value.guideStart
        lateinit var channel: Channel
        val twoDays = Programme("fixture", "1", "Two days ahead", start + 48 * hour, start + 49 * hour)
        val threeDays = Programme("fixture", "1", "Three days ahead", start + 72 * hour, start + 73 * hour)
        compose.runOnIdle {
            channel = seedGuide(compose.activity).first()
            store.supplementGuide(channel, listOf(twoDays, threeDays))
            library.repository.changed()
        }
        compose.waitUntil(10_000) { twoDays in compose.activity.library.state.value.guideListings(channel) }
        val loaded = library.state.value
        assertFalse(twoDays in loaded.programmes["fixture:1"].orEmpty())
        assertFalse(threeDays in loaded.guideListings(channel))
        assertTrue(loaded.guideListings(channel).any { it.title == "Programme 1" })

        val revised = twoDays.copy(title = "Revised title")
        compose.runOnIdle {
            store.supplementGuide(channel, listOf(revised))
            library.repository.changed()
        }
        compose.waitUntil(10_000) { revised in compose.activity.library.state.value.guideListings(channel) }
        assertFalse(twoDays in library.state.value.guideListings(channel))

        compose.runOnIdle {
            library.prefetchGuide(listOf(channel), start - 48 * hour, start - 45 * hour)
            library.guideTime(threeDays.start)
        }
        compose.waitUntil(10_000) { threeDays in compose.activity.library.state.value.programmes["fixture:1"].orEmpty() }
        compose.waitUntil(10_000) { compose.activity.library.state.value.guideBuffer.end > threeDays.end }
        assertTrue(threeDays in library.state.value.guideListings(channel))
        assertEquals(threeDays.start, library.state.value.guideStart)
    }

    @Test fun aFreshSupplementWinsOverStalePrefetchedRowsWithoutDiscardingUpcomingShows() {
        val channel = Channel("one", "fixture", "1", name = "Channel 1", epg = "1")
        val original = Programme("fixture", "1", "First title", 100, 200)
        val revised = original.copy(title = "Updated title")
        val later = original.copy(title = "Later", start = 200, end = 300)
        val state = LibraryState(programmes = mapOf("fixture:1" to listOf(revised)),
            guideBuffer = GuideBuffer(0, 400, mapOf("fixture:1" to listOf(original, later))))

        assertEquals(listOf(revised, later), state.guideListings(channel))
    }

    @Test fun returningHomeRefreshesItsShelvesAndOpeningTheGuideResetsSearchWithoutExtraBackSteps() {
        val library = compose.activity.library
        val store = library.repository.store
        val film = Channel("film", "fixture", "film", type = "movie", name = "Feature")
        val series = Channel("series", "fixture", "series", type = "series", name = "Episodes")
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            store.toggleFavourite(channels[1])
            val now = System.currentTimeMillis()
            store.stageGuide(listOf(Programme("fixture", "2", "Programme 2", now - 60_000, now + 600_000)), "current")
            store.commitGuide("fixture", "current", 3)
            store.stage(listOf(film, series))
            store.commitCatalogue("fixture", setOf("movie", "series"))
            library.navigate(Section.Search)
            library.searchMode(true)
            library.filter { it.copy(search = "Programme 4") }
            library.filter { it.copy(search = "Programme 2") }
        }
        // The view model's search delay runs on Android's main looper, outside the Compose frame clock.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        compose.waitUntil(10_000) { compose.activity.library.state.value.programmeResults.singleOrNull()?.first?.title == "Programme 2" }
        compose.runOnIdle {
            library.openGuide()
            assertEquals("", library.state.value.filters.search)
            assertFalse(library.state.value.programmeSearch)
        }
        compose.waitUntil(10_000) { compose.activity.library.state.value.items.singleOrNull()?.id == "channel-2" }
        compose.runOnIdle {
            library.openGuide()
            assertTrue(library.back())
            assertEquals(Section.Search, library.state.value.section)
            store.progress(film, 120_000, 600_000)
            library.navigate(Section.Home)
        }
        compose.waitUntil(10_000) { compose.activity.library.state.value.unfinished.singleOrNull()?.position == 120_000L }
        val home = library.state.value
        assertEquals("film", home.films.single().id)
        assertEquals("series", home.series.single().id)
        assertEquals("channel-2", home.homeChannels.single().id)
        assertEquals("Programme 2", home.homeProgrammes.getValue("fixture:2").single().title)
    }
}
