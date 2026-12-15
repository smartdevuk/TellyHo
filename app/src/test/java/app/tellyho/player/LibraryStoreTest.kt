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

class TestSecrets : Secrets {
    override fun encrypt(value: String): String = java.util.Base64.getEncoder().encodeToString(value.toByteArray())
    override fun decrypt(value: String): String = String(java.util.Base64.getDecoder().decode(value))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryStoreTest {
    private lateinit var store: LibraryStore
    private lateinit var context: Context
    @Before fun setUp() { context = ApplicationProvider.getApplicationContext(); context.deleteDatabase("isolated-test.db"); store = LibraryStore(context, TestSecrets(), "isolated-test.db") }
    @After fun tearDown() { store.close(); context.deleteDatabase("isolated-test.db") }
    private fun source(id: String = "tv") { store.saveSource(id, "Family TV", "xtream", Connection("https://provider.example", "username", "private-password")) }
    private fun channel(key: String, name: String = "BBC One FHD", source: String = "tv", type: String = "live", order: Int = 0) = Channel(id = key, sourceId = source, key = key, type = type, name = name, epg = "BBCOne.uk", catchupDays = if (type == "live") 3 else 0, order = order)
    private fun import(items: List<Channel>, source: String = "tv") {
        val keys = store.keys(source)
        store.clearStaging(source); store.stage(items.map { it.copy(id = keys["${it.type}:${it.key}"] ?: it.id) }); store.commitCatalogue(source)
    }
    @Test fun localProvidersAndFavouritesSurviveClosingTheDatabaseWithoutALogin() {
        source(); import(listOf(channel("original"))); store.toggleFavourite(store.item("original")!!)
        store.close()

        store = LibraryStore(context, TestSecrets(), "isolated-test.db")

        assertEquals("private-password", store.connection("tv").password)
        assertEquals("original", store.favourites().single().channel?.key)
        store.readableDatabase.rawQuery("SELECT connection FROM sources", null).use { cursor -> cursor.moveToFirst(); assertFalse(cursor.getString(0).contains("private-password")) }
    }
    @Test fun aCustomProviderUserAgentIsEncryptedAndPersistsWithTheConnection() {
        store.saveSource("tv", "Family TV", "xtream", Connection("https://provider.example", "username", "private-password",
            "https://provider.example/guide.xml", "  FamilyPlayer/1.0 (Android)  "))
        store.close()

        store = LibraryStore(context, TestSecrets(), "isolated-test.db")

        val connection = store.connection("tv")
        assertEquals("FamilyPlayer/1.0 (Android)", connection.userAgent)
        assertEquals("username", connection.username)
        assertEquals("private-password", connection.password)
        assertEquals("https://provider.example/guide.xml", connection.epg)
        store.readableDatabase.rawQuery("SELECT connection FROM sources", null).use { cursor ->
            cursor.moveToFirst()
            assertFalse(cursor.getString(0).contains("FamilyPlayer"))
            assertFalse(cursor.getString(0).contains("private-password"))
        }
    }
    @Test fun olderSavedConnectionsDefaultToAutomaticWithoutLosingTheirCredentials() {
        source()
        val legacy = org.json.JSONObject().put("address", "https://provider.example").put("username", "username")
            .put("password", "private-password").put("epg", "https://provider.example/guide.xml")
        store.writableDatabase.execSQL("UPDATE sources SET connection=? WHERE id=?", arrayOf(TestSecrets().encrypt(legacy.toString()), "tv"))

        val connection = store.connection("tv")

        assertEquals("", connection.userAgent)
        assertEquals("username", connection.username)
        assertEquals("private-password", connection.password)
        assertEquals("https://provider.example/guide.xml", connection.epg)
    }
    @Test fun invalidUserAgentHeadersCannotOverwriteAnExistingConnection() {
        source()
        for (invalid in listOf("FamilyPlayer\r\nInjected: value", "Family\tPlayer", "Family\u0000Player", "Family\u007fPlayer", "Family\u00e9Player", "x".repeat(257))) {
            assertThrows(IllegalArgumentException::class.java) {
                store.saveSource("tv", "Changed name", "xtream", Connection("https://different.example", "changed", "changed", userAgent = invalid))
            }
            assertEquals("Family TV", store.source("tv")!!.name)
            assertEquals("https://provider.example", store.connection("tv").address)
            assertEquals("private-password", store.connection("tv").password)
        }
        store.saveSource("tv", "Family TV", "xtream", Connection("https://provider.example", "username", "private-password", userAgent = "   "))
        assertEquals("", store.connection("tv").userAgent)
    }
    @Test fun recentChannelsKeepWatchOrderAcrossRestartsAndSkipUnwatchedOrUnavailableChannels() {
        source()
        val first = channel("one")
        val second = channel("two", "BBC Two")
        val unwatched = channel("news", "News")
        val film = channel("film", "A film", type = "movie")
        import(listOf(first, second, unwatched, film))
        store.toggleFavourite(unwatched)
        assertTrue(store.recent().isEmpty())

        store.recordLive(first.id, 1000); store.recordLive(second.id, 2000); store.recordLive(first.id, 3000)
        store.recordLive(first.id, 1500); store.recordLive(film.id, 4000)
        store.close(); store = LibraryStore(context, TestSecrets(), "isolated-test.db")
        assertEquals(listOf(first.id, second.id), store.recent().map { it.id })

        import(listOf(second, unwatched, film))
        assertEquals(listOf(second.id), store.recent().map { it.id })
    }
    @Test fun renumberedChannelsPreserveSavedSlotsAndOrder() {
        source(); import(listOf(channel("one"), channel("two", "BBC Two FHD")))
        store.toggleFavourite(store.item("one")!!); store.toggleFavourite(store.item("two")!!)
        val slots = store.favourites().map { it.id }.reversed(); store.orderFavourites(slots)

        import(listOf(channel("new-one"), channel("new-two", "BBC Two FHD")))

        assertEquals(slots, store.favourites().map { it.id })
        assertEquals(listOf("new-two", "new-one"), store.library("live", favouritesOnly = true).map { it.key })
    }
    @Test fun temporarilyMissingFavouritesKeepTheirPositionsAndReconnectLater() {
        source(); import(listOf(channel("one"))); store.toggleFavourite(store.item("one")!!)
        val slot = store.favourites().single().id
        import(listOf(channel("other", "BBC Two FHD")))

        assertNull(store.favourites().single().channel)
        assertTrue(store.library("live", favouritesOnly = true).isEmpty())
        import(listOf(channel("returned")))

        assertEquals(slot, store.favourites().single().id)
        assertEquals("returned", store.favourites().single().channel?.key)
    }
    @Test fun reusedProviderKeysCannotTurnAFavouriteIntoAnotherChannel() {
        source(); import(listOf(channel("100"))); store.toggleFavourite(store.item("100")!!)

        import(listOf(channel("100", "BBC Two FHD")))

        assertNull(store.favourites().single().itemId)
        assertEquals("BBC One FHD", store.favourites().single().name)
    }
    @Test fun incompleteImportsNeverReplaceTheWorkingLibrary() {
        source(); import(listOf(channel("one"))); store.toggleFavourite(store.item("one")!!)
        store.clearStaging("tv"); store.stage(listOf(channel("film", "Film", type = "movie")))

        assertTrue(runCatching { store.commitCatalogue("tv") }.isFailure)

        assertEquals("one", store.library("live").single().key)
        assertEquals("one", store.favourites().single().channel?.key)
        assertTrue(store.library("movie").isEmpty())
    }
    @Test fun savedOrderRejectsStaleOrDuplicatedPayloads() {
        source(); import(listOf(channel("one"), channel("two", "BBC Two"))); store.toggleFavourite(store.item("one")!!); store.toggleFavourite(store.item("two")!!)
        val original = store.favourites().map { it.id }

        assertTrue(runCatching { store.orderFavourites(listOf(original.first())) }.isFailure)
        assertTrue(runCatching { store.orderFavourites(listOf(original.first(), original.first())) }.isFailure)

        assertEquals(original, store.favourites().map { it.id })
    }
    @Test fun aLargeGuideKeepsBothEndsOfTheChannelListAndReturnsSharedListingsOnlyOnce() {
        source()
        val channels = (1..1000).map { channel("station-$it").copy(epg = "epg-$it") }
        val now = System.currentTimeMillis()
        store.stageGuide(listOf(
            Programme("tv", "epg-1", "First channel", now, now + 60_000),
            Programme("tv", "epg-1000", "Last channel", now, now + 60_000)
        ), "bulk")
        store.commitGuide("tv", "bulk", 3)

        val guide = store.guide(channels + channels.first().copy(id = "alternative"), now, now + 1)

        assertEquals(setOf("tv:epg-1", "tv:epg-1000"), guide.keys)
        assertEquals(listOf("First channel"), guide.getValue("tv:epg-1").map { it.title })
        assertEquals(listOf("Last channel"), guide.getValue("tv:epg-1000").map { it.title })
    }
    @Test fun guideAndProgrammeSearchStayWithinTheirProviderAndTimeWindow() {
        source(); source("other"); import(listOf(channel("one"))); import(listOf(channel("other-one", source = "other")), "other")
        val now = System.currentTimeMillis()
        store.stageGuide(listOf(Programme("tv", "BBCOne.uk", "My show", now - 60_000, now + 60_000)), "a"); store.commitGuide("tv", "a", 3)
        store.stageGuide(listOf(Programme("other", "BBCOne.uk", "Their show", now - 60_000, now + 60_000)), "b"); store.commitGuide("other", "b", 3)

        val guide = store.guide(listOf(store.item("one")!!), now, now + 1)

        assertEquals(listOf("My show"), guide.values.flatten().map { it.title })
        assertEquals(listOf("My show"), store.programmeSearch("My show", "soon").map { it.first.title })
        assertTrue(store.programmeSearch("%", "soon").isEmpty())
    }
    @Test fun continueWatchingSurvivesCatalogueRefreshAndCompletesAtTheEnd() {
        source(); import(listOf(channel("film", "Film", type = "movie"))); val film = store.item("film")!!; store.progress(film, 120_000, 600_000)

        import(listOf(channel("film", "Updated film", type = "movie")))

        assertEquals(120_000L, store.unfinished().single().position)
        store.progress(store.item("film")!!, 600_000, 600_000)
        assertTrue(store.unfinished().isEmpty())
    }
    @Test fun programmeSearchKeepsProgrammeMetadataSeparateAndUsesTheEligibleChannelForCatchup() {
        source()
        val ordinary = channel("one-sd", "BBC One SD").copy(catchupDays = 0)
        val archive = channel("one-hd", "BBC One HD").copy(description = "Channel details", logo = "channel.jpg")
        import(listOf(ordinary, archive))
        store.toggleFavourite(archive)
        val now = System.currentTimeMillis()
        val earlier = Programme("tv", archive.epg, "Earlier bulletin", now - 120_000, now - 60_000, "Earlier notes", "earlier.jpg")
        val later = Programme("tv", archive.epg, "Later bulletin", now - 60_000, now - 1_000, "Later notes", "later.jpg")
        store.stageGuide(listOf(earlier, later), "bulletins")
        store.commitGuide("tv", "bulletins", 3)

        val matches = store.programmeSearch("bulletin", "catchup")

        assertEquals(listOf(later, earlier), matches.map { it.first })
        assertEquals(listOf(archive.copy(favourite = true), archive.copy(favourite = true)), matches.map { it.second })
        assertEquals(archive.copy(favourite = true), store.favourites().single().channel)
        assertEquals(2, store.programmeSearch("bulletin", "past").size)
    }
    @Test fun emptyGuideImportsKeepExistingListingsAndCatchupSearchExcludesFutureProgrammes() {
        source(); import(listOf(channel("one")))
        val now = System.currentTimeMillis()
        store.stageGuide(listOf(Programme("tv", "BBCOne.uk", "Past show", now - 120_000, now - 60_000), Programme("tv", "BBCOne.uk", "Future show", now + 60_000, now + 120_000)), "one")
        store.commitGuide("tv", "one", 3)

        assertTrue(runCatching { store.commitGuide("tv", "empty", 3) }.isFailure)

        assertEquals(2, store.guide(listOf(store.item("one")!!), now - 180_000, now + 180_000).values.flatten().size)
        assertEquals(listOf("Past show"), store.programmeSearch("show", "catchup").map { it.first.title })
    }
    @Test fun shorterGuideRefreshUpdatesOverlapsButKeepsGapsAndLaterDays() {
        source(); source("other")
        val first = channel("one")
        val second = channel("two", "BBC Two FHD").copy(epg = "BBCTwo.uk")
        val other = channel("other-one", source = "other")
        import(listOf(first, second)); import(listOf(other), "other")
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val later = now + 21 * 86_400_000L
        val original = listOf(
            Programme("tv", first.epg, "Old timing", now, now + hour),
            Programme("tv", first.epg, "Gap listing", now + hour, now + 2 * hour),
            Programme("tv", first.epg, "Old title", now + 2 * hour, now + 3 * hour),
            Programme("tv", first.epg, "Later listing", later, later + hour),
            Programme("tv", second.epg, "Other channel", now, now + hour),
        )
        store.stageGuide(original, "initial"); store.commitGuide("tv", "initial", 3, now)
        store.stageGuide(listOf(Programme("other", other.epg, "Other provider", now, now + hour)), "other")
        store.commitGuide("other", "other", 3, now)

        store.stageGuide(listOf(original[0].copy(start = now + 60_000, title = "New timing"), original[2].copy(title = "New title")), "shorter")
        store.commitGuide("tv", "shorter", 3, now)
        store.close(); store = LibraryStore(context, TestSecrets(), "isolated-test.db")

        val saved = store.guide(listOf(first, second, other), now, later + hour)
        assertEquals(listOf("New timing", "Gap listing", "New title", "Later listing"), saved["tv:${first.epg}"]!!.map { it.title })
        assertEquals(listOf("Other channel"), saved["tv:${second.epg}"]!!.map { it.title })
        assertEquals(listOf("Other provider"), saved["other:${other.epg}"]!!.map { it.title })
        assertEquals(listOf("Later listing"), store.programmeSearch("Later listing", "upcoming").map { it.first.title })
        assertEquals(later + hour, store.latestGuideEnd("tv"))
        assertEquals(now + hour, store.latestGuideEnd("other"))
    }
    @Test fun anUnfinishedRefreshCannotReplaceSavedListingsAndTheNextSuccessPrunesExpiredHistory() {
        source(); val item = channel("one"); import(listOf(item))
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val old = Programme("tv", item.epg, "Old listing", now - 5 * day, now - 5 * day + 60_000)
        val saved = Programme("tv", item.epg, "Saved listing", now - 60_000, now + 60_000)
        store.stageGuide(listOf(old, saved), "initial"); store.commitGuide("tv", "initial", 7, now)
        store.stageGuide(listOf(saved.copy(title = "Unfinished listing")), "interrupted")

        assertTrue(runCatching { store.commitGuide("tv", "missing", 3, now) }.isFailure)
        assertEquals(listOf("Old listing", "Saved listing"), store.guide(listOf(item), now - 6 * day, now + day).values.flatten().map { it.title })
        val next = saved.copy(title = "Next listing", start = now + 60_000, end = now + 120_000)
        store.stageGuide(listOf(next), "next"); store.commitGuide("tv", "next", 3, now)

        assertEquals(listOf("Saved listing", "Next listing"), store.guide(listOf(item), now - 6 * day, now + day).values.flatten().map { it.title })
    }
    @Test fun exportedFavouritesExcludeCredentialsAndRestoreWithoutDuplicates() {
        source(); import(listOf(channel("one"))); store.toggleFavourite(store.item("one")!!)

        val backup = FavouriteBackup.export(store)

        assertFalse(backup.contains("private-password")); assertFalse(backup.contains("https://provider.example"))
        assertEquals(0, FavouriteBackup.restore(store, backup))
        store.removeFavourite(store.favourites().single().id)
        assertEquals(1, FavouriteBackup.restore(store, backup))
        assertEquals("one", store.favourites().single().channel?.key)
    }
    @Test fun removingOneProviderDoesNotAffectAnotherProvidersFavourites() {
        source(); source("other"); import(listOf(channel("one"))); import(listOf(channel("other-one", source = "other")), "other")
        store.toggleFavourite(store.item("one")!!); store.toggleFavourite(store.item("other-one")!!)

        store.deleteSource("tv")

        assertEquals("other", store.favourites().single().sourceId)
        assertEquals(listOf("other-one"), store.library("live").map { it.key })
    }
    @Test fun lateProgressFromAClosedPlayerCannotRecreateOrCrashADeletedProvider() {
        source(); import(listOf(channel("film", "Film", type = "movie")))
        val film = store.item("film")!!
        store.deleteSource("tv")

        store.progress(film, 120_000, 600_000)

        assertTrue(store.sources().isEmpty())
        assertTrue(store.unfinished().isEmpty())
    }
}
