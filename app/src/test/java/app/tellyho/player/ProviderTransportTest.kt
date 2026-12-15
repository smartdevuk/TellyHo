package app.tellyho.player

import android.app.Application
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderTransportTest {
    @get:Rule val temporary = TemporaryFolder()
    private data class Request(val path: String, val headers: Map<String, String>)
    private fun withReplies(replies: List<(Request, OutputStream) -> Unit>, check: (String, List<Request>) -> Unit) {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 7000
            val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
            val responses = FutureTask<Unit> {
                replies.forEach { reply -> server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val path = reader.readLine().split(' ')[1]
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine().orEmpty()
                        if (line.isBlank()) break
                        val fields = line.split(':', limit = 2)
                        if (fields.size == 2) headers[fields[0].lowercase()] = fields[1].trim()
                    }
                    val request = Request(path, headers).also(requests::add)
                    reply(request, socket.getOutputStream())
                } }
            }
            val responder = thread(isDaemon = true, name = "provider-transport-fixture") { responses.run() }
            try {
                check("http://127.0.0.1:${server.localPort}/player_api.php?username=private-user&password=private-password", requests)
                responses.get(5, TimeUnit.SECONDS)
            } finally { server.close(); responder.join(1000) }
        }
    }
    private fun response(output: OutputStream, body: ByteArray, status: Int = 200, headers: String = "") {
        output.write("HTTP/1.1 $status Reply\r\nContent-Length: ${body.size}\r\nConnection: close\r\n$headers\r\n".toByteArray())
        output.write(body)
        output.flush()
    }
    private fun json(value: String = "{\"ok\":true}") = value.toByteArray()

    @Test fun postersReadOnlyTitleInfoWithoutParsingEpisodesOrRetryingRateLimits() {
        val client = ProviderClient(temporary.newFolder())
        val film = Channel("f", "tv", "42", "movie", "Northern Lights")
        val show = film.copy(type = "series")
        withReplies(listOf(
            { _, output -> response(output, json("""{"info":{"imdb_rating":"7,8","imdb_id":"tt1234567"},"episodes":[""")) },
            { _, output -> response(output, json("""{"info":{"rating":"9.9","rating_5based":"4.0"}}""")) },
            { _, output -> response(output, json(), 429, "Retry-After: 300\r\n") },
        )) { address, requests ->
            val connection = Connection(address.substringBefore("/player_api.php"), "fixture", "test")
            val rated = client.posterInfo(show, connection)
            assertEquals("IMDb 7.8", rated.imdbLabel())
            assertEquals("tt1234567", rated.imdb)
            assertNull(client.posterInfo(film, connection).imdbLabel())
            val failure = assertThrows(ProviderRequestException::class.java) { client.posterInfo(film, connection) }
            assertEquals(300_000L, failure.retryAfterMillis)
            assertEquals(3, requests.size)
            assertTrue(requests.first().path.endsWith("action=get_series_info&series_id=42"))
            assertTrue(requests.last().path.endsWith("action=get_vod_info&vod_id=42"))
        }
    }

    @Test fun anHttp503IsRetriedAndGzipJsonIsDecodedEvenWhenTheProviderUsesAnHtmlMimeType() {
        val cache = temporary.newFolder()
        val compressed = ByteArrayOutputStream().also { bytes -> GZIPOutputStream(bytes).use { it.write(json()) } }.toByteArray()
        withReplies(listOf(
            { _, output -> response(output, json(), 503) },
            { _, output -> response(output, compressed, headers = "Content-Type: text/html\r\nContent-Encoding: gzip\r\n") },
        )) { address, requests ->
            assertTrue(ProviderClient(cache).json(address).getBoolean("ok"))
            assertEquals(2, requests.size)
            assertEquals("gzip", requests.last().headers["accept-encoding"])
            assertEquals(0, cache.listFiles()!!.size)
        }
    }

    @Test fun aTruncatedFileRetriesFromTheBeginningWithoutAppendingItsPartialContents() {
        val cache = temporary.newFolder()
        val content = ("#EXTM3U\n#" + " ".repeat(2048) + "\n#EXTINF:-1,One\nhttps://example.invalid/live\n").toByteArray()
        withReplies(listOf(
            { _, output ->
                output.write("HTTP/1.1 200 OK\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
                output.write(content, 0, 600)
            },
            { _, output -> response(output, content) },
        )) { address, requests ->
            val file = ProviderClient(cache).download(address)
            try { assertArrayEquals(content, file.readBytes()); assertEquals(2, requests.size) }
            finally { file.delete() }
            assertEquals(0, cache.listFiles()!!.size)
        }
    }

    @Test fun aCompressedResponseWithAMissingTrailerIsRetriedBeforeJsonParsing() {
        val compressed = ByteArrayOutputStream().also { bytes -> GZIPOutputStream(bytes).use { it.write(json()) } }.toByteArray()
        withReplies(listOf(
            { _, output -> response(output, compressed.copyOf(compressed.size - 5), headers = "Content-Encoding: gzip\r\n") },
            { _, output -> response(output, compressed, headers = "Content-Encoding: gzip\r\n") },
        )) { address, requests ->
            assertTrue(ProviderClient(temporary.newFolder()).json(address).getBoolean("ok"))
            assertEquals(2, requests.size)
        }
    }

    @Test fun anUnrequestedPartialResponseCannotBeImportedEvenIfItsJsonLooksValid() {
        val cache = temporary.newFolder()
        withReplies(listOf({ _, output -> response(output, json(), 206, "Content-Range: bytes 0-10/100\r\n") })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(cache).json(address) }

            assertEquals(206, error.httpStatus)
            assertFalse(error.retryable)
            assertEquals(1, requests.size)
            assertEquals(0, cache.listFiles()!!.size)
        }
    }

    @Test fun automaticUserAgentTriesCompatibilityOnceAndRemembersTheSuccessfulProfileForThatServer() {
        val client = ProviderClient(temporary.newFolder())
        withReplies(listOf(
            { _, output -> response(output, json(), 403) },
            { _, output -> response(output, json()) },
            { _, output -> response(output, json()) },
        )) { address, requests ->
            assertTrue(client.json(address).getBoolean("ok"))
            assertTrue(client.json("$address&action=get_live_categories").getBoolean("ok"))

            assertTrue(requests[0].headers["user-agent"].orEmpty().startsWith("TellyHo/"))
            assertEquals("Mozilla/5.0", requests[1].headers["user-agent"])
            assertEquals("Mozilla/5.0", requests[2].headers["user-agent"])
        }
    }

    @Test fun aCustomUserAgentIsNeverSilentlyReplacedWhenTheProviderRejectsIt() {
        withReplies(listOf({ _, output -> response(output, json(), 406) })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) {
                ProviderClient(temporary.newFolder(), "Family Player/1.0").json(address)
            }

            assertEquals(406, error.httpStatus)
            assertFalse(error.retryable)
            assertEquals("Family Player/1.0", requests.single().headers["user-agent"])
        }
    }

    @Test fun rejectedCredentialsAreNotRetriedAndDoNotAppearInTheError() {
        withReplies(listOf({ _, output -> response(output, "private-password".toByteArray(), 401) })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(temporary.newFolder()).json(address) }

            assertEquals(401, error.httpStatus)
            assertFalse(error.retryable)
            assertFalse(error.toString().contains("private-password"))
            assertFalse(error.toString().contains("private-user"))
            assertNull(error.cause)
            assertEquals(1, requests.size)
        }
        withReplies(listOf({ _, output -> response(output, json("{\"user_info\":{\"auth\":0}}")) })) { address, requests ->
            val connection = Connection(address.substringBefore("/player_api.php"), "private-user", "private-password")
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(temporary.newFolder()).authenticate(connection) }

            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().contains("username or password"))
            assertEquals(1, requests.size)
        }
    }

    @Test fun anExpiredAccountIsReportedWithoutFetchingTheCatalogue() {
        withReplies(listOf({ _, output -> response(output, json("{\"user_info\":{\"auth\":1,\"status\":\"Expired\"}}")) })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) {
                ProviderClient(temporary.newFolder()).authenticate(Connection(address.substringBefore("/player_api.php"), "user", "password"))
            }

            assertTrue(error.message.orEmpty().contains("expired"))
            assertFalse(error.retryable)
            assertEquals(1, requests.size)
        }
    }

    @Test fun browserVerificationPagesAreReportedWithoutUserAgentLoopsOrSavingThemAsPlaylists() {
        val cache = temporary.newFolder()
        withReplies(listOf({ _, output -> response(output, "<!DOCTYPE html><html>verify private-password</html>".toByteArray()) })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(cache).download(address) }

            assertTrue(error.message.orEmpty().contains("web page"))
            assertFalse(error.retryable)
            assertFalse(error.message.orEmpty().contains("private-password"))
            assertEquals(1, requests.size)
            assertEquals(0, cache.listFiles()!!.size)
        }
    }

    @Test fun expandedGzipDataCannotBypassTheDownloadSizeLimit() {
        val cache = temporary.newFolder()
        val compressed = ByteArrayOutputStream().also { bytes -> GZIPOutputStream(bytes).use { it.write(ByteArray(1024) { ' '.code.toByte() }) } }.toByteArray()
        withReplies(listOf({ _, output -> response(output, compressed, headers = "Content-Encoding: gzip\r\n") })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(cache).download(address, 128) }

            assertTrue(error.message.orEmpty().contains("too large"))
            assertFalse(error.retryable)
            assertEquals(1, requests.size)
            assertEquals(0, cache.listFiles()!!.size)
        }
    }

    @Test fun readGuideNeverReplaysAParserCallbackThatMayAlreadyHaveStagedListings() {
        var callbacks = 0
        withReplies(listOf({ _, output -> response(output, "<tv><programme/></tv>".toByteArray()) })) { address, requests ->
            assertThrows(ProviderRequestException::class.java) {
                ProviderClient(temporary.newFolder()).readGuide(address) {
                    callbacks++
                    it.read()
                    throw ProviderRequestException("Fixture connection interruption", retryable = true)
                }
            }
            assertEquals(1, callbacks)
            assertEquals(1, requests.size)
        }
    }

    @Test fun transientSetupFailuresHaveABoundedRetryBudgetAndAlwaysDisconnect() {
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val waits = mutableListOf<Long>()
        val http = ProviderHttp(sleep = waits::add, openConnection = { url ->
            opens.incrementAndGet()
            failingConnection(url, SocketTimeoutException("private-password"), closes)
        })

        val error = assertThrows(ProviderRequestException::class.java) { http.open("https://provider.example/private-password") }

        assertTrue(error.retryable)
        assertEquals(3, opens.get())
        assertEquals(3, closes.get())
        assertEquals(1600L, waits.sum())
        assertFalse(error.toString().contains("private-password"))
        assertNull(error.cause)
    }

    @Test fun aTlsCertificateFailureIsNotRetriedOrDowngradedToHttp() {
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val http = ProviderHttp(sleep = { fail("TLS failures must not retry") }, openConnection = { url ->
            opens.incrementAndGet()
            assertEquals("https", url.protocol)
            failingConnection(url, SSLHandshakeException("private-hostname"), closes)
        })

        val error = assertThrows(ProviderRequestException::class.java) { http.open("https://provider.example/private-password") }

        assertFalse(error.retryable)
        assertEquals(1, opens.get())
        assertEquals(1, closes.get())
        assertTrue(error.message.orEmpty().contains("secure connection"))
        assertNull(error.cause)
    }

    @Test fun aLongRetryAfterDoesNotCauseAnImmediateRequestLoop() {
        withReplies(listOf({ _, output -> response(output, json(), 429, "Retry-After: 120\r\n") })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(temporary.newFolder()).json(address) }

            assertTrue(error.retryable)
            assertEquals(120_000L, error.retryAfterMillis)
            assertTrue(error.message.orEmpty().contains("2 minutes"))
            assertEquals(1, requests.size)
        }
    }

    @Test fun aLongRetryAfterOnHttp403PreventsAnImmediateCompatibilityRequest() {
        withReplies(listOf({ _, output -> response(output, json(), 403, "Retry-After: 120\r\n") })) { address, requests ->
            val error = assertThrows(ProviderRequestException::class.java) { ProviderClient(temporary.newFolder()).json(address) }

            assertEquals(403, error.httpStatus)
            assertEquals(120_000L, error.retryAfterMillis)
            assertTrue(error.message.orEmpty().contains("2 minutes"))
            assertEquals(1, requests.size)
            assertTrue(requests.single().headers["user-agent"].orEmpty().startsWith("TellyHo/"))
        }
    }

    @Test fun aCompatibilityRetryHonoursAShortRetryAfter() {
        var opened = 0
        val waits = mutableListOf<Long>()
        val http = ProviderHttp(sleep = waits::add, openConnection = { url ->
            val status = if (++opened == 1) 403 else 200
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = status
                override fun getHeaderField(name: String?): String? = if (status == 403 && name == "Retry-After") "2" else null
            }
        })

        val request = http.open("https://provider.example/private-password")
        request.disconnect()

        assertEquals(2, opened)
        assertEquals(2000L, waits.sum())
    }

    private fun failingConnection(url: URL, failure: IOException, closes: AtomicInteger) = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() { closes.incrementAndGet() }
        override fun usingProxy() = false
        override fun getResponseCode(): Int = throw failure
    }
}
