package app.tellyho.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.net.URI
import java.time.Instant
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderClientTest {
    private fun withProviderReply(write: (OutputStream) -> Unit, check: (String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val reply = FutureTask<Unit> {
                server.accept().use { request ->
                    request.soTimeout = 5000
                    val headers = request.getInputStream().bufferedReader()
                    while (!headers.readLine().isNullOrBlank()) { }
                    write(request.getOutputStream())
                }
            }
            val responder = thread(isDaemon = true) { reply.run() }
            try {
                check("http://127.0.0.1:${server.localPort}/feed")
                reply.get(5, TimeUnit.SECONDS)
            } finally {
                server.close()
                responder.join(1000)
            }
        }
    }

    @Test fun plainPlaylistLargerThan128MiBCanBeDownloaded() {
        val client = ProviderClient(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir)
        val header = "#EXTM3U\n".toByteArray()
        val comment = ("#" + " ".repeat(65534) + "\n").toByteArray()
        val channel = "#EXTINF:-1,Last channel\nhttps://example.invalid/channel\n".toByteArray()
        val length = header.size + 2048L * comment.size + channel.size

        withProviderReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(header)
            repeat(2048) { output.write(comment) }
            output.write(channel)
        }) { url ->
            val playlist = client.download(url)
            try {
                assertEquals(length, playlist.length())
            } finally { playlist.delete() }
        }
    }

    @Test fun playlistWithDeclaredSizeAbove512MiBIsRejectedFromItsHeaders() {
        val client = ProviderClient(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir)
        val length = 512L * 1024 * 1024 + 1

        withProviderReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
        }) { url ->
            val error = assertThrows(ProviderRequestException::class.java) { client.download(url).delete() }
            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().contains("too large"))
        }
    }

    @Test fun httpGzipGuideKeepsListingsBeyond256MiBOfExpandedXml() {
        val compressed = ByteArrayOutputStream().also { buffer ->
            GZIPOutputStream(buffer).use { gzip ->
                gzip.write("<tv>".toByteArray())
                val comment = ("<!--" + " ".repeat(16 * 1024) + "-->").toByteArray()
                repeat(16384) { gzip.write(comment) }
                gzip.write("""<programme channel="one" start="20261109120000 +0000" stop="20261109130000 +0000"><title>Monday news</title></programme></tv>""".toByteArray())
            }
        }.toByteArray()
        val programmes = mutableListOf<Programme>()
        val now = Instant.parse("2026-11-06T12:00:00Z").toEpochMilli()
        val client = ProviderClient(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir)

        withProviderReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nContent-Encoding: gzip\r\nContent-Length: ${compressed.size}\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(compressed)
        }) { url ->
            client.readGuide(url) { input ->
                PlaylistParsers.xmltv(input, "source", setOf("one"), 3, now, programmes::add)
            }
        }

        assertEquals("Monday news", programmes.single().title)
    }

    @Test fun xtreamImportsLiveFilmsAndSeriesFromTheProviderApi() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val actions = mutableListOf<String>()
        val responder = thread(isDaemon = true) { repeat(7) { server.accept().use { request ->
            val reader = request.getInputStream().bufferedReader()
            val target = reader.readLine().split(' ')[1]
            while (!reader.readLine().isNullOrBlank()) { }
            val query = URI(target).rawQuery.orEmpty().split('&').associate { part -> val fields = part.split('=', limit = 2); fields[0] to fields.getOrElse(1) { "" } }
            val action = query["action"].orEmpty()
            actions.add(action)
            val body = when (action) {
                "" -> """{"user_info":{"auth":1},"server_info":{"timezone":"Europe/London"}}"""
                "get_live_categories", "get_vod_categories", "get_series_categories" -> """[{"category_id":"10","category_name":"UK | Entertainment"}]"""
                "get_live_streams" -> """[{"stream_id":100,"name":"BBC One FHD","category_id":10,"epg_channel_id":"BBCOne.uk","tv_archive":1,"tv_archive_duration":3}]"""
                "get_vod_streams" -> """[{"stream_id":200,"name":"A film","category_id":10,"container_extension":"mkv","genre":"Drama / Comedy","added":"1793260000"}]"""
                "get_series" -> """[{"series_id":300,"name":"A series","category_id":10,"cover":"https://example.com/poster.jpg"}]"""
                else -> "[]"
            }.toByteArray()
            request.getOutputStream().use { output -> output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); output.write(body); output.flush() }
        } } }
        try {
            val client = ProviderClient(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir)
            val connection = Connection("http://127.0.0.1:${server.localPort}", "user name", "password")
            val items = mutableListOf<Channel>()

            assertEquals("Europe/London", client.authenticate(connection))
            client.catalogue(Source("tv", "Family TV", "xtream"), connection, items::add)

            assertEquals(listOf("live", "movie", "series"), items.map { it.type })
            assertEquals(3, items.first().catchupDays)
            assertEquals("UK | Entertainment", items.first().category)
            assertEquals("mkv", items[1].extension)
            assertEquals("Drama|Comedy", items[1].genres)
            assertEquals(1_793_260_000_000L, items[1].added)
            assertEquals(7, actions.size)
        } finally { server.close(); responder.join(1000) }
    }
}
