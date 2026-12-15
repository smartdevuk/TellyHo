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
@Config(sdk = [34], application = Application::class)
class MediaCatalogueTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: LibraryStore
    private val db = "isolated-catalogue.db"

    @Before fun setUp() {
        context.deleteDatabase(db)
        store = LibraryStore(context, TestSecrets(), db)
    }
    @After fun clear() {
        store.preferences.edit().remove("preferPlex").commit()
        store.close()
        context.deleteDatabase(db)
    }

    private fun load(provider: String, vararg items: Channel) {
        store.writableDatabase.execSQL("INSERT OR IGNORE INTO sources(id,name,type,connection) VALUES(?,?,?,'local-test')",
            arrayOf(provider, provider, if (provider == "p") "plex" else "xtream"))
        store.clearStaging(provider)
        store.stage(items.toList())
        store.commitCatalogue(provider)
    }
    private fun film(id: String, name: String, year: String = "2024", source: String = "tv") =
        Channel(id, source, id, "movie", name, year = year)
    private fun episode(parent: Channel, number: Int, title: String) = Channel(id = parent.id + number,
        sourceId = parent.sourceId, key = parent.key + number, type = "episode", parentId = parent.id,
        season = 1, episode = number, name = title, duration = 3600_000)

    @Test fun providerTitleIdsCanArriveAsNumbersOrLinksButNotUnrelatedUrlsOrScores() {
        fun id(data: String) = film("f", "Northern Lights").withProviderIds(org.json.JSONObject(data)).imdb
        assertEquals("tt0111161", id("""{"imdb_id":111161}"""))
        assertEquals("tt12345678", id("""{"imdb_url":"https://www.imdb.com/title/tt12345678/?ref_=abc"}"""))
        assertEquals("", id("""{"imdb":"8.3","imdb_url":"https://example.org/title/tt1234567"}"""))
    }

    @Test fun onlyAttributedImdbScoresAreDisplayedAndSurviveSavingTheCatalogue() {
        val other = film("a", "North Wind").withProviderIds(org.json.JSONObject("""{"imdb":"tt1234567","rating":"9.7","rating_5based":4.7}"""))
        val server = plexItem(org.json.JSONObject("""{"type":"movie","ratingKey":"2","title":"North Wind","year":"2024",
            "Rating":[{"image":"themoviedb://image.rating","value":6.7},{"image":"imdb://image.rating","value":"8.3"}]}"""), "p", "Films")
        assertNull(other.imdbLabel())
        assertEquals("IMDb 8.3", server.imdbLabel())
        assertEquals(78, org.json.JSONObject("""{"rating":9.2,"audienceRatingImage":"imdb://image.rating","audienceRating":7.8}""").imdbScore())
        assertEquals(0, org.json.JSONObject("""{"imdb_rating":11,"userRating":7}""").imdbScore())
        load("tv", other)
        store.saveTitleRatings(mapOf("tt1234567" to 79))
        assertEquals("IMDb 7.9", store.item("a")!!.imdbLabel())
        load("p", server)
        val merged = store.library("movie").single()
        assertEquals("IMDb 8.3", merged.imdbLabel())
        assertEquals("IMDb 8.3", other.copy(copies = listOf(other, server)).imdbLabel())
    }

    @Test fun highestRatedSeriesComeFirstAcrossTheLibraryWithTiesByTitleAndUnknownsLast() {
        fun series(id: String, name: String) = film(id, name).copy(type = "series")
        load("tv", series("unknown", "A mystery").copy(added = 200),
            series("z", "Zulu").copy(imdbRating = 84),
            series("first", "Beacon").copy(imdb = "tt7788990"),
            series("tie", "echo").copy(imdbRating = 84))
        store.saveTitleRatings(mapOf("tt7788990" to 92))

        assertEquals("unknown", store.library("series", limit = 1).single().id)
        assertEquals("first", store.library("series", sort = LibrarySort.Rating, limit = 1).single().id)
        assertEquals(listOf("first", "tie", "z", "unknown"), store.library("series", sort = LibrarySort.Rating).map { it.id })
        assertEquals(listOf("unknown", "first", "tie", "z"), store.library("series", sort = LibrarySort.Title).map { it.id })
    }

    @Test fun mergedFilmsRankByTheDisplayedScoreEvenWhenOnlyOneSourceMatchesTheFilter() {
        load("tv", film("low", "Beyond").copy(imdbRating = 60), film("top", "Crossing").copy(imdb = "tt1234567"),
            film("mid", "Another").copy(imdbRating = 85), film("missing", "Unknown"))
        load("p", film("p1", "Beyond", source = "p").copy(imdbRating = 80),
            film("p2", "Crossing", source = "p").copy(imdbRating = 93),
            film("p3", "Standalone", source = "p").copy(imdbRating = 100))
        store.saveTitleRatings(mapOf("tt1234567" to 63))

        val top = store.library("movie", sort = LibrarySort.Rating, limit = 3)
        assertEquals(listOf("p3", "p2", "mid"), top.map { it.id })
        val filtered = store.library("movie", sort = LibrarySort.Rating, sourceId = "tv")
        assertEquals(listOf("top", "mid", "low", "missing"), filtered.map { it.id })
        assertEquals(listOf("IMDb 9.3", "IMDb 8.5", "IMDb 8.0", null), filtered.map { it.imdbLabel() })
        store.preferences.edit().putBoolean("preferPlex", false).commit()
        assertEquals("IMDb 6.0", store.library("movie", sort = LibrarySort.Rating, sourceId = "tv")[2].imdbLabel())
    }

    @Test fun ratingsReadOnlyRequestedIdsAndRejectTruncatedOrUnrecognisedData() {
        fun gzip(text: String): ByteArray = java.io.ByteArrayOutputStream().let { output ->
            java.util.zip.GZIPOutputStream(output).use { it.write(text.toByteArray()) }
            output.toByteArray()
        }
        val ids = setOf("tt12345", "tt67890")
        val bytes = gzip("tconst\taverageRating\tnumVotes\ntt12345\t7.9\t451\ntt67890\t20.0\t8\ntt77777\t6.7\t20\n")
        assertEquals(mapOf("tt12345" to 79), readTitleRatings(bytes.inputStream(), ids))
        assertTrue(runCatching { readTitleRatings(bytes.copyOf(bytes.size - 4).inputStream(), ids) }.isFailure)
        assertTrue(runCatching { readTitleRatings(gzip("wrong header").inputStream(), ids) }.isFailure)
    }

    @Test fun upgradingVersionTwoKeepsOrderedFavouritesProgressAndLegacyTitlesAvailableForPlexMatching() {
        val one = Channel("one", "tv", "1", name = "First", epg = "first")
        val two = Channel("two", "tv", "2", name = "Second", epg = "second")
        val movie = film("f", "Wild Earth")
        load("tv", one, two, movie)
        store.toggleFavourite(one)
        store.toggleFavourite(two)
        store.orderFavourites(store.favourites().map { it.id }.reversed())
        store.progress(movie, 36_000, 200_000)
        // Recreate the previous layout on the isolated test database with its real data and foreign keys.
        val old = store.writableDatabase
        for (table in listOf("saved_titles", "collections", "collection_members", "archive_progress", "follows", "follow_alarms", "title_ratings")) {
            old.execSQL("DROP TABLE $table")
        }
        // Android's older SQLite versions cannot drop individual columns.
        val legacy = """id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,key TEXT NOT NULL,type TEXT NOT NULL,
            name TEXT NOT NULL,category TEXT NOT NULL,epg TEXT NOT NULL,logo TEXT NOT NULL,
            description TEXT NOT NULL,extension TEXT NOT NULL,catchupDays INTEGER NOT NULL,sortOrder INTEGER NOT NULL,
            added INTEGER NOT NULL,year TEXT NOT NULL,genres TEXT NOT NULL,available INTEGER NOT NULL,
            parentId TEXT NOT NULL,season INTEGER NOT NULL,episode INTEGER NOT NULL,duration INTEGER NOT NULL,streamCipher TEXT NOT NULL"""
        val columns = legacy.split(',').joinToString(",") { it.trim().substringBefore(' ') }
        old.setForeignKeyConstraintsEnabled(false)
        old.execSQL("CREATE TABLE old_items AS SELECT $columns FROM items")
        old.execSQL("DROP TABLE items")
        old.execSQL("CREATE TABLE items($legacy,FOREIGN KEY(sourceId) REFERENCES sources(id) ON DELETE CASCADE,UNIQUE(sourceId,type,key))")
        old.execSQL("INSERT INTO items SELECT * FROM old_items")
        old.execSQL("DROP TABLE old_items")
        old.execSQL("DROP TABLE item_staging")
        old.execSQL("CREATE TABLE item_staging($legacy)")
        old.setForeignKeyConstraintsEnabled(true)
        old.version = 2
        store.close()

        store = LibraryStore(context, TestSecrets(), db)
        assertEquals(listOf("two", "one"), store.library("live", favouritesOnly = true).map { it.id })
        assertEquals("f", store.unfinished().single().id)
        load("p", film("p1", "Wild Earth", source = "p"))
        val match = store.library("movie").single()
        assertEquals(2, match.versions.size)
        assertEquals(36_000L, match.position)
    }

    @Test fun temporarilyUnavailablePlexCopiesCannotRemainInDetailsSearchOrHistory() {
        val iptv = film("tv-movie", "Nature")
        val plex = film("plex-film", "Nature", source = "p")
        load("tv", iptv)
        load("p", plex)
        store.progress(plex, 16_000, 120_000)
        val combined = store.library("movie").single()
        assertTrue(store.hasAllVersions(combined))

        store.quarantinePlex("p")
        assertFalse(store.hasAllVersions(combined))
        assertTrue(store.unfinished().isEmpty())
        assertEquals(listOf("tv-movie"), store.library("all", "Nature").single().versions.map { it.id })
        load("p", plex)
        assertEquals(16_000L, store.unfinished().single().position)
    }

    @Test fun bothCopiesUseOneSlotBeforePagingAndResumeTheVersionPreviouslyWatched() {
        val iptv = film("tv-1", "A voyage (2024) HD").copy(added = 70)
        val plex = film("p-1", "A Voyage", source = "p").copy(added = 80)
        load("tv", iptv, film("tv-2", "Another movie"))
        load("p", plex)

        val firstPage = store.library("movie", limit = 2)
        assertEquals(listOf("p-1", "tv-2"), firstPage.map { it.id })
        assertEquals(listOf("p-1", "tv-1"), firstPage.first().versions.map { it.id })
        assertEquals("tv-1", store.library("movie", sourceId = "tv").first().id)
        store.preferences.edit().putBoolean("preferPlex", false).commit()
        assertEquals("tv-1", store.library("all", "Voyage").single().id)
        store.preferences.edit().putBoolean("preferPlex", true).commit()

        store.progress(iptv, 23_000, 150_000)
        assertEquals("tv-1", store.library("movie", "voyage").single().id)
        assertEquals(23_000L, store.unfinished().single().position)
        store.importPlexProgress(plex.id, 50_000, 150_000, 200)
        assertEquals("tv-1", store.unfinished().single().id)
        store.importPlexProgress(plex.id, 150_000, 150_000, System.currentTimeMillis() + 10_000)
        assertTrue(store.unfinished().isEmpty())
        store.importPlexProgress(plex.id, 5, 150_000, 300)
        assertEquals(150_000L, store.item(plex.id)!!.position)
    }

    @Test fun externalIdsMatchRenamedFilmsButRemakesConflictsUnidentifiedTitlesAndOtherCutsRemainSeparate() {
        val plex = film("p-1", "Golden coast", source = "p").copy(tmdb = "321", imdb = "tt0011223")
        load("p", plex)
        load("tv",
            film("translated", "Costa dorada", year = "").copy(tmdb = "321"),
            film("conflict", "Golden coast").copy(tmdb = "322", imdb = "tt0011223"),
            film("remake", "Golden coast", "1984"),
            film("unknown", "Golden coast", ""),
            film("extended", "Golden coast").copy(edition = "Extended", tmdb = "321"),
            film("show", "Golden coast").copy(type = "series", tmdb = "321"))

        assertEquals(6, store.library("all").size)
        assertEquals(listOf("p-1", "translated"), store.library("movie", "costa").single().versions.map { it.id })
        assertEquals(setOf("remake", "unknown", "extended", "conflict"),
            store.library("movie").filter { it.versions.size == 1 }.mapTo(mutableSetOf()) { it.id })
    }

    @Test fun separationPersistsAcrossRefreshAndRemovingPlexKeepsTheSavedIptvCopy() {
        val iptv = film("tv-1", "Nature")
        val plex = film("p-1", "Nature", source = "p")
        load("tv", iptv)
        load("p", plex)
        assertTrue(store.toggleSaved(plex))
        assertEquals(setOf("tv-1", "p-1"), store.savedIds())

        store.setSeparated(plex, true)
        load("p", plex)
        assertEquals(2, store.library("movie").size)
        assertTrue(store.item(plex.id)!!.separated)
        store.setSeparated(plex, false)
        assertEquals(1, store.myList().size)
        store.deleteSource("p")
        assertEquals("tv-1", store.myList().single().id)
        assertNull(store.item("p-1"))
        assertFalse(store.toggleSaved(iptv))
        assertTrue(store.myList().isEmpty())
    }

    @Test fun complementaryEpisodesAreGroupedAndNextUpCanComeFromAnotherProvider() {
        val iptv = film("show", "Waves").copy(type = "series")
        val plex = iptv.copy(sourceId = "p", id = "show-plex")
        load("p", plex)
        load("tv", iptv)
        val first = episode(plex, 1, "On the coast")
        store.saveEpisodes(plex, listOf(first))
        store.saveEpisodes(iptv, listOf(episode(iptv, 1, "Waves S01E01 - On the coast"), episode(iptv, 2, "The shore")))

        assertEquals(listOf("show-plex1", "show2"), store.episodes(iptv.id).map { it.id })
        assertEquals(2, store.episodes(plex.id).first().versions.size)
        assertEquals(1, store.episodes(plex.id, combined = false).size)
        store.progress(first, first.duration, first.duration)
        assertEquals("show2", store.unfinished().single().id)
        load("p")
        assertNull(store.item(first.id))
        assertTrue(store.episodes(iptv.id).all { it.versions.size == 1 })
    }

    @Test fun finishedEpisodesAdvanceOneCardWithoutLosingAnInProgressEpisodeOrRevivingAnOldSave() {
        val show = film("show", "Waves").copy(type = "series")
        val first = episode(show, 1, "Beach")
        val second = episode(show, 2, "Cliffs")
        val third = episode(show, 3, "Waves S01E03 - Sailing")
        val special = episode(show, 4, "Behind the scenes").copy(season = 0)
        val nextSeason = episode(show, 5, "New year").copy(season = 2, episode = 1)
        load("tv", show)
        store.saveEpisodes(show, listOf(first, second, third, special, nextSeason))
        store.progress(first, first.duration, first.duration, 100)
        store.progress(second, 250_000, second.duration, 200)
        assertEquals(250_000L, store.unfinished().single().position)

        store.progress(second, second.duration, second.duration, 300)
        store.progress(second, 500_000, second.duration, 250)
        store.progress(special, special.duration, special.duration, 400)
        val card = resumeEntries(LibraryState(unfinished = store.unfinished()), emptyList()).single()
        assertTrue(card.nextEpisode)
        assertEquals(third.id, card.item?.id)
        assertEquals("Waves", card.title)
        assertEquals("Sailing", card.item?.episodeTitle())
        assertEquals("S1 · E3", card.caption)
        assertTrue(store.seriesAwaitingEpisodes("tv").isEmpty())

        store.progress(third, third.duration, third.duration, 500)
        assertEquals(nextSeason.id, store.unfinished().single().id)
        store.progress(nextSeason, nextSeason.duration, nextSeason.duration, 600)
        assertTrue(store.unfinished().isEmpty())
        assertEquals(show.id, store.seriesAwaitingEpisodes("tv").single().id)
    }

    @Test fun nextEpisodeHonoursWatchedCopiesAndWillNotJumpOverMissingEpisodesOrIntoSpecials() {
        val tv = film("tv", "Waves").copy(type = "series")
        val plex = tv.copy(sourceId = "p", id = "plex")
        load("tv", tv)
        load("p", plex)
        val first = episode(tv, 1, "One")
        val second = episode(plex, 2, "Two")
        val third = episode(tv, 3, "Three")
        val extra = episode(tv, 4, "Special").copy(season = 2, episode = 0)
        store.saveEpisodes(tv, listOf(first, third, extra))
        assertNull(store.nextEpisode(first))
        assertNull(store.nextEpisode(extra))
        store.saveEpisodes(plex, listOf(second))
        store.saveEpisodes(tv, listOf(first, episode(tv, 2, "Two"), third, extra))
        assertEquals(second.id, store.nextEpisode(first)?.id)
        store.progress(second, second.duration, second.duration, 200)
        store.progress(first, first.duration, first.duration, 300)
        assertEquals(third.id, store.unfinished().single().id)
        assertNull(store.nextEpisode(third))
    }

    @Test fun discoverUsesLocalGenresWhileOmittingWatchedTitlesAndFindsExpiringReplays() {
        val channel = Channel("a", "tv", "1", name = "BBC One", epg = "bbc", catchupDays = 3)
        val seen = film("ocean", "Ocean").copy(genres = "Nature|Science")
        val other = film("comedy", "Funny").copy(genres = "Comedy")
        val matching = film("coast", "Coast").copy(genres = "Nature")
        load("tv", channel, seen, matching, other)
        val now = 1_800_000_000_000L
        val ending = Programme("tv", "bbc", "Two days ago", now - 250_000_000, now - 249_000_000)
        val stillHere = ending.copy(title = "Earlier today", start = now - 300_000, end = now - 60_000)
        store.stageGuide(listOf(ending, stillHere), "three-days")
        store.commitGuide("tv", "three-days", 3, now)
        assertTrue(store.suggestions().isEmpty())
        store.progress(seen, 80_000, 100_000)
        assertEquals("coast", store.suggestions().single().id)
        val highlights = store.highlights(now)
        assertEquals(ending, highlights.expiring.single().first)
        assertEquals(stillHere, highlights.catchup.single().first)
        assertEquals("a", store.namedChannels("BBC", 24).single().id)
        assertTrue(store.namedChannels("%", 24).isEmpty())
    }

    @Test fun collectionsPreserveCustomOrderAndAlternativesRespectRegionAndTimeshift() {
        val channel = Channel("a", "tv", "1", name = "BBC One FHD", epg = "BBCOne.uk")
        val hd = channel.copy(id = "b", key = "2", name = "BBC One HD")
        val shifted = channel.copy(id = "c", key = "3", name = "BBC One +1")
        val region = channel.copy(id = "d", key = "4", epg = "BBCOneWales.uk")
        load("tv", channel, hd, shifted, region)

        store.saveCollection("Sport", listOf(region, channel))
        val group = store.collections().single()
        assertEquals(group.copy(channels = emptyList()), store.collections(includeChannels = false).single())
        assertEquals(listOf("d", "a"), group.channels.map { it.id })
        assertEquals(listOf("b"), store.channelAlternatives(channel).map { it.id })
        store.saveCollection("Favourites on holiday", listOf(channel, region), group.id)
        assertEquals(listOf("a", "d"), store.library("live", collection = group.id).map { it.id })
        assertTrue(store.favourites().isEmpty())
        store.deleteCollection(group.id)
        assertTrue(store.collections().isEmpty())
    }

    @Test fun followingBooksOneReminderPerAiringAndRemovingFollowPreservesManualReminders() {
        val channel = Channel("a", "tv", "1", name = "News", epg = "news", catchupDays = 2)
        load("tv", channel)
        val now = System.currentTimeMillis()
        val past = Programme("tv", "news", "Broadcast", now - 120_000, now - 60_000)
        val live = past.copy(start = now - 60_000, end = now + 60_000)
        val first = past.copy(start = now + 240_000, end = now + 300_000)
        val next = past.copy(start = now + 480_000, end = now + 540_000)
        store.stageGuide(listOf(past, live, first, next), "guide")
        store.commitGuide("tv", "guide", 2)
        val reminders = ProgrammeReminders(context, store)
        val manual = reminders.save(channel, first)

        assertTrue(store.toggleFollow("Broadcast", reminders))
        store.scheduleFollows(reminders, now)
        assertEquals(listOf(first.start, next.start), store.reminders(now).map { it.start })
        assertEquals(4, store.programmeSearch("cast", "all", now).size)
        assertEquals(live, store.programmeSearch("cast", "all", now).first().first)
        assertEquals(past, store.highlights(now).catchup.single().first)
        assertEquals(first, store.highlights(now).soon.single().first)
        assertFalse(store.toggleFollow("Broadcast", reminders))
        assertEquals(manual.id, store.reminders(now).single().id)
        reminders.dismiss(manual.id)
    }
}
