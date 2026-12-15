package app.tellyho.player

import org.json.JSONArray
import org.json.JSONObject

private val imdbId = Regex("tt[0-9]{5,12}")
private val imdbPage = Regex("""(?:https?://)?(?:www\.|m\.)?imdb\.com/title/(tt[0-9]{5,12})(?:[/?#].*)?""")
private val imdbDigits = Regex("[0-9]{5,12}")
private val directoryId = Regex("[1-9][0-9]{0,11}")
private val validYear = Regex("(?:19|20)\\d\\d")
private val editionName = Regex("(?i)\\b(?:director['’]?s cut|extended(?: edition| cut)?|theatrical(?: cut)?|final cut|unrated|special edition)\\b")
private val resolution = Regex("(?i)\\b(4k|uhd|2160p?|1080p?|720p?|fhd|hd|sd)\\b")

private fun JSONArray?.objects(): Sequence<JSONObject> = sequence {
    val list = this@objects ?: return@sequence
    for (i in 0 until list.length()) list.optJSONObject(i)?.let { yield(it) }
}
private fun JSONObject.identifier(name: String, format: Regex): String? = sequenceOf(name, name + "_id", name + "Id")
    .map { text(it).lowercase() }.firstOrNull(format::matches)

private fun JSONObject.imdbTitleId(): String? {
    for (key in listOf("imdb", "imdb_id", "imdbId", "imdb_url")) {
        val value = text(key).trim().lowercase()
        if (value.isEmpty()) continue
        if (imdbId.matches(value)) return value
        if ((key == "imdb_id" || key == "imdbId") && imdbDigits.matches(value) && value.any { it != '0' }) {
            return "tt" + value.padStart(7, '0')
        }
        imdbPage.matchEntire(value)?.let { return it.groupValues[1] }
    }
    return null
}

private fun String.ratingTenths(): Int? = replace(',', '.').toDoubleOrNull()
    ?.takeIf { it in 1.0..10.0 }?.let { kotlin.math.round(it * 10).toInt() }

internal fun JSONObject.imdbScore(): Int {
    // Xtream's generic rating and Plex's userRating may have entirely different sources.
    for (field in listOf("imdb_rating", "imdbRating", "imdb_score", "imdbScore")) {
        text(field).ratingTenths()?.let { return it }
    }
    for (rating in optJSONArray("Rating").objects()) {
        if (rating.text("image") == "imdb://image.rating") rating.text("value").ratingTenths()?.let { return it }
    }
    for (name in listOf("rating", "audienceRating")) {
        if (text(name + "Image") == "imdb://image.rating") text(name).ratingTenths()?.let { return it }
    }
    return 0
}

internal fun Channel.withProviderIds(row: JSONObject): Channel {
    if (type == "live") return this
    return copy(
        imdb = row.imdbTitleId() ?: imdb,
        imdbRating = row.imdbScore().takeIf { it > 0 } ?: imdbRating,
        tmdb = row.identifier("tmdb", directoryId) ?: tmdb,
        tvdb = row.identifier("tvdb", directoryId) ?: tvdb,
        edition = row.text("edition").ifBlank { edition.ifBlank { editionName.find(name)?.value.orEmpty() } }.take(60),
        quality = row.text("quality").ifBlank { quality.ifBlank { resolution.find(name)?.value.orEmpty() } }.take(32),
        year = sequenceOf(year, row.text("releaseDate"), row.text("release_date"), row.text("releasedate"), row.text("first_air_date"))
            .map { it.take(4) }.firstOrNull(validYear::matches).orEmpty(),
    )
}

