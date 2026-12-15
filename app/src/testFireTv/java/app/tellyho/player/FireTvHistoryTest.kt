package app.tellyho.player

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FireTvHistoryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorded = mutableListOf<String>()
    private val history = FireTvHistory(scope, { 10 }, { recorded.add(it) })
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var store: LibraryStore
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val rows = (1..8).map {
        Channel(id = "ch$it", sourceId = "tv", key = it.toString(), name = "Station $it", order = it,
            category = if (it <= 4) "Local" else "Sport", catchupDays = it % 2, streamCipher = "encrypted-$it")
    }

    @Before fun prepare() {
        context.deleteDatabase("tv-history-test.db")
        store = LibraryStore(context, TestSecrets(), "tv-history-test.db")
        store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('tv','Television','xtream','test')")
        store.stage(rows)
        store.commitCatalogue("tv")
    }

    @After fun close() {
        scope.cancel()
        store.close()
        context.deleteDatabase("tv-history-test.db")
    }

    @Test fun recallIsImmediateAndDistinctWhileHistoryExcludesSurfingAndBuffering() {
        history.playing("ch2")
        main.idleFor(1, TimeUnit.SECONDS)
        history.reset()
        history.playing("ch3")
        assertEquals(listOf("ch3", "ch2"), history.lastTwo.value)
        main.idleFor(4, TimeUnit.SECONDS)
        history.playing(null)
        main.idleFor(20, TimeUnit.SECONDS)
        assertTrue(recorded.isEmpty())
        history.playing("ch3")
        main.idleFor(6, TimeUnit.SECONDS)
        assertEquals(listOf("ch3"), recorded)
        history.playing(null)
        history.playing("ch3")
        main.idleFor(12, TimeUnit.SECONDS)
        assertEquals(listOf("ch3"), recorded)
        history.reset()
        assertEquals(listOf("ch3", "ch2"), history.lastTwo.value)
        history.playing("ch2")
        assertEquals(listOf("ch2", "ch3"), history.lastTwo.value)
        history.playing("ch3")
        assertEquals(listOf("ch3", "ch2"), history.lastTwo.value)
    }

    @Test fun recallSkipsMissingChannelsAndPrioritisesTheLastSuccessfulTuneOverDatabaseWrites() {
        store.recordLive("ch4", 2000)
        store.recordLive("ch1", 5000)
        assertEquals(listOf("ch2", "ch1", "ch4"), store.tvHistory(listOf("ch3", "ch2"),
            store.recent(), "ch3").map { it.id })
        assertEquals(listOf("ch1", "ch4"), store.tvHistory(listOf("ch3", "gone"),
            store.recent(), "ch3").map { it.id })
        assertEquals("ch3", store.tvHistory(listOf("ch3", "ch2"), store.recent(), "failed").first().id)
    }

    @Test fun anEmptyFavouriteListOpensAllChannelsAndProviderGroupsFollowPinAndHistoryOrder() {
        val lineup = store.tvLineup(Filters())
        assertEquals("All channels", lineup.selected)
        assertEquals(rows.map { it.id }, lineup.channels.map { it.id })
        val shortcuts = FireTvGroups.load(context.getSharedPreferences("history-browser", Context.MODE_PRIVATE), "test")
            .toggle("Sport").visit("Local")
        assertEquals(listOf("All channels", "Sport", "Local"), lineup.orderedGroups(shortcuts, hasFavourites = false))
        assertEquals(listOf("Favourites", "All channels", "Sport", "Local"), lineup.orderedGroups(shortcuts, hasFavourites = true))
        val favourites = lineup.groups.getValue("Favourites")
        store.toggleFavourite(rows[5])
        assertEquals(listOf(rows[5].id), store.tvLineup(favourites).channels.map { it.id })
    }

    @Test fun completedGuideIsReusedOnlyForMatchingUnfilteredRows() {
        val all = Filters(favourites = false)
        val guide = LibraryState(section = Section.Guide, loading = false, guideEnd = true,
            displayedGuideFilters = all.copy(limit = 0), items = rows)
        assertSame(rows, store.tvLineup(all, guide).channels)
        assertNotSame(rows, store.tvLineup(all, guide.copy(guideEnd = false)).channels)
        assertEquals(rows.take(4).map { it.id }, store.tvLineup(all.copy(category = "Local"), guide).channels.map { it.id })
    }

    @Test fun browserAndGuideUseTheSameGroupOrderingAndKeepEncryptedM3uData() {
        for (i in listOf(5, 1, 6, 3)) store.toggleFavourite(rows[i - 1])
        val favourites = store.tvLineup(Filters(favourites = true, catchup = true))
        assertEquals("Favourites", favourites.selected)
        assertEquals(listOf("ch5", "ch1", "ch3"), favourites.channels.map { it.id })
        assertTrue(favourites.channels.all { it.favourite })
        val sports = store.tvLineup(favourites.groups.getValue("Sport"))
        assertEquals("Sport", sports.selected)
        assertEquals(listOf("ch5", "ch7"), sports.channels.map { it.id })
        assertEquals("encrypted-7", sports.channels.last().streamCipher)
        val all = Filters(favourites = false, groups = setOf("Local", "Sport"))
        val pages = (0..6 step 3).flatMap { store.tvChannels(all, 3, offset = it) }
        assertEquals(rows.map { it.id }, pages.map { it.id })
        assertEquals(pages.map { it.id }, store.tvLineup(all).channels.map { it.id })
    }
}
