package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FireTvFavouritesTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val preferences get() = context.getSharedPreferences("test-groups", Context.MODE_PRIVATE)
    private lateinit var store: LibraryStore
    private val rows = listOf("Coast HD", "Field FHD", "Hill Full HD", "Hill 1080p", "River UHD").mapIndexed { i, name ->
        Channel(id = "c$i", name = name, key = i.toString(), sourceId = "local",
            category = if (i < 2) "Sport" else "Documentaries", catchupDays = i % 2, order = i)
    }

    @Before fun seed() {
        context.deleteDatabase("tv-setup-test.db")
        store = LibraryStore(context, TestSecrets(), "tv-setup-test.db")
        store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('local','Test TV','xtream','test')")
        store.stage(rows)
        store.commitCatalogue("local")
    }
    @After fun close() {
        store.close()
        context.deleteDatabase("tv-setup-test.db")
        preferences.edit().clear().commit()
    }

    @Test fun savedGroupsAreScopedOrderedUniqueAndIgnoreMissingNames() {
        val groups = listOf("Group 10", "Group 2", "Paris | Film", "Cinema, 4K", "Group 1")
        FireTvGroups.load(preferences, "local").toggle("Paris | Film").toggle("Gone").toggle("Cinema, 4K")
            .visit("Group 10").visit("Group 1").visit("Paris | Film").visit("Group 10")
        assertEquals(listOf("Paris | Film", "Cinema, 4K", "Group 10", "Group 1", "Group 2"),
            FireTvGroups.load(preferences, "local").ordered(groups))
        assertEquals(listOf("Cinema, 4K", "Group 1", "Group 2", "Group 10", "Paris | Film"),
            FireTvGroups.load(preferences, "other").ordered(groups))
        assertFalse("Cinema, 4K" in FireTvGroups.load(preferences, "local").toggle("Cinema, 4K").pinned)
    }

    @Test fun overlappingPagesAfterAnImportReloadInsteadOfDuplicatingAChannelKey() {
        val before = rows.take(3)
        val updated = listOf(rows[4]) + rows.take(4)
        assertEquals(updated, before.appendTvPage(updated.drop(3)) { updated })
        assertEquals(rows, before.appendTvPage(rows.drop(3)) { error("Unchanged pages should append") })
    }

    @Test fun pagingKeepsCurrentAndNewListingsWithoutHoldingTheWholeGuideInMemory() {
        val old = (1..96).associate { "epg$it" to emptyList<Programme>() }
        val page = (97..120).associate { "epg$it" to emptyList<Programme>() }
        val state = LibraryState(programmes = old, guideBuffer = GuideBuffer(rows = old.filterKeys { it == "epg93" }))
        val kept = state.withTvPageListings(page, setOf("epg95"))
        assertEquals(page.keys + setOf("epg93", "epg95"), kept.keys)
    }

    @Test fun reversingTheGuideCanReuseRecentRowsButNeverStaleOrOutOfWindowRows() {
        val schedules = (1..48).associate { "channel$it" to listOf(Programme("local", "$it", "Earlier", 1, 5)) }
        val original = GuideBuffer(0, 100, schedules)
        val next = (31..62).associate { "channel$it" to emptyList<Programme>() }
        val buffer = original.withTvRows(0, 100, next, setOf("channel2"))
        assertEquals(48, buffer.rows.size)
        assertSame(schedules.getValue("channel1"), buffer.rows.getValue("channel1"))
        assertFalse("channel2" in buffer.rows)
        assertTrue(buffer.rows.getValue("channel31").isEmpty())
        assertEquals(next, buffer.withTvRows(1, 101, next, emptySet()).rows)
    }

    @Test fun picksAcrossSearchesKeepExistingSlotsMissingStationsAndSelectionOrder() {
        store.toggleFavourite(rows[4])
        store.toggleFavourite(rows[0])
        store.toggleFavourite(rows[1])
        val before = store.favourites()
        store.writableDatabase.execSQL("UPDATE items SET available=0 WHERE id='c1'")
        val stations = store.tvStations("local")
        val matches = stations.matching("doc hill", catchup = false, fullHd = true)
        assertEquals(listOf("c2", "c3"), matches.map { it.id })
        assertEquals(listOf("c3"), stations.matching("hill", true, true).map { it.id })
        assertTrue(stations.matching("UHD", false, true).isEmpty())
        val changes = stations.changes(linkedSetOf("c0", "c3", "c2"))
        assertEquals("c0", store.applyTvFavourites(changes, "local"))
        val saved = store.favourites()
        assertEquals(listOf("c0", "c1", "c3", "c2"), saved.map { it.itemId })
        assertEquals(before[1].id, saved[0].id)
        assertNull(saved[1].channel)
        assertEquals(before[2].id, saved[1].id)
        assertEquals("fhd", saved[2].quality)
        assertTrue(saved[2].catchup)
    }

    @Test fun aRefreshWhileEditingCannotPartiallyApplyTheSelectionOrRemoveAReplacedSlot() {
        store.toggleFavourite(rows[0])
        val snapshot = store.tvStations("")
        val changes = snapshot.changes(linkedSetOf("c1", "c2"))
        store.writableDatabase.execSQL("UPDATE items SET available=0 WHERE id='c2'")
        assertThrows(IllegalStateException::class.java) { store.applyTvFavourites(changes, "") }
        assertEquals(listOf("c0"), store.favourites().map { it.itemId })
        store.writableDatabase.execSQL("UPDATE favourites SET itemId='c3' WHERE itemId='c0'")
        assertThrows(IllegalStateException::class.java) { store.applyTvFavourites(snapshot.changes(emptySet()), "") }
        assertEquals(listOf("c3"), store.favourites().map { it.itemId })
    }

    @Test fun allChannelsAndCatchupReachTheFinalRowAcross232GroupsAnd13000Stations() {
        store.writableDatabase.execSQL("DELETE FROM items")
        store.writableDatabase.execSQL("""
            WITH RECURSIVE stations(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM stations WHERE n<13000)
            INSERT INTO items(id,sourceId,key,type,name,category,epg,logo,description,extension,catchupDays,sortOrder,
                              added,year,genres,available,parentId,season,episode,duration,streamCipher)
            SELECT 's'||n,'local',n,'live','Station '||n||' FHD','Group '||((n-1)%232+1),'','','','ts',
                   CASE WHEN n%2=0 THEN 7 ELSE 0 END,n,0,'','',1,'',0,0,0,'cipher-'||n FROM stations
        """.trimIndent())
        val categories = store.categories("live")
        assertEquals(232, categories.size)
        val paging = store.readableDatabase.rawQuery("""
            EXPLAIN QUERY PLAN SELECT i.id,i.name,i.category,i.logo FROM items i
            WHERE i.available=1 AND i.type='live' ORDER BY i.sortOrder,i.id LIMIT 120 OFFSET 12960
        """.trimIndent(), null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }.joinToString()
        }
        assertTrue(paging, paging.contains("tv_live_order") && !paging.contains("TEMP B-TREE"))
        val all = Filters().availableGuideGroups(categories, emptyList(), "", false)
        assertTrue(all.selectedGroups.isEmpty())
        assertFalse(all.favourites)
        val last = store.tvGuideRows(all, emptyList(), throughChannel = "s13000")
        assertEquals(13000, last.size)
        assertEquals("cipher-13000", last.last().streamCipher)
        assertEquals("s13000", store.tvGuideRows(all, emptyList(), offset = 12999).single().id)
        assertEquals(6500, store.tvLineup(all.copy(catchup = true)).channels.size)
        assertEquals("s13000", store.tvStations("").matching("Station 13000", true, true).single().id)
    }
}
