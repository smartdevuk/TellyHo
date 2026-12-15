package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PosterRatingsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: LibraryStore
    private val db = "isolated-poster-ratings.db"
    private val title = Channel("first", "tv", "11", "movie", "Night Skies", year = "2026")

    @Before fun setUp() {
        context.deleteDatabase(db)
        store = LibraryStore(context, TestSecrets(), db)
        store.saveSource("tv", "Test", "xtream", Connection("https://example.invalid", "fixture", "test"))
    }

    @After fun clear() {
        store.close()
        context.deleteDatabase(db)
    }

    private fun load(vararg titles: Channel) {
        store.stage(titles.toList())
        store.commitCatalogue(titles.first().sourceId, setOf(titles.first().type))
    }

    @Test fun ratingsAndIdsSurviveRefreshButNeverTransferToReusedKeys() {
        val scored = title.copy(imdb = "tt1234567", imdbRating = 81)
        load(title)
        store.savePosterRating(title, scored.copy(description = "From another view"))
        assertEquals("", store.item(title.id)!!.description)
        load(title.copy(logo = "New artwork"))
        val refreshed = store.library("movie").single()
        assertEquals("IMDb 8.1", refreshed.imdbLabel())
        assertEquals("New artwork", refreshed.logo)
        assertEquals("tt1234567", refreshed.imdb)
        store.updateDetails(title.copy(description = "Title details"))
        assertEquals("IMDb 8.1", store.item(title.id)!!.imdbLabel())

        load(title.copy(imdb = "tt2234567"))
        assertNull(store.item(title.id)!!.imdbLabel())
        assertNull(store.savePosterRating(title, scored))
        load(scored)
        load(title.copy(name = "A different film"))
        assertNull(store.savePosterRating(title, scored))
        assertNull(store.item(title.id)!!.imdbLabel())
        assertEquals("", store.item(title.id)!!.imdb)
    }

    @Test fun upgradingVersionFourResolvesOnlyMatchingLocalTitlesWithoutOpeningThem() {
        val tv = title.copy(imdb = "tt1234567")
        load(tv, tv.copy(id = "other", key = "12", imdbRating = 84),
            tv.copy(id = "wrongYear", key = "13", year = "2004"),
            tv.copy(id = "wrongName", key = "14", name = "Crossover"),
            tv.copy(id = "wrongId", key = "15", imdb = "tt1234568"))
        store.writableDatabase.execSQL("DROP INDEX rated_titles")
        store.writableDatabase.version = 4
        store.close()
        store = LibraryStore(context, TestSecrets(), db)

        val labels = store.library("movie").associate { it.id to it.imdbLabel() }
        assertEquals("IMDb 8.4", labels["first"])
        assertEquals(setOf("first", "other"), labels.filterValues { it != null }.keys)
        store.saveTitleRatings(mapOf("tt1234568" to 73))
        assertEquals("IMDb 7.3", store.library("movie").single { it.id == "wrongId" }.imdbLabel())
    }

    private fun plexRepository(metadata: () -> String): LibraryRepository {
        val account = PlexAccount("1", "Test", PlexAccess("device", "mock"))
        val server = PlexServer("test", "Server", listOf("https://test.plex.direct"), PlexAccess("device", "mock"))
        store.saveSource("p", "Plex", "plex", PlexLink(account, server, setOf("9")).connection())
        val transport = PlexTransport { url, _, method, _ ->
            assertEquals("GET", method)
            val data = when (java.net.URI(url).path) {
                "/identity" -> """{"machineIdentifier":"test"}"""
                "/library/metadata/11" -> metadata()
                else -> throw AssertionError("Unexpected Plex request")
            }
            """{"MediaContainer":$data}""".encodeToByteArray()
        }
        return LibraryRepository(context, TestSecrets(), store, transport)
    }

    @Test fun concurrentPostersShareOneMetadataRequestWithoutLoadingEpisodesOrChangingHistory() = runBlocking {
        var calls = 0
        val repository = plexRepository {
            calls++
            """{"Metadata":[{"type":"show","title":"Night Skies","year":2026,"ratingKey":"11",
                "Rating":[{"image":"imdb://image.rating","value":8.2}],"Guid":[{"id":"imdb://tt1234567"}]}]}"""
        }
        val series = title.copy(type = "series", sourceId = "p")
        load(series)
        val first = async { repository.ratings.poster(series) }
        val second = async { repository.ratings.poster(series) }

        assertEquals("IMDb 8.2", first.await().imdbLabel())
        assertEquals("IMDb 8.2", second.await().imdbLabel())
        assertEquals(1, calls)
        assertTrue(store.episodes(series.id).isEmpty())
        assertTrue(store.unfinished().isEmpty())
        assertEquals(0L, repository.changes.value)
        load(series)
        assertEquals("IMDb 8.2", store.library("series").single().imdbLabel())
    }

    @Test fun anUnavailableServerIsNotRetriedForEveryPoster() = runBlocking {
        var calls = 0
        val repository = plexRepository {
            calls++
            throw PlexFailure(PlexOffline, 503)
        }
        val movie = title.copy(sourceId = "p")
        val other = movie.copy(id = "next", key = "12", name = "Another")
        load(movie, other)
        assertNull(repository.ratings.poster(movie).imdbLabel())
        assertNull(repository.ratings.poster(other).imdbLabel())
        assertEquals(1, calls)
        assertEquals("ready", store.source("p")!!.status)
    }
}
