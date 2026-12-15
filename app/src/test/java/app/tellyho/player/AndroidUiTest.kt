package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun capture(name: String) {
        val file = File("build/previews/$name.png"); file.parentFile?.mkdirs()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    @Test fun firstRunOffersAProviderConnectionWithoutRequiringAnAccount() {
        var add = false
        compose.setContent { TellyHoTheme { Row(Modifier.fillMaxSize()) {
            NavigationRail(Section.Home, false) {}
            Column(Modifier.weight(1f).padding(16.dp)) { HomeScreen(LibraryState(loading = false), { _, _ -> }, {}, { add = true }, {}) }
        } } }

        compose.onNodeWithText("Add a provider").assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertDoesNotExist()
        capture("android-first-run")
        compose.onNodeWithText("Add a provider").performClick()

        assertTrue(add)
    }
    @Test fun continueWatchingLabelsTheNextEpisodeAndPlaysItWithOneTap() {
        val next = Channel("episode", "tv", "3", "episode", "Sailing", season = 1, episode = 3, seriesTitle = "Waves")
        val state = LibraryState(sources = listOf(Source("tv", "Family", "xtream")), unfinished = listOf(next))
        var selected: Channel? = null
        compose.setContent { TellyHoTheme {
            HomeScreen(state, { item, _ -> selected = item }, {}, {}, {})
        } }

        compose.onNodeWithText("Next episode").assertIsDisplayed()
        compose.onNodeWithText("Waves").assertIsDisplayed()
        compose.onNodeWithText("S1 · E3").assertIsDisplayed()
        compose.onNodeWithText("Resume at", substring = true).assertDoesNotExist()
        capture("telly-ho-next-episode")
        compose.onNodeWithText("Sailing").performClick()
        assertEquals(next, selected)
    }

    @Test fun tappingAGuideProgrammeStartsPlaybackDirectly() {
        val now = System.currentTimeMillis()
        val hour = now / 3_600_000 * 3_600_000
        val one = Channel(id = "one", sourceId = "tv", key = "1", name = "BBC One FHD", epg = "one", catchupDays = 3, favourite = true)
        val two = one.copy(id = "two", key = "2", name = "BBC Two FHD", epg = "two")
        val programmes = mapOf("tv:one" to listOf(Programme("tv", "one", "The afternoon show", hour, hour + 3_600_000)), "tv:two" to listOf(Programme("tv", "two", "Great British journeys", hour, hour + 3_600_000)))
        var played = ""
        val state = LibraryState(section = Section.Guide, sources = listOf(Source("tv", "Family TV", "xtream")), items = listOf(one, two), guideStart = hour, programmes = programmes, loading = false)
        compose.setContent { TellyHoTheme { Row(Modifier.fillMaxSize()) {
            NavigationRail(Section.Guide, false) {}
            Column(Modifier.weight(1f).padding(13.dp)) { GuideScreen(state, false, {}, { channel, _ -> played = channel.id }, {}, {}, {}) }
        } } }

        compose.onNodeWithText("The afternoon show").assertIsDisplayed()
        compose.onNodeWithText("BBC1").assertIsDisplayed()
        compose.onNodeWithText("BBC2").assertIsDisplayed()
        capture("android-guide-phone")
        compose.onNodeWithText("The afternoon show").performClick()

        assertEquals("one", played)
    }

    @Test fun scrollingADenseGuideShowsNearbyListingsAndKeepsLongProgrammesThatOverlapTheScreen() {
        val anchor = 2_051_265_600_000L
        val start = anchor + 18 * 3_600_000L
        val news = Channel(id = "one", sourceId = "tv", key = "1", name = "News", epg = "one")
        val sport = news.copy(id = "two", key = "2", name = "Sport", epg = "two")
        val bulletins = (0 until 192).map { index ->
            val from = anchor + index * 900_000L
            Programme("tv", "one", "Bulletin $index", from, from + 900_000L)
        }
        val match = Programme("tv", "two", "Cricket", start - 3 * 3_600_000L, start + 8 * 3_600_000L)
        val state = LibraryState(section = Section.Guide, items = listOf(news, sport), guideStart = start, guideAnchor = anchor,
            programmes = mapOf("tv:one" to bulletins, "tv:two" to listOf(match)), loading = false)
        compose.setContent { TellyHoTheme { GuideScreen(state, false, {}, { _, _ -> }, {}, {}, {}) } }
        val timeline = compose.onNodeWithContentDescription("Guide timeline")
        compose.onNodeWithText("Bulletin 72").assertIsDisplayed()
        compose.onNodeWithText("Bulletin 96").assertDoesNotExist()

        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(900f, 0f) }

        compose.onNodeWithText("Bulletin 96").assertIsDisplayed()
        compose.onNodeWithText("Bulletin 72").assertDoesNotExist()
        compose.onNodeWithText("Cricket").assertIsDisplayed()
        val visibleTitle = compose.onNodeWithText("Cricket", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Long match must keep its title near the channel column: $visibleTitle", visibleTitle.left in 58f..85f && visibleTitle.width > 35f)
        assertTrue(compose.onAllNodesWithText("Bulletin ", substring = true).fetchSemanticsNodes().size < 36)

        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(-900f, 0f) }
        compose.onNodeWithText("Bulletin 72").assertIsDisplayed()
    }

    @Test fun guideShortcutsUseLocalWallTimeAcrossTheClocksChanging() {
        val zone = java.time.ZoneId.of("Europe/London")
        val now = java.time.Instant.parse("2026-03-28T15:26:00Z").toEpochMilli()
        val choices = guideShortcuts(now, zone).toMap()
        assertEquals(java.time.Instant.parse("2026-03-28T19:00:00Z").toEpochMilli(), choices["Tonight"])
        assertEquals(java.time.Instant.parse("2026-03-29T14:00:00Z").toEpochMilli(), choices["Tomorrow"])
    }

    @Test fun guideOptionsChangeDensityAndFollowAProgrammeWithoutInterruptingPlayback() {
        val start = 2_051_265_600_000L
        val channel = Channel("news", "source", "1", name = "News", epg = "one")
        val show = Programme("source", channel.epg, "Morning news", start, start + 3_600_000L)
        var followed = ""
        var played = false
        compose.setContent { TellyHoTheme {
            GuideScreen(LibraryState(section = Section.Guide, items = listOf(channel), guideStart = start,
                programmes = mapOf("source:one" to listOf(show))), false, {}, { _, _ -> played = true }, {}, {}, {},
                follow = { followed = it })
        } }
        val initial = compose.onNodeWithText(show.title).fetchSemanticsNode().boundsInRoot.height
        compose.onNodeWithContentDescription("Guide options").performClick()
        compose.onNodeWithText("Comfortable").performClick()
        assertTrue(compose.onNodeWithText(show.title).fetchSemanticsNode().boundsInRoot.height > initial)
        compose.onNodeWithText(show.title).performClick()
        compose.onNodeWithText("Follow programme").performClick()
        assertEquals("Morning news", followed)
        assertFalse(played)
    }

    @Test fun browsingALargeGuideRequestsListingsForOnlyTheRowsOnScreen() {
        val channels = (1..80).map { Channel(id = "channel-$it", sourceId = "tv", key = "$it", name = "Channel $it", epg = "epg-$it") }
        val start = 2_051_265_600_000L
        val requests = mutableListOf<Triple<List<Channel>, Long, Long>>()
        val localReads = mutableListOf<Triple<List<Channel>, Long, Long>>()
        val state = LibraryState(section = Section.Guide, items = channels, guideStart = start, loading = false)
        compose.setContent { TellyHoTheme {
            GuideScreen(state, false, {}, { _, _ -> }, {}, {}, {}, extendGuide = { visible, from, until ->
                requests.add(Triple(visible, from, until))
            }, prefetchGuide = { nearby, from, until ->
                localReads.add(Triple(nearby, from, until))
            })
        } }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle {
            assertEquals(channels.first(), requests.last().first.first())
            assertTrue(requests.last().first.size in 2..24)
            assertEquals(start, requests.last().second)
            assertTrue(requests.last().third in (start + 3_600_000)..(start + 10_800_000))
            assertTrue(localReads.last().first.containsAll(requests.last().first))
            assertTrue(localReads.last().first.size > requests.last().first.size)
            assertTrue(localReads.last().second <= start && localReads.last().third >= requests.last().third)
        }

        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and hasAnyAncestor(hasContentDescription("TV guide grid")))
            .performScrollToIndex(50)
        compose.mainClock.advanceTimeBy(500)

        compose.runOnIdle {
            assertTrue(channels[50] in requests.last().first)
            assertFalse(channels.first() in requests.last().first)
            assertTrue(channels[45] in localReads.last().first)
            assertTrue(localReads.last().first.containsAll(requests.last().first))
            assertFalse(channels.first() in localReads.last().first)
        }
    }
}
