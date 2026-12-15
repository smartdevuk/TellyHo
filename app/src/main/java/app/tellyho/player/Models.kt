package app.tellyho.player

import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()
fun encoded(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
fun httpUrl(value: String): String {
    val uri = runCatching { URI(value.trim()) }.getOrNull()
    require(uri != null && uri.scheme?.lowercase() in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) { "Enter a valid HTTP or HTTPS address." }
    return value.trim()
}

data class Source(val id: String, val name: String, val type: String, val syncedAt: Long = 0,
                  val status: String = "ready", val error: String = "", val timezone: String = "UTC")

fun validatedProviderUserAgent(value: String): String {
    require(value.length <= 256 && value.all { it in ' '..'~' }) { "Use up to 256 characters on one line, without special control characters." }
    return value.trim()
}

class Connection(val address: String, val username: String = "", val password: String = "", val epg: String = "", val userAgent: String = "") {
    fun endpoint(action: String? = null, parameters: Map<String, String> = emptyMap()): String {
        val query = linkedMapOf("username" to username, "password" to password)
        if (action != null) query["action"] = action
        query.putAll(parameters)
        return "${address.trimEnd('/')}/player_api.php?" + query.entries.joinToString("&") { "${encoded(it.key)}=${encoded(it.value)}" }
    }
    fun guideUrls(type: String): List<String> {
        if (epg.isNotBlank()) return listOf(epg)
        if (type != "xtream") return emptyList()
        val xmltv = "${address.trimEnd('/')}/xmltv.php?username=${encoded(username)}&password=${encoded(password)}"
        return listOf("$xmltv&next_days=90", xmltv)
    }
    fun stream(item: Channel): String = "${address.trimEnd('/')}/${if (item.type == "live") "live" else if (item.type == "movie") "movie" else "series"}/${encoded(username)}/${encoded(password)}/${encoded(item.key)}.${if (item.type == "live") "m3u8" else item.extension}"
}

data class Channel(
    val id: String = newId(), val sourceId: String, val key: String, val type: String = "live",
    val name: String, val category: String = "Uncategorised", val epg: String = "", val logo: String = "",
    val description: String = "", val extension: String = "mp4", val catchupDays: Int = 0,
    val order: Int = 0, val added: Long = 0, val year: String = "", val genres: String = "",
    val available: Boolean = true, val parentId: String = "", val season: Int = 0,
    val episode: Int = 0, val duration: Long = 0, val streamCipher: String = "",
    val favourite: Boolean = false, val position: Long = 0, val progressDuration: Long = 0,
    val imdb: String = "", val tmdb: String = "", val tvdb: String = "", val edition: String = "", val quality: String = "",
    val updatedAt: Long = 0, val separated: Boolean = false, val copies: List<Channel> = emptyList(),
    internal val matchedId: String = "", val imdbRating: Int = 0, internal val localRating: Int = 0,
    val seriesTitle: String = "",
) {
    val groupId: String get() = matchedId.ifEmpty { id }
    val versions: List<Channel> get() = copies.ifEmpty { listOf(this) }
}

data class ChannelCollection(val id: String, val name: String, val channels: List<Channel>)

data class Programme(val sourceId: String, val epg: String, val title: String, val start: Long,
                     val end: Long, val description: String = "", val poster: String = "") {
    val duration: Long get() = (end - start).coerceAtLeast(0)
    fun current(now: Long = System.currentTimeMillis()): Boolean = start <= now && end > now
}

data class Favourite(val id: String = newId(), val sourceId: String, val name: String, val epg: String,
                     val preferredKey: String, val quality: String, val catchup: Boolean,
                     val order: Int, val itemId: String? = null, val channel: Channel? = null)

data class ProgrammeReminder(val id: String, val sourceId: String, val itemId: String?, val channelName: String,
                             val epg: String, val preferredKey: String, val title: String, val start: Long, val end: Long,
                             val notifyAt: Long, val delivered: Boolean = false, val dismissed: Boolean = false, val shown: Boolean = false)

fun ProgrammeReminder.matches(channel: Channel, programme: Programme): Boolean = sourceId == channel.sourceId && start == programme.start &&
    (itemId == channel.id || (itemId == null && epg == channel.epg && ChannelMatcher.name(channelName) == ChannelMatcher.name(channel.name)))

object ChannelMatcher {
    private val qualityTokens = Regex("\\b(full[\\s-]*hd|fhd|uhd|hd|sd|4k|1080[pi]?|720[pi]?|2160[pi]?|hevc|h[ .]?26[45]|\\d{2}fps|backup|raw)\\b")
    private val regions = Regex("\\b(northern ireland|north west|north east|south west|south east|east midlands|west midlands|scotland|wales|london|yorkshire|midlands|anglia|meridian|granada|central|border|ulster|east|west)\\b")
    fun quality(name: String): String = when {
        Regex("\\b(fhd|full[\\s-]*hd|1080[pi]?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> "fhd"
        Regex("\\b(uhd|4k|2160[pi]?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> "uhd"
        Regex("\\b(hd|720[pi]?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> "hd"
        Regex("\\bsd\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> "sd"
        else -> ""
    }
    fun name(value: String): String {
        var text = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        text = text.replace(Regex("^\\[?(uk|gb|united kingdom)\\]?[\\s:|\\-]+"), "")
        text = text.replace(qualityTokens, " ")
        text = Regex("\\b(bbc|itv)\\s*(one|two|three|four)\\b").replace(text) { it.groupValues[1] + mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4")[it.groupValues[2]] }
        text = Regex("\\b(bbc|itv)\\s+(\\d+)\\b").replace(text, "$1$2")
        return text.replace(Regex("[^a-z0-9+]+"), " ").trim().replace(Regex("\\s+"), " ")
    }
    private fun region(name: String, epg: String): String {
        val expanded = epg.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase(Locale.ROOT).replace(Regex("[_.-]"), " ")
        return regions.find("${name(name)} $expanded")?.value.orEmpty()
    }
    private fun shift(name: String, epg: String): String = Regex("(?:\\+|plus)\\s*(\\d+)", RegexOption.IGNORE_CASE).find("$name $epg")?.groupValues?.get(1) ?: "0"
    fun matches(favourite: Favourite, item: Channel): Boolean {
        if (favourite.sourceId != item.sourceId || item.type != "live" || !item.available) return false
        if (region(favourite.name, favourite.epg) != region(item.name, item.epg) || shift(favourite.name, favourite.epg) != shift(item.name, item.epg)) return false
        return name(favourite.name).isNotBlank() && name(favourite.name).replace(" ", "") == name(item.name).replace(" ", "")
    }
    fun replacement(favourite: Favourite, candidates: List<Channel>, reserved: Set<String> = emptySet()): Channel? {
        val matches = candidates.filter { it.id !in reserved && matches(favourite, it) }
        matches.firstOrNull { it.key == favourite.preferredKey && (!favourite.catchup || it.catchupDays > 0) }?.let { return it }
        val preferred = favourite.quality.ifBlank { "fhd" }
        return matches.maxWithOrNull(compareBy<Channel>(
            { if (favourite.epg.isNotBlank() && it.epg.equals(favourite.epg, true)) 1 else 0 },
            { if (it.catchupDays > 0) 1 else 0 }, { if (quality(it.name) == preferred) 1 else 0 },
            { mapOf("fhd" to 4, "hd" to 3, "uhd" to 2, "sd" to 1).getOrDefault(quality(it.name), 0) },
            { if (it.id == favourite.itemId) 1 else 0 }, { -it.order }, { it.id },
        ))
    }
}

object Catchup {
    fun available(channel: Channel, programme: Programme, now: Long = System.currentTimeMillis()): Boolean =
        channel.type == "live" && channel.available && channel.catchupDays > 0 && channel.sourceId == programme.sourceId && channel.epg == programme.epg &&
            programme.start < now && programme.end > programme.start && programme.start >= now - channel.catchupDays.coerceAtMost(30) * 86_400_000L
    fun url(connection: Connection, source: Source, channel: Channel, programme: Programme, position: Long = 0, now: Long = System.currentTimeMillis()): Pair<String, Long> {
        require(available(channel, programme, now)) { "Catch-up is unavailable for this programme." }
        val elapsed = (now - programme.start).coerceIn(0, programme.duration)
        val requested = position.coerceIn(0, (elapsed - 1).coerceAtLeast(0))
        val start = Math.floorDiv(programme.start + requested, 60_000) * 60_000
        val zone = runCatching { ZoneId.of(source.timezone) }.getOrDefault(ZoneId.of("UTC"))
        val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd:HH-mm", Locale.ROOT).withZone(zone).format(Instant.ofEpochMilli(start))
        val minutes = ((programme.end - start + 59_999) / 60_000).coerceAtLeast(1)
        return "${connection.address.trimEnd('/')}/timeshift/${encoded(connection.username)}/${encoded(connection.password)}/$minutes/$stamp/${encoded(channel.key)}.ts" to (start - programme.start)
    }
}
