package app.tellyho.player

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.FilterInputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

object PlaylistParsers {
    private val xmlDateFormat = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")
    private val xmlDateSeparator = Regex("\\s+")
    fun m3u(input: InputStream, sourceId: String, secrets: Secrets, emit: (Channel) -> Unit) {
        var valid = false
        var pending: Map<String, String>? = null
        var order = 0
        input.bufferedReader().useLines { lines -> lines.forEach { raw ->
            val line = raw.trim().removePrefix("\uFEFF")
            when {
                line.startsWith("#EXTM3U") -> valid = true
                line.startsWith("#EXTINF:") -> {
                    val attributes = Regex("([\\w-]+)=\"([^\"]*)\"").findAll(line).associate { it.groupValues[1] to it.groupValues[2] }.toMutableMap()
                    var quoted = false
                    val comma = line.indexOfFirst { character -> if (character == '"') quoted = !quoted; character == ',' && !quoted }
                    attributes["name"] = if (comma >= 0) line.substring(comma + 1).trim() else attributes["tvg-name"].orEmpty()
                    pending = attributes
                }
                line.isNotBlank() && !line.startsWith('#') && pending != null -> {
                    val attributes = pending!!
                    if (runCatching { httpUrl(line) }.isSuccess) {
                        val hash = MessageDigest.getInstance("SHA-256").digest(line.toByteArray()).joinToString("") { "%02x".format(it) }
                        emit(Channel(sourceId = sourceId, key = hash, name = attributes["name"].orEmpty().ifBlank { "Unnamed channel" }.take(255),
                            category = attributes["group-title"].orEmpty().ifBlank { "Uncategorised" }.take(255), epg = attributes["tvg-id"].orEmpty().take(255),
                            logo = attributes["tvg-logo"].orEmpty(), order = order++, streamCipher = secrets.encrypt(line)))
                    }
                    pending = null
                }
            }
        } }
        require(valid) { "The provider did not return an extended M3U playlist." }
    }

    fun xmlTime(value: String): Long? = runCatching {
        val parts = value.trim().split(xmlDateSeparator)
        val date = LocalDateTime.parse(parts[0].take(14), xmlDateFormat)
        date.toInstant(if (parts.size > 1) ZoneOffset.of(parts[1]) else ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()

    fun xmltv(input: InputStream, sourceId: String, epgIds: Set<String>, historyDays: Int, now: Long = System.currentTimeMillis(), emit: (Programme) -> Unit) {
        val buffered = BufferedInputStream(input, 65_536)
        buffered.mark(2)
        val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
        buffered.reset()
        BoundedGuideInput(if (gzip) GZIPInputStream(buffered, 65_536) else buffered).use { stream ->
            parseGuide(stream, sourceId, epgIds, now - historyDays.coerceIn(2, 30) * 86_400_000L, emit)
        }
    }
    private fun parseGuide(stream: InputStream, sourceId: String, epgIds: Set<String>, earliest: Long, emit: (Programme) -> Unit) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(stream, null)
        var valid = false
        var count = 0
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.DOCDECL) require(!parser.text.contains("<!ENTITY", true) && !parser.text.contains('[')) { "Guide entity declarations are not supported." }
            if (event == XmlPullParser.START_TAG && parser.name == "tv") valid = true
            if (event == XmlPullParser.START_TAG && parser.name == "programme") {
                val epg = parser.getAttributeValue(null, "channel").orEmpty()
                val matched = epg in epgIds
                val start = if (matched) xmlTime(parser.getAttributeValue(null, "start").orEmpty()) else null
                val end = if (matched) xmlTime(parser.getAttributeValue(null, "stop").orEmpty()) else null
                val eligible = start != null && end != null && end > start && end >= earliest
                var title = "Programme information unavailable"
                var description = ""
                var poster = ""
                val depth = parser.depth
                while (true) {
                    val next = parser.nextToken()
                    if (next == XmlPullParser.END_DOCUMENT) error("The guide was interrupted.")
                    if (next == XmlPullParser.END_TAG && parser.depth == depth) break
                    if (eligible && next == XmlPullParser.START_TAG && parser.depth == depth + 1) {
                        when (parser.name) {
                            "title" -> title = parser.nextText().take(255)
                            "desc" -> description = parser.nextText().take(4096)
                            "icon" -> poster = parser.getAttributeValue(null, "src").orEmpty().take(2048)
                        }
                    }
                }
                if (eligible) {
                    require(++count <= 1_000_000) { "This guide is too large for this device. The previous guide has been kept." }
                    emit(Programme(sourceId, epg.take(255), title, start!!, end!!, description, poster))
                }
            }
            event = parser.nextToken()
        }
        require(valid) { "The provider did not return a valid XMLTV guide." }
    }

}

internal class BoundedGuideInput(input: InputStream) : FilterInputStream(input) {
    private var total = 0L
    private fun counted(size: Int): Int {
        if (size > 0) {
            total += size
            require(total <= MAX_PROVIDER_FILE_BYTES) { "The guide exceeds 512 MiB. Your previous guide has been kept." }
        }
        return size
    }
    override fun read(): Int { val result = `in`.read(); if (result >= 0) counted(1); return result }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = counted(`in`.read(buffer, offset, length))
}
