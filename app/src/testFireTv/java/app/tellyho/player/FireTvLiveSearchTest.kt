package app.tellyho.player

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FireTvLiveIndexTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: LibraryStore
    private val now = 1_800_000_000_000L
    private fun show(epg: String, title: String, start: Int, end: Int) =
        Programme("fixture", epg, title, now + start * 60_000L, now + end * 60_000L)

    @Before fun seed() {
        store = LibraryStore(context, TestSecrets(), "test-live.db")
        store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('fixture','Local TV','xtream','test')")
        val channels = listOf(
            Channel("c1", "fixture", "1", name = "Sport HD", epg = "sport", category = "Sport"),
            Channel("c2", "fixture", "2", name = "Sport FHD", epg = "sport", category = "Sport"),
            Channel("c3", "fixture", "3", name = "News", epg = "news", category = "News"),
            Channel("c4", "fixture", "4", name = "100% Hits", category = "Music"),
            Channel("film", "fixture", "5", type = "movie", name = "Film", epg = "film"),
        )
        store.stage(channels)
        store.commitCatalogue("fixture")
        store.toggleFavourite(channels[1])
        store.stageGuide(listOf(
            show("sport", "World highlights", -20, 0),
            show("sport", "World final", 0, 25),
            show("sport", "World reaction", 25, 90),
            show("news", "World report", -50, 60),
            show("news", "World weather", 60, 61),
            show("news", "World headlines", 61, 90),
            show("film", "World film", -10, 90),
        ), "test")
        store.commitGuide("fixture", "test", 3, now)
    }

    @After fun close() {
        store.close()
        context.deleteDatabase("test-live.db")
    }

    @Test fun searchesAllGroupsIncludingUnfavouritedAndCapsTheFutureAtAnHour() = runBlocking {
        val index = store.liveIndex(now)
        val filters = Filters(search = "WORLD", favourites = true, category = "Sport")
        val matches = index.search(store, filters, LiveScope.All, now)
        assertEquals(listOf("World final", "World report", "World reaction", "World weather"), matches.rows.map { it.programme?.title })
        assertEquals(listOf("c2", "c3", "c2", "c3"), matches.rows.map { it.channel.id })
        assertTrue(matches.rows.first().channel.favourite)
        assertEquals(matches.rows.take(2), index.search(store, filters, LiveScope.Now, now).rows)
        assertEquals(matches.rows.takeLast(2), index.search(store, filters, LiveScope.Soon, now).rows)
        val limited = index.search(store, filters.copy(limit = 2), LiveScope.All, now)
        assertEquals(4, limited.total)
        assertEquals(matches.rows.take(2), limited.rows)
    }

    @Test fun findsNamedChannelsWithoutListingsAndFiltersSpecificVersions() = runBlocking {
        val index = store.liveIndex(now)
        val hits = index.search(store, Filters(search = "100%"), LiveScope.All, now)
        assertEquals("100% Hits", hits.rows.single().channel.name)
        assertNull(hits.rows.single().programme)
        val match = index.search(store, Filters(search = "Sport HD"), LiveScope.Now, now)
        assertEquals("c1", match.rows.single().channel.id)
        assertEquals("World final", match.rows.single().programme?.title)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvLiveSearchTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val library get() = compose.activity.library
    private val input get() = compose.onNodeWithText("Search programmes or channels")

    private fun waitForResults(term: String, expected: Int): LiveResults {
        // The ViewModel debounces keystrokes on the paused Android looper, outside the Compose clock.
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS) }
        try {
            compose.waitUntil(10000) {
                compose.waitForIdle()
                val state = library.state.value
                state.filters.search == term && !state.liveResults.searching
            }
        } catch (timeout: ComposeTimeoutException) {
            val state = library.state.value
            throw AssertionError("Expected $expected results for $term, got " + state.liveResults.total +
                " in " + state.section + " for " + state.filters.search + ", searching=" + state.liveResults.searching +
                ", failed=" + state.liveResults.failed, timeout)
        }
        val results = library.state.value.liveResults
        assertFalse("Live search database query failed", results.failed)
        assertEquals("Unexpected matches: " + results.rows.map { it.programme?.title ?: it.channel.name }, expected, results.total)
        return results
    }

    private fun press(code: Int) = compose.runOnIdle {
        val down = SystemClock.uptimeMillis()
        val view = compose.activity.window.decorView
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_DOWN, down))
        view.dispatchKeyEvent(dpadEvent(code, KeyEvent.ACTION_UP, down, 10))
    }

    @After fun cleanup() = compose.runOnIdle {
        compose.activity.playback.stop()
        library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    }

    @Test @Config(sdk = [28]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun allGroupsShowsMatchingProgrammesAndChannelsWithTheClosestFirst() {
        compose.runOnIdle {
            val store = library.repository.store
            store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('fixture','Local TV','xtream','test')")
            val stations = listOf("Shoreline HD", "Arena Sport", "World Report", "Valley One", "Orbit HD", "Garden Life")
            val categories = listOf("Documentaries", "Sport", "News", "Entertainment", "Science", "Lifestyle")
            val titles = listOf("World Beneath the Waves", "World Athletics", "World News Today",
                "The World in a Week", "Worlds Beyond Our Own", "Gardens Around the World")
            val channels = stations.mapIndexed { i, name ->
                Channel("station-$i", "fixture", "$i", name = name, category = categories[i], epg = "guide-$i", order = i)
            }
            val now = System.currentTimeMillis() / 60_000 * 60_000
            store.stage(channels)
            store.commitCatalogue("fixture")
            store.toggleFavourite(channels.first())
            store.stageGuide(channels.mapIndexed { i, channel ->
                val start = now + (i - 2) * 15 * 60_000L
                Programme("fixture", channel.epg, titles[i], start, start + 3_600_000L)
            }, "demo")
            store.commitGuide("fixture", "demo", 3)
            library.navigate(Section.Live)
            library.filter { it.copy(search = "world") }
        }
        waitForResults("world", 6)
        compose.onNodeWithText("World Beneath the Waves").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("World Athletics").assertIsFocused()
        compose.onNodeWithText("The World in a Week").assertIsDisplayed()
        compose.runOnIdle { captureApp(compose.activity, "fire-tv-live-search") }
    }

    @Test fun searchOpensWithoutTheKeyboardAndFutureShowsOfferRemindersWithoutTuning() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            val store = library.repository.store
            val now = System.currentTimeMillis()
            store.toggleFavourite(channels.first())
            store.stageGuide(listOf(Programme("fixture", "8", "Next fixture", now + 1_500_000L, now + 4_800_000L)), "next")
            store.commitGuide("fixture", "next", 3)
            library.navigate(Section.Home)
        }
        compose.onNodeWithContentDescription("Live search").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        input.assertIsFocused().assert(hasSetTextAction().not())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNode(hasSetTextAction()).performTextInput("fixture")
        assertEquals("Next fixture", waitForResults("fixture", 1).rows.single().programme?.title)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Next fixture").assertIsFocused()
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("fixture").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Remind me").assertIsFocused()
        compose.onNodeWithText("Watch channel now").assertIsDisplayed()
        compose.onNodeWithText("Show in guide").assertIsDisplayed()
        compose.onNodeWithText("Add to favourites").assertIsDisplayed()
        compose.runOnIdle { assertNull(compose.activity.playback.state.value.playing) }
    }
}
