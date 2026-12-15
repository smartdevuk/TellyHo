package app.tellyho.player

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaylistParsersTest {
    @Test fun m3uNamesKeepCommasInsideQuotedAttributesAndEncryptStreamAddresses() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-id="news.uk" group-title="News, UK" tvg-logo="https://example.com/icon.png",Sky News
            https://example.com/private/secret.m3u8
        """.trimIndent()
        val items = mutableListOf<Channel>()

        PlaylistParsers.m3u(playlist.byteInputStream(), "source", TestSecrets(), items::add)

        assertEquals("Sky News", items.single().name)
        assertEquals("News, UK", items.single().category)
        assertEquals("https://example.com/private/secret.m3u8", TestSecrets().decrypt(items.single().streamCipher))
        assertFalse(items.single().streamCipher.contains("secret"))
    }
    @Test fun invalidM3uDocumentsCannotBeTreatedAsSuccessfulImports() {
        assertTrue(runCatching { PlaylistParsers.m3u("<html>Login required</html>".byteInputStream(), "source", TestSecrets()) {} }.isFailure)
    }
    @Test fun xmltvGzipParsesLocalOffsetsAndFiltersUnmatchedChannels() {
        val xml = """<tv><programme channel="one" start="20261029120000 +0100" stop="20261029130000 +0100"><title>My show</title><desc>A description</desc><icon src="https://example.com/poster.jpg"/></programme><programme channel="unmatched" start="20261029120000 +0100" stop="20261029130000 +0100"><title>Other show</title></programme></tv>"""
        val compressed = ByteArrayOutputStream().also { output -> GZIPOutputStream(output).use { it.write(xml.toByteArray()) } }.toByteArray()
        val programmes = mutableListOf<Programme>()

        PlaylistParsers.xmltv(compressed.inputStream(), "source", setOf("one"), 3, Instant.parse("2026-10-29T11:30:00Z").toEpochMilli(), programmes::add)

        assertEquals(1, programmes.size)
        assertEquals(Instant.parse("2026-10-29T11:00:00Z").toEpochMilli(), programmes.single().start)
        assertEquals("https://example.com/poster.jpg", programmes.single().poster)
        assertEquals("My show", programmes.single().title)
    }
    @Test fun xmltvKeepsTheFullFutureScheduleAndStillSkipsExpiredHistory() {
        val xml = """<tv>
            <programme channel="one" start="20261020120000 +0000" stop="20261020130000 +0000"><title>Expired</title></programme>
            <programme channel="one" start="20261111120000 +0000" stop="20261111130000 +0000"><title>Two weeks ahead</title></programme>
            <programme channel="one" start="20261229120000 +0000" stop="20261229130000 +0000"><title>Two months ahead</title></programme>
        </tv>"""
        val programmes = mutableListOf<Programme>()

        PlaylistParsers.xmltv(xml.byteInputStream(), "source", setOf("one"), 3, Instant.parse("2026-10-29T11:30:00Z").toEpochMilli(), programmes::add)

        assertEquals(listOf("Two weeks ahead", "Two months ahead"), programmes.map { it.title })
    }
    @Test fun xmltvRejectsEntityDeclarationsAndTruncatedDocuments() {
        val entity = """<!DOCTYPE tv [<!ENTITY secret SYSTEM "file:///etc/passwd">]><tv><programme channel="one" start="20261029120000 +0000" stop="20261029130000 +0000"><title>&secret;</title></programme></tv>"""

        assertTrue(runCatching { PlaylistParsers.xmltv(entity.byteInputStream(), "source", setOf("one"), 3) {} }.isFailure)
        assertTrue(runCatching { PlaylistParsers.xmltv("<tv><programme".byteInputStream(), "source", setOf("one"), 3) {} }.isFailure)
    }
}
