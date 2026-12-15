package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryRepositoryRefreshTest {
    private lateinit var context: Context
    private lateinit var store: LibraryStore
    private lateinit var repository: LibraryRepository
    private val now = System.currentTimeMillis() / 60_000 * 60_000
    private val channel = Channel("live-one", "tv", "1", name = "BBC One HD", epg = "one", catchupDays = 7)
    private val movie = Channel("movie-two", "tv", "2", type = "movie", name = "Saved film")
    private val series = Channel("series-three", "tv", "3", type = "series", name = "Saved series")

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("provider-refresh-test.db")
        val secrets = TestSecrets()
        store = LibraryStore(context, secrets, "provider-refresh-test.db")
        repository = LibraryRepository(context, secrets, store)
        ShadowStatFs.registerStats(context.cacheDir, 300_000, 280_000, 280_000)
    }
    @After fun tearDown() { store.close(); context.deleteDatabase("provider-refresh-test.db") }

    @Test fun aMoviesOutageStillUpdatesLiveTvSeriesAndGuideWithoutLosingSavedFilmsOrFavourites() {
        withProvider(movieResponse = 503 to "Temporary problem") { requests ->
            val favourite = store.favourites().single()

            assertFalse(repository.refresh("tv"))

            assertEquals("BBC One FHD", store.item(channel.id)!!.name)
            assertEquals("Saved film", store.item(movie.id)!!.name)
            assertTrue(store.item(movie.id)!!.available)
            assertEquals("Updated series", store.item(series.id)!!.name)
            assertEquals(favourite.id, store.favourites().single().id)
            assertEquals(favourite.order, store.favourites().single().order)
            assertEquals(channel.id, store.favourites().single().channel!!.id)
            assertEquals(listOf("Updated programme"), store.guide(listOf(channel), now - 1, now + 3_600_001).values.flatten().map { it.title })
            val result = store.source("tv")!!
            assertEquals("error", result.status)
            assertTrue(result.syncedAt > 123)
            assertTrue(result.error.contains("Movies:"))
            assertTrue(result.error.contains("Live TV"))
            assertTrue(repository.shouldRetryRefresh("tv"))
            assertEquals(3, requests.count { it.first == "get_vod_streams" })
            assertTrue(requests.all { it.second == "FamilyPlayer/1.0" })
        }
    }

    @Test fun aPartiallyParsedSectionIsDiscardedWhileOtherSectionsStillRefresh() {
        val brokenMovies = buildString {
            append('[')
            repeat(401) { index -> if (index > 0) append(','); append("""{"stream_id":${1000 + index},"name":"Incomplete film $index"}""") }
            append(",{\"stream_id\":")
        }
        withProvider(movieResponse = 200 to brokenMovies) {
            assertFalse(repository.refresh("tv"))

            assertEquals(listOf("Saved film"), store.library("movie").map { it.name })
            assertEquals("BBC One FHD", store.item(channel.id)!!.name)
            assertEquals("Updated series", store.item(series.id)!!.name)
            assertEquals(0L, android.database.DatabaseUtils.longForQuery(store.readableDatabase, "SELECT COUNT(*) FROM item_staging", null))
            assertTrue(store.source("tv")!!.error.contains("Movies:"))
        }
    }

    @Test fun rejectedLoginIsNotRetriedAndDoesNotExposeCredentialsOrAlterTheSavedLibrary() {
        withProvider(loginStatus = 401) { requests ->
            val favourite = store.favourites().single()

            assertFalse(repository.refresh("tv"))

            assertFalse(repository.shouldRetryRefresh("tv"))
            assertEquals(1, requests.size)
            assertEquals(channel, store.item(channel.id)!!.copy(favourite = false))
            assertEquals(favourite.id, store.favourites().single().id)
            assertEquals("Saved film", store.item(movie.id)!!.name)
            assertEquals(123, store.source("tv")!!.syncedAt)
            val error = store.source("tv")!!.error
            assertTrue(error.contains("Provider login:"))
            assertTrue(error.contains("401"))
            assertFalse(error.contains("private-user"))
            assertFalse(error.contains("private-password"))
            assertFalse(error.contains("127.0.0.1"))
        }
    }

    @Test fun aLong429CooldownStopsAllFurtherRequestsAndPreservesTheSavedLibrary() {
        withProvider(liveCategoriesResponse = 429 to "Too many requests", retryAfterSeconds = 60, useProviderGuide = true) { requests ->
            val favourite = store.favourites().single()
            savePreviousGuide()

            assertFalse(repository.refresh("tv"))

            assertEquals(listOf("", "get_live_categories"), requests.map { it.first })
            assertFalse(repository.shouldRetryRefresh("tv"))
            assertEquals(channel, store.item(channel.id)!!.copy(favourite = false))
            assertEquals("Saved film", store.item(movie.id)!!.name)
            assertEquals("Saved series", store.item(series.id)!!.name)
            assertEquals(favourite, store.favourites().single())
            assertEquals(listOf("Saved programme"), store.guide(listOf(channel), now - 1, now + 3_600_001).values.flatten().map { it.title })
            assertEquals(123, store.source("tv")!!.syncedAt)
            assertTrue(store.source("tv")!!.error.contains("Live TV:"))
            assertTrue(store.source("tv")!!.error.contains("429"))
        }
    }

    @Test fun anExhaustedShort429StopsThisRefreshButAllowsABackgroundRetry() {
        withProvider(liveCategoriesResponse = 429 to "Too many requests", retryAfterSeconds = 0) { requests ->
            assertFalse(repository.refresh("tv"))

            assertEquals(listOf("", "get_live_categories", "get_live_categories", "get_live_categories"), requests.map { it.first })
            assertTrue(repository.shouldRetryRefresh("tv"))
            assertEquals(channel, store.item(channel.id)!!.copy(favourite = false))
        }
    }

    @Test fun aLongGuideCooldownSkipsTheAlternateFeedAndFavouriteRequestsWhileKeepingUpdatedSections() {
        withProvider(movieResponse = 200 to """[{"stream_id":2,"name":"Updated film"}]""",
            guideResponse = 503 to "Please wait", retryAfterSeconds = 60, useProviderGuide = true) { requests ->
            savePreviousGuide()

            assertFalse(repository.refresh("tv"))

            assertEquals(listOf("", "get_live_categories", "get_live_streams", "get_vod_categories", "get_vod_streams",
                "get_series_categories", "get_series", "xmltv.php"), requests.map { it.first })
            assertFalse(repository.shouldRetryRefresh("tv"))
            assertEquals("BBC One FHD", store.item(channel.id)!!.name)
            assertEquals("Updated film", store.item(movie.id)!!.name)
            assertEquals("Updated series", store.item(series.id)!!.name)
            assertEquals(listOf("Saved programme"), store.guide(listOf(channel), now - 1, now + 3_600_001).values.flatten().map { it.title })
            assertEquals(channel.id, store.favourites().single().channel!!.id)
            assertTrue(store.source("tv")!!.error.contains("Programme guide:"))
            assertTrue(store.source("tv")!!.syncedAt > 123)
        }
    }

    @Test fun aCaughtUpSeriesChecksForNewEpisodesOnlyUntilANextEpisodeIsAvailable() {
        val reply = """{"episodes":{"1":[{"id":"11","episode_num":1,"title":"First"},{"id":"12","episode_num":2,"title":"Second"}]}}"""
        withProvider(movieResponse = 200 to """[{"stream_id":2,"name":"Film"}]""", episodes = reply) { requests ->
            val first = Channel("episode-one", "tv", "11", "episode", "First", parentId = series.id, season = 1, episode = 1)
            store.saveEpisodes(series, listOf(first))
            store.progress(first, 600_000, 600_000)
            assertTrue(repository.refresh("tv"))
            assertEquals("Second", store.unfinished().single().name)
            assertTrue(repository.refresh("tv"))
            assertEquals(1, requests.count { it.first == "get_series_info" })
        }
    }

    @Test fun anIncompleteEpisodeLookupDoesNotFailTheSyncOrRemoveTheWatchedEpisode() {
        val partial = """{"episodes":{"1":[{"id":"12","episode_num":2,"title":"Second"}]}}"""
        withProvider(movieResponse = 200 to """[{"stream_id":2,"name":"Film"}]""", episodes = partial) { requests ->
            val first = Channel("episode-one", "tv", "11", "episode", "First", parentId = series.id, season = 1, episode = 1)
            store.saveEpisodes(series, listOf(first))
            store.progress(first, 600_000, 600_000)
            assertTrue(repository.refresh("tv"))
            assertEquals(1, requests.count { it.first == "get_series_info" })
            assertEquals(first.id, store.episodes(series.id).single().id)
            assertEquals(600_000L, store.item(first.id)!!.position)
        }
    }

    private fun savePreviousGuide() {
        store.stageGuide(listOf(Programme("tv", channel.epg, "Saved programme", now, now + 3_600_000)), "saved-guide")
        store.commitGuide("tv", "saved-guide", 7)
    }

    private fun withProvider(movieResponse: Pair<Int, String> = 200 to "[]", loginStatus: Int = 200,
                             liveCategoriesResponse: Pair<Int, String> = 200 to "[]", guideResponse: Pair<Int, String>? = null,
                             retryAfterSeconds: Int? = null, useProviderGuide: Boolean = false, episodes: String = "{}",
                             exercise: suspend (List<Pair<String, String>>) -> Unit) {
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val responder = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (error: SocketException) { if (server.isClosed) break else throw error }
                socket.use {
                    socket.soTimeout = 10_000
                    val reader = socket.getInputStream().bufferedReader()
                    val uri = URI(reader.readLine().split(' ')[1])
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val action = uri.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("action=") }
                        ?.substringAfter('=')?.let { value -> URLDecoder.decode(value, "UTF-8") }.orEmpty()
                    requests.add((if (uri.path == "/xmltv.php") "xmltv.php" else action) to headers["user-agent"].orEmpty())
                    val response = when {
                        uri.path == "/guide.xml" || uri.path == "/xmltv.php" -> guideResponse ?: (200 to guide())
                        action.isBlank() -> loginStatus to """{"user_info":{"auth":1},"server_info":{"timezone":"UTC"},"private":"private-user private-password"}"""
                        action == "get_live_categories" -> liveCategoriesResponse
                        action == "get_live_streams" -> 200 to """[{"stream_id":1,"name":"BBC One FHD","epg_channel_id":"one","tv_archive":1,"tv_archive_duration":7}]"""
                        action == "get_vod_streams" -> movieResponse
                        action == "get_series" -> 200 to """[{"series_id":3,"name":"Updated series"}]"""
                        action == "get_series_info" -> 200 to episodes
                        else -> 200 to "[]"
                    }
                    val bytes = response.second.toByteArray()
                    val retryAfter = if (response.first != 200 && retryAfterSeconds != null) "Retry-After: $retryAfterSeconds\r\n" else ""
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 ${response.first} Response\r\nContent-Length: ${bytes.size}\r\n${retryAfter}Connection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
            }
        }
        try {
            val address = "http://127.0.0.1:${server.localPort}"
            store.saveSource("tv", "Family provider", "xtream", Connection(address, "private-user", "private-password", if (useProviderGuide) "" else "$address/guide.xml", "FamilyPlayer/1.0"))
            store.stage(listOf(channel, movie, series)); store.commitCatalogue("tv")
            store.toggleFavourite(channel)
            store.sourceState("tv", "ready", syncedAt = 123)
            runBlocking { exercise(requests) }
        } finally { server.close(); responder.join(5000) }
    }

    private fun guide(): String {
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss '+0000'").withZone(ZoneOffset.UTC)
        return """<tv><programme channel="one" start="${format.format(Instant.ofEpochMilli(now))}" stop="${format.format(Instant.ofEpochMilli(now + 3_600_000))}"><title>Updated programme</title></programme></tv>"""
    }
}