internal fun plexItem(row: JSONObject, sourceId: String, category: String, parent: Channel? = null): Channel {
    val key = row.text("ratingKey")
    val type = when (row.text("type")) {
        "show" -> "series"
        "movie" -> "movie"
        "episode" -> "episode"
        else -> throw PlexFailure(PlexInvalid)
    }
    val title = row.text("title")
    if (!plexNumber.matches(key) || title.isBlank() || (parent != null) != (type == "episode")) throw PlexFailure(PlexInvalid)
    if (parent != null && row.text("grandparentRatingKey").let { it.isNotBlank() && it != parent.key }) throw PlexFailure(PlexInvalid)
    val ids = row.optJSONArray("Guid").objects().map { it.text("id") }.plus(row.text("guid"))
        .map { it.substringBefore('?').lowercase() }.toList()
    fun identifier(scheme: String, regex: Regex) = ids.firstOrNull { it.startsWith(scheme) && regex.matches(it.removePrefix(scheme)) }
        ?.removePrefix(scheme).orEmpty()
    val media = row.optJSONArray("Media").objects().firstOrNull()
    val durationMs = row.optLong("duration").coerceAtLeast(0)
    val position = row.optLong("viewOffset").coerceAtLeast(0).takeIf { it > 0 }
        ?: if (row.optInt("viewCount") > 0) durationMs else 0L
    val thumb = row.text("thumb").takeIf(plexArtPath::matches)
    return Channel(sourceId = sourceId, key = key, type = type, name = title.take(255),
        category = category, logo = if (thumb != null) "plex-art://" + sourceId + thumb else parent?.logo.orEmpty(),
        year = row.text("year").takeIf(validYear::matches).orEmpty(), added = row.optLong("addedAt") * 1000,
        description = row.text("summary"), parentId = parent?.id.orEmpty(),
        season = row.optInt("parentIndex"), episode = row.optInt("index"), duration = durationMs,
        genres = row.optJSONArray("Genre").objects().map { it.text("tag") }.filter { it.isNotBlank() }.distinct().joinToString("|"),
        extension = media?.text("container")?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) } ?: "mp4",
        quality = when (val quality = media?.text("videoResolution").orEmpty()) {
            "4k", "2160" -> "4K"
            "1080", "720", "480", "576" -> quality + "p"
            else -> quality.take(12)
        },
        imdbRating = row.imdbScore(),
        imdb = identifier("imdb://", imdbId), tmdb = identifier("tmdb://", directoryId), tvdb = identifier("tvdb://", directoryId),
        edition = row.text("editionTitle").take(60), position = position, progressDuration = durationMs,
        updatedAt = row.optLong("lastViewedAt").coerceAtLeast(0) * 1000)
}

internal fun plexPart(metadata: JSONObject, ratingKey: String): String {
    val row = metadata.optJSONArray("Metadata")?.optJSONObject(0) ?: throw PlexFailure(PlexInvalid)
    if (row.text("ratingKey") != ratingKey) throw PlexFailure(PlexInvalid)
    for (media in row.optJSONArray("Media").objects()) {
        val parts = media.optJSONArray("Part") ?: continue
        if (parts.length() != 1) continue
        val part = parts.getJSONObject(0)
        if (part.optBoolean("exists", true) && part.optBoolean("accessible", true) && plexPartPath.matches(part.text("key"))) return part.text("key")
    }
    throw PlexFailure("Plex has no single, directly playable file for this title. Try another source.")
}

// Treat partial or repeating pages as failures. The caller replaces the saved catalogue only upon completion.
internal fun plexPages(path: String, request: (String) -> JSONObject, receive: (JSONObject) -> Unit) {
    var start = 0
    var total: Int? = null
    val seen = HashSet<String>()
    while (true) {
        val page = request(path + (if ('?' in path) "&" else "?") + "includeGuids=1&X-Plex-Container-Start=" + start + "&X-Plex-Container-Size=100")
        val rows = page.optJSONArray("Metadata") ?: if (page.optInt("size", -1) == 0) JSONArray() else throw PlexFailure(PlexInvalid)
        val size = rows.length()
        val reported = page.optInt("totalSize", -1)
        if (page.optInt("size", size) != size || page.optInt("offset", start) != start ||
            (total != null && reported != total) || start + size > 500_000) throw PlexFailure(PlexInvalid)
        if (reported >= 0) total = reported
        for (i in 0 until size) {
            val item = rows.getJSONObject(i)
            if (!seen.add(item.text("ratingKey"))) throw PlexFailure(PlexInvalid)
            receive(item)
        }
        start += size
        if (total == null) {
            if (size < 100) return
        } else {
            if (start == total) return
            if (size == 0 || start > total) throw PlexFailure(PlexInvalid)
        }
    }
}

internal fun plexProgressPath(key: String, time: Long, complete: Boolean): String {
    require(plexNumber.matches(key) && time >= 0)
    val action = if (complete) "scrobble" else "progress"
    return "/:/" + action + "?key=" + key + "&identifier=com.plexapp.plugins.library" +
        if (complete) "" else "&time=" + time + "&state=stopped"
}
