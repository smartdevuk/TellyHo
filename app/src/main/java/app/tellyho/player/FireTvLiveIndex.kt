package app.tellyho.player

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class LiveScope(val label: String) { All("All"), Now("On now"), Soon("Starts soon") }
data class LiveResult(val channel: Channel, val programme: Programme?)
data class LiveResults(
    val scope: LiveScope = LiveScope.All, val rows: List<LiveResult> = emptyList(), val total: Int = 0,
    val asOf: Long = 0L, val searching: Boolean = false, val failed: Boolean = false,
)

private const val Hour = 3_600_000L
private val spaces = Regex("\\s+")
private val qualityTokens = listOf("sd", "hd", "fhd", "uhd", "4k").associateWith { Regex("\\b$it\\b") }

// A search for a specific HD feed shouldn't match FHD or UHD just because the suffix is shared.
private fun String.matchesToken(token: String): Boolean = token in this && qualityTokens[token]?.containsMatchIn(this) != false

// Share a schedule between channel versions and omit artwork, descriptions and playback credentials.
internal class FireTvLiveIndex(
    private val stations: List<Station>, val sources: List<Source>, val favourites: List<Favourite>,
    val recent: List<Channel>, val recentListings: Map<String, List<Programme>>,
) {
    class Station(val id: String, val name: String, val rank: Int, val listings: List<Programme>)
    private class Match(val station: Station, val show: Programme?, val relevance: Int)

    suspend fun search(store: LibraryStore, filters: Filters, scope: LiveScope, now: Long): LiveResults {
        val term = filters.search.trim().lowercase()
        val tokens = if (term.isBlank()) emptyList() else term.split(spaces)
        val results = ArrayList<Match>()
        val matchedTitles = hashSetOf<Programme>()
        val context = currentCoroutineContext()
        for (station in stations) {
            context.ensureActive()
            val channelMatch = tokens.all(station.name::matchesToken)
            var live = false
            for (show in station.listings) {
                if (show.end <= now || show.start > now + Hour) continue
                val nowShowing = show.start <= now
                if (nowShowing) live = true
                if (nowShowing && scope == LiveScope.Soon || !nowShowing && scope == LiveScope.Now) continue
                if (!channelMatch && tokens.any { !station.name.matchesToken(it) && !show.title.contains(it, ignoreCase = true) }) continue
                // One result per airing for title searches. Explicit channel searches still offer each version.
                if ((!channelMatch || tokens.isEmpty()) && !matchedTitles.add(show)) continue
                val exact = term == station.name || show.title.equals(term, ignoreCase = true)
                results.add(Match(station, show, if (exact) 0 else 1))
            }
            if (channelMatch && !live && scope == LiveScope.All) {
                results.add(Match(station, null, if (term == station.name) 0 else 2))
            }
        }
        results.sortWith(compareBy<Match> { it.relevance }.thenBy { (it.show?.start ?: now).coerceAtLeast(now) }
            .thenBy { it.station.rank })
        context.ensureActive()
        val page = results.take(filters.limit)
        val channels = page.map { it.station.id }.distinct().chunked(800).flatMap { ids ->
            val placeholders = ids.joinToString(",") { "?" }
            store.queryItems("""
                SELECT ${store.decoratedColumns} FROM items i LEFT JOIN progress p ON p.itemId=i.id
                WHERE i.type='live' AND i.available=1 AND i.id IN ($placeholders)
            """.trimIndent(), ids)
        }.associateBy { it.id }
        val rows = page.mapNotNull { hit -> channels[hit.station.id]?.let { LiveResult(it, hit.show) } }
        return LiveResults(scope, rows, results.size, now)
    }
}

internal suspend fun LibraryStore.liveIndex(now: Long): FireTvLiveIndex {
    val context = currentCoroutineContext()
    val favourites = favourites()
    val recent = recent()
    val preferred = (favourites.mapNotNull { it.itemId } + recent.map { it.id }).distinct().withIndex().associate { it.value to it.index }
    val schedules = mutableMapOf<Pair<String, String>, MutableList<Programme>>()
    // Seek to the most recent slot on each station, then scan forward by start time. A provider
    // retaining weeks of listings must not make opening the search proportional to its whole guide.
    readableDatabase.rawQuery("""
        SELECT p.sourceId,p.epg,p.title,p.start,p.end
        FROM (SELECT DISTINCT sourceId,epg FROM items WHERE type='live' AND available=1 AND epg!='') s
        CROSS JOIN programmes p ON p.sourceId=s.sourceId AND p.epg=s.epg
        WHERE p.start BETWEEN COALESCE((
            SELECT MAX(g.start) FROM programmes g
            WHERE g.sourceId=s.sourceId AND g.epg=s.epg AND g.start<=?1
        ),CAST(?1 AS INTEGER)) AND ?2
        AND p.end > MAX(p.start, CAST(?1 AS INTEGER))
    """.trimIndent(), arrayOf(now.toString(), (now + Hour + 60_000).toString())).use { cursor ->
        while (cursor.moveToNext()) {
            context.ensureActive()
            val key = cursor.getString(0) to cursor.getString(1)
            schedules.getOrPut(key) { mutableListOf() }
                .add(Programme(key.first, key.second, cursor.getString(2), cursor.getLong(3), cursor.getLong(4)))
        }
    }
    val stations = mutableListOf<FireTvLiveIndex.Station>()
    readableDatabase.rawQuery("""
        SELECT id,name,sourceId,epg FROM items WHERE type='live' AND available=1 ORDER BY sortOrder,id
    """.trimIndent(), null).use { cursor ->
        while (cursor.moveToNext()) {
            context.ensureActive()
            val id = cursor.getString(0)
            stations.add(FireTvLiveIndex.Station(id, cursor.getString(1).lowercase(),
                preferred[id] ?: Int.MAX_VALUE, schedules[cursor.getString(2) to cursor.getString(3)].orEmpty()))
        }
    }
    stations.sortBy { it.rank }
    return FireTvLiveIndex(stations, sources(), favourites, recent, guide(recent, now, now + 1))
}
