package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
import java.time.temporal.ChronoUnit
import java.util.Base64
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryRepositoryGuideTest {
    private lateinit var context: Context
    private lateinit var store: LibraryStore
    private lateinit var repository: LibraryRepository
    private val today = Instant.now().truncatedTo(ChronoUnit.DAYS)
    private val xmlTime = DateTimeFormatter.ofPattern("yyyyMMddHHmmss '+0000'").withZone(ZoneOffset.UTC)

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("isolated-guide-refresh.db")
        val secrets = TestSecrets()
        store = LibraryStore(context, secrets, "isolated-guide-refresh.db")
        repository = LibraryRepository(context, secrets, store)
        ShadowStatFs.registerStats(context.cacheDir, 200_000, 180_000, 180_000)
    }

    @After fun tearDown() {
        store.close()
        context.deleteDatabase("isolated-guide-refresh.db")
    }

    @Test fun refreshRequestsExtendedListingsWithEncodedCredentialsAndSavesTheLaterDays() {
        val requests = refresh { uri ->
            val extended = (uri.queryParameters()["next_days"]?.toIntOrNull() ?: 0) > 7
            val later = if (extended) programme("Weekend film", today.plus(10, ChronoUnit.DAYS)) else ""
            200 to "<tv>${programme("Today's news", today)}$later</tv>"
        }

        val uri = requests.single()
        assertEquals("/xmltv.php", uri.path)
        assertEquals("family & friends", uri.queryParameters()["username"])
        assertEquals("test+pass=1", uri.queryParameters()["password"])
        assertEquals(listOf("Today's news", "Weekend film"), savedTitles())
    }

    @Test fun aProviderRejectingExtendedRequestsCanStillSupplyItsStandardGuide() {
        val requests = refresh { uri ->
            if ("next_days" in uri.queryParameters()) 400 to "Unsupported guide option"
            else 200 to "<tv>${programme("Standard guide", today)}</tv>"
        }

        assertEquals(listOf(true, false), requests.map { "next_days" in it.queryParameters() })
        assertEquals(listOf("Standard guide"), savedTitles())
    }

    @Test fun anInterruptedExtendedResponseCannotPublishPartialRowsAlongsideTheFallback() {
        val interrupted = buildString {
            append("<tv>")
            repeat(500) { index -> append(programme("Incomplete listing $index", today.plusSeconds(index * 60L))) }
            append("<programme><title>Interrupted")
        }
        val requests = refresh { uri ->
            if ("next_days" in uri.queryParameters()) 200 to interrupted
            else 200 to "<tv>${programme("Confirmed listing", today.plus(1, ChronoUnit.DAYS))}</tv>"
        }

        assertEquals(listOf(true, false), requests.map { "next_days" in it.queryParameters() })
        assertEquals(listOf("Confirmed listing"), savedTitles())
    }

    @Test fun aCustomGuideUsesTheExactPathAndQuerySuppliedByTheUser() {
        val customPath = "/external/guide.xml?signature=a%2Bb%3D&next_days=3"
        val requests = refresh(customPath) { 200 to "<tv>${programme("Custom guide", today)}</tv>" }

        assertEquals(listOf(customPath), requests.map(URI::toASCIIString))
        assertEquals(listOf("Custom guide"), savedTitles())
    }

    @Test fun aShortGuideIsExtendedForFavouritesWhileXmlListingsAndOtherProvidersStayIntact() {
        val channel = Channel(sourceId = "test", key = "1", name = "Test channel", epg = "test.tv", catchupDays = 7)
        val other = channel.copy(id = newId(), sourceId = "other")
        val yesterday = today.minus(1, ChronoUnit.DAYS)
        val tomorrow = today.plus(1, ChronoUnit.DAYS)
        val later = today.plus(4, ChronoUnit.DAYS)
        val xml = "<tv>${programme("Catch-up bulletin", yesterday)}${programme("XML broadcast", tomorrow)}</tv>"
        val api = listings(apiProgramme("Overlapping alternate title", tomorrow), apiProgramme("Café weekend", later))
        val requests = withProvider(guideResponse = { 200 to xml }, channelResponse = { 200 to api }) {
            store.stage(listOf(channel))
            store.commitCatalogue(channel.sourceId)
            store.toggleFavourite(channel)
            store.saveSource("other", "Another provider", "xtream", store.connection("test"))
            store.stage(listOf(other))
            store.commitCatalogue(other.sourceId)
            store.stageGuide(listOf(Programme("other", other.epg, "Other schedule", later.toEpochMilli(), later.plusSeconds(60).toEpochMilli())), "other-feed")
            store.commitGuide("other", "other-feed", 2)
            assertRefreshSucceeded()
        }

        assertEquals(listOf("1"), requestedStreamIds(requests))
        val programmes = store.guide(listOf(channel, other), yesterday.toEpochMilli(), later.plusSeconds(60).toEpochMilli())
        assertEquals(listOf("Catch-up bulletin", "XML broadcast", "Café weekend"), programmes["test:test.tv"]!!.map { it.title })
        val weekend = programmes["test:test.tv"]!!.last()
        assertEquals(later.toEpochMilli(), weekend.start)
        assertEquals(later.plusSeconds(60).toEpochMilli(), weekend.end)
        assertEquals(listOf("Other schedule"), programmes["other:test.tv"]!!.map { it.title })
    }

    @Test fun aFailedChannelScheduleDoesNotFailTheRefreshOrRemoveTheDownloadedGuide() {
        val channel = Channel(sourceId = "test", key = "1", name = "Test channel", epg = "test.tv")
        val requests = withProvider(
            guideResponse = { 200 to "<tv>${programme("Downloaded listing", today)}</tv>" },
            channelResponse = { 503 to "Channel schedule unavailable" }
        ) {
            store.stage(listOf(channel))
            store.commitCatalogue(channel.sourceId)
            store.toggleFavourite(channel)
            assertRefreshSucceeded()
        }

        assertEquals(listOf("1", "1", "1"), requestedStreamIds(requests))
        assertEquals(listOf("Downloaded listing"), savedTitles())
        assertEquals("ready", store.source("test")!!.status)
    }

    @Test fun browsingLoadsMissingChannelListingsOnceEvenWhenOneChannelHasNoFutureSchedule() {
        val updatedChannels = mutableListOf<String>()
        val channels = listOf(
            Channel(sourceId = "test", key = "2", name = "Arts", epg = "arts.tv"),
            Channel(sourceId = "test", key = "3", name = "News", epg = "news.tv")
        )
        val later = today.plus(4, ChronoUnit.DAYS)
        val requests = withProvider(guideResponse = { 404 to "" }, channelResponse = { uri ->
            val arts = uri.queryParameters()["stream_id"] == "2"
            200 to if (arts) listings(apiProgramme("Outdoor concert", later, "arts.tv")) else listings()
        }) {
            store.stage(channels)
            store.commitCatalogue("test")
            val catalogueRevision = repository.changes.value
            repeat(2) {
                repository.extendVisibleGuide(channels, later.toEpochMilli(), later.plusSeconds(3600).toEpochMilli()) {
                    updatedChannels.add(it.epg)
                }
            }
            assertEquals(catalogueRevision, repository.changes.value)
        }

        assertEquals(listOf("2", "3"), requestedStreamIds(requests).sorted())
        assertEquals(listOf("arts.tv"), updatedChannels)
        assertEquals(listOf("Outdoor concert"), savedTitles())
    }

    private fun requestedStreamIds(requests: List<URI>): List<String> = requests
        .filter { it.queryParameters()["action"] == "get_simple_data_table" }
        .map { it.queryParameters().getValue("stream_id") }

    private fun listings(vararg rows: String): String = """{"epg_listings":[${rows.joinToString(",")}]}"""

    private fun apiProgramme(title: String, start: Instant, epg: String = "test.tv"): String {
        val encodedTitle = Base64.getEncoder().encodeToString(title.toByteArray(Charsets.UTF_8))
        return """{"channel_id":"$epg","title":"$encodedTitle","start_timestamp":"${start.epochSecond}","stop_timestamp":"${start.plusSeconds(60).epochSecond}"}"""
    }

    private fun programme(title: String, start: Instant): String =
        """<programme channel="test.tv" start="${xmlTime.format(start)}" stop="${xmlTime.format(start.plusSeconds(60))}"><title>$title</title></programme>"""

    private fun savedTitles(): List<String> {
        val channels = store.library("live", sourceId = "test")
        return store.guide(channels, today.toEpochMilli(), today.plus(11, ChronoUnit.DAYS).toEpochMilli())
            .values.flatten().map { it.title }
    }

    private fun URI.queryParameters(): Map<String, String> = rawQuery.orEmpty().split('&').associate { pair ->
        pair.substringBefore('=') to URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
    }

    private suspend fun assertRefreshSucceeded() {
        val refreshed = repository.refresh("test")
        assertTrue(store.source("test")?.error, refreshed)
    }

    private fun refresh(customPath: String? = null, guideResponse: (URI) -> Pair<Int, String>): List<URI> =
        withProvider(customPath, guideResponse) { assertRefreshSucceeded() }.filter { it.path != "/player_api.php" }

    private fun withProvider(
        customPath: String? = null,
        guideResponse: (URI) -> Pair<Int, String>,
        channelResponse: (URI) -> Pair<Int, String> = { 200 to listings() },
        exercise: suspend () -> Unit
    ): List<URI> {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val address = "http://127.0.0.1:${server.localPort}"
        val requests = mutableListOf<URI>()
        val responder = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (error: SocketException) {
                    if (server.isClosed) break else throw error
                }
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val uri = URI(reader.readLine().split(' ')[1])
                    while (!reader.readLine().isNullOrBlank()) { }
                    val action = uri.queryParameters()["action"]
                    val (status, body) = if (uri.path != "/player_api.php") {
                        requests.add(uri)
                        guideResponse(uri)
                    } else if (action == "get_simple_data_table") {
                        requests.add(uri)
                        channelResponse(uri)
                    } else {
                        200 to when (action) {
                            null -> """{"user_info":{"auth":1}}"""
                            "get_live_streams" -> """[{"stream_id":1,"name":"Test channel","epg_channel_id":"test.tv","tv_archive":1,"tv_archive_duration":7}]"""
                            else -> "[]"
                        }
                    }
                    val bytes = body.toByteArray()
                    val output = it.getOutputStream()
                    output.write("HTTP/1.1 $status Reply\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    output.write(bytes)
                }
            }
        }
        try {
            val connection = Connection(address, "family & friends", "test+pass=1", customPath?.let { address + it }.orEmpty())
            store.saveSource("test", "Test provider", "xtream", connection)
            runBlocking { exercise() }
        } finally {
            server.close()
            responder.join()
        }
        return requests
    }
}
