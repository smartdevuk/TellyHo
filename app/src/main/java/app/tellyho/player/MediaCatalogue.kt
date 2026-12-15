package app.tellyho.player

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.text.Normalizer
import java.util.Locale

internal fun createCatalogueTables(db: SQLiteDatabase) {
    for (table in listOf("items", "item_staging")) {
        val existing = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
        }
        for (name in listOf("imdb", "tmdb", "tvdb", "edition", "mediaQuality", "groupId")) {
            if (name !in existing) db.execSQL("ALTER TABLE $table ADD COLUMN $name TEXT NOT NULL DEFAULT ''")
        }
        if ("imdbRating" !in existing) db.execSQL("ALTER TABLE $table ADD COLUMN imdbRating INTEGER NOT NULL DEFAULT 0")
        if ("separated" !in existing) db.execSQL("ALTER TABLE $table ADD COLUMN separated INTEGER NOT NULL DEFAULT 0")
        if ("groupId" !in existing) db.execSQL("UPDATE $table SET groupId=id WHERE type!='live'")
    }
    db.execSQL("CREATE TABLE IF NOT EXISTS title_ratings(imdb TEXT PRIMARY KEY,score INTEGER NOT NULL)")
    db.execSQL("CREATE INDEX IF NOT EXISTS grouped_titles ON items(groupId,available)")
    db.execSQL("CREATE TABLE IF NOT EXISTS saved_titles(itemId TEXT PRIMARY KEY REFERENCES items(id) ON DELETE CASCADE,added INTEGER NOT NULL)")
    db.execSQL("CREATE TABLE IF NOT EXISTS follows(title TEXT PRIMARY KEY COLLATE NOCASE)")
    db.execSQL("CREATE TABLE IF NOT EXISTS follow_alarms(reminderId TEXT PRIMARY KEY REFERENCES reminders(id) ON DELETE CASCADE,title TEXT NOT NULL COLLATE NOCASE)")
    db.execSQL("CREATE TABLE IF NOT EXISTS collections(id TEXT PRIMARY KEY,name TEXT NOT NULL COLLATE NOCASE UNIQUE)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS collection_members(
        collectionId TEXT NOT NULL REFERENCES collections(id) ON DELETE CASCADE,
        itemId TEXT NOT NULL REFERENCES items(id) ON DELETE CASCADE,position INTEGER NOT NULL,
        PRIMARY KEY(collectionId,itemId))""")
}

private val releaseYear = Regex("""\b(?:18|19|20)\d{2}\b""")
private val yearSuffix = Regex("""\s*[\[(]((?:18|19|20)\d{2})[)\]]\s*$""")
private val qualitySuffix = Regex("""(?i)\s+[\[(]?(?:4k|1080p|2160p|720p|fhd|hd|uhd|sd)[)\]]?\s*$""")
private val editionMarker = Regex("""(?i)\b(director'?s cut|theatrical|extended|unrated|remastered|final cut|special edition)\b""")
private val punctuation = Regex("""[^\p{L}\p{N}]+""")
private val imdbFormat = Regex("tt[0-9]{5,12}")
private val episodeLabel = Regex("""(?i)^(?:.*?\bS\d+[\s.\-]*E\d+|(?:Episode|Ep\.?)\s*\d+)\b[\s:.\-–]*""")
private fun String.cleanTitle() = Normalizer.normalize(this, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(punctuation, " ").trim()
private fun String.numberId() = trim().toLongOrNull()?.takeIf { it > 0 }?.toString().orEmpty()

internal data class MatchIdentity(
    val type: String, val title: String, val year: String, val edition: String,
    val imdb: String, val tmdb: String, val tvdb: String,
) {
    fun identifiers() = buildList {
        if (imdb.isNotEmpty()) add("$type:$edition:imdb:$imdb")
        if (tmdb.isNotEmpty()) add("$type:$edition:tmdb:$tmdb")
        if (tvdb.isNotEmpty()) add("$type:$edition:tvdb:$tvdb")
    }
    val fallback: String? get() = if (title.isBlank() || year.isEmpty()) null else "$type:$edition:$year:$title"
    fun conflicts(other: MatchIdentity): Boolean =
        type != other.type || edition != other.edition ||
            (imdb.isNotEmpty() && other.imdb.isNotEmpty() && imdb != other.imdb) ||
            (tmdb.isNotEmpty() && other.tmdb.isNotEmpty() && tmdb != other.tmdb) ||
            (tvdb.isNotEmpty() && other.tvdb.isNotEmpty() && tvdb != other.tvdb)
}

private fun identity(type: String, name: String, year: String, edition: String, imdb: String, tmdb: String, tvdb: String): MatchIdentity {
    val title = name.trim().replace(qualitySuffix, "")
    val cleaned = title.replace(yearSuffix, "").replace(qualitySuffix, "").cleanTitle()
    val date = releaseYear.find(year)?.value ?: yearSuffix.find(title)?.groupValues?.get(1).orEmpty()
    val cut = edition.ifBlank { editionMarker.find(name)?.value.orEmpty() }.cleanTitle()
    return MatchIdentity(type, cleaned, date, cut, imdb.lowercase(Locale.ROOT).takeIf(imdbFormat::matches).orEmpty(),
        tmdb.numberId(), tvdb.numberId())
}

internal fun Channel.matchIdentity() = identity(type, name, year, edition, imdb, tmdb, tvdb)

// Build the smaller Plex index once per import. Walk only identity columns for IPTV,
// never materialising the full provider catalogue, artwork or descriptions in memory.
internal fun LibraryStore.rebuildTitleGroups(db: SQLiteDatabase, changedItem: String? = null, onlyType: String? = null) {
    val plex = sources().firstOrNull { it.type == "plex" } ?: return
    val only = changedItem?.takeIf { item(it)?.sourceId != plex.id }
    val fields = "id,type,name,year,edition,imdb,tmdb,tvdb,groupId,separated"
    val type = when (onlyType) { "movie" -> "type='movie'"; "series" -> "type='series'"; else -> "type IN('movie','series')" }
    val eligible = "$type AND available=1"
    val index = HashMap<String, MutableList<Pair<String, MatchIdentity>>>()
    fun android.database.Cursor.identityAt() = identity(getString(1), getString(2), getString(3), getString(4), getString(5), getString(6), getString(7))
    db.rawQuery("SELECT $fields FROM items WHERE sourceId=? AND $eligible AND separated=0", arrayOf(plex.id)).use { cursor ->
        while (cursor.moveToNext()) {
            val match = cursor.identityAt()
            val entry = cursor.getString(0) to match
            for (key in match.identifiers() + listOfNotNull(match.fallback)) index.getOrPut(key) { mutableListOf() }.add(entry)
        }
    }
    // Do not mutate the table being iterated. Android's cursor can refill its window.
    val updates = mutableListOf<Pair<String, String>>()
    val constraint = if (only == null) "" else " AND id=?"
    db.rawQuery("SELECT $fields FROM items WHERE sourceId<>? AND $eligible$constraint", listOfNotNull(plex.id, only).toTypedArray()).use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getString(0)
            var group = id
            if (cursor.getInt(9) == 0) {
                val match = cursor.identityAt()
                val identifiers = match.identifiers().flatMap { index[it].orEmpty() }.distinctBy { it.first }
                val candidates = identifiers.ifEmpty { match.fallback?.let { index[it] }.orEmpty() }
                candidates.singleOrNull()?.let { (key, possible) ->
                    if (!match.conflicts(possible)) group = key
                }
            }
            if (cursor.getString(8) != group) updates.add(group to id)
        }
    }
    db.compileStatement("UPDATE items SET groupId=? WHERE id=?").use { update ->
        for ((group, id) in updates) {
            update.bindString(1, group); update.bindString(2, id); update.executeUpdateDelete()
        }
    }
}

internal fun LibraryStore.setSeparated(item: Channel, value: Boolean) = transaction { db ->
    require(item.type in listOf("movie", "series"))
    db.update("items", ContentValues().apply { put("separated", if (value) 1 else 0) }, "id=?", arrayOf(item.id))
    rebuildTitleGroups(db, item.id)
}

private fun Channel.inProgress() = position > 0 && (progressDuration == 0L || position < progressDuration * 0.95)

private class PreferredVersion(val plex: String?, val preferPlex: Boolean, val explicitSource: String = "") {
    fun choose(versions: List<Channel>): Channel {
        if (versions.size == 1) return versions.single()
        val ordered = versions.sortedByDescending { (it.sourceId == plex) == preferPlex }
        val latest = versions.maxByOrNull { it.updatedAt }?.takeIf { it.inProgress() }
        val selected = ordered.firstOrNull { it.sourceId == explicitSource } ?: latest ?: ordered.first()
        return selected.copy(copies = ordered)
    }
}
private fun LibraryStore.preference(source: String = "") =
    PreferredVersion(sources().firstOrNull { it.type == "plex" }?.id, preferences.getBoolean("preferPlex", true), source)

internal fun LibraryStore.groupedTitles(keys: String, args: List<String>, limit: Int, source: String = ""): List<Channel> {
    // Deduplicate before limiting. A highly duplicated page still contains the requested number of titles.
    val groups = LinkedHashSet<String>()
    val max = limit.coerceIn(1, 10_000)
    // Android's CursorWindow counts the entire result on the first move. A bounded
    // query avoids sorting a full library for every short Home/Discover shelf.
    val page = max * 2
    var offset = 0
    while (groups.size < max) {
        val count = readableDatabase.rawQuery("$keys LIMIT $page OFFSET $offset", args.toTypedArray()).use { cursor ->
            while (groups.size < max && cursor.moveToNext()) groups.add(cursor.getString(0))
            cursor.count
        }
        if (count < page) break
        offset += count
    }
    if (groups.isEmpty()) return emptyList()
    val choice = preference(source)
    return groups.chunked(800).flatMap { batch ->
        val placeholders = batch.joinToString(",") { "?" }
        val rows = queryItems("""SELECT $decoratedColumns FROM items i LEFT JOIN progress p ON p.itemId=i.id
            WHERE i.available=1 AND i.groupId IN ($placeholders) ORDER BY i.groupId,i.sortOrder,i.id""", batch)
        val grouped = rows.groupBy { it.groupId }
        batch.mapNotNull { key -> grouped[key]?.let(choice::choose) }
    }
}

internal fun LibraryStore.combinedItem(item: Channel): Channel? = groupedTitles(
    "SELECT groupId FROM items WHERE id=? AND available=1", listOf(item.id), 1, item.sourceId
).firstOrNull()

internal fun LibraryStore.combineEpisodes(rows: List<Channel>): List<Channel> {
    if (rows.mapTo(mutableSetOf()) { it.parentId }.size < 2) return rows
    val choice = preference()
    return rows.groupBy { it.season to it.episode }.values.flatMap { episodes ->
        val first = episodes.first()
        if (episodes.size < 2 || first.season <= 0 || first.episode <= 0 || episodes.distinctBy { it.parentId }.size != episodes.size) return@flatMap episodes
        val identities = episodes.map { it.matchIdentity() }
        val titles = episodes.map { it.name.removePrefixLabel() }.filter { it.isNotEmpty() }.distinct()
        val durations = episodes.map { it.duration }.filter { it > 0L }
        val conflicts = identities.any { a -> identities.any { b -> a.conflicts(b) } }
        val differentLength = durations.isNotEmpty() && durations.max() > durations.min() * 1.25
        if (conflicts || titles.size > 1 || differentLength) episodes else listOf(choice.choose(episodes))
    }
}

private fun String.removePrefixLabel() = trim().replaceFirst(episodeLabel, "").cleanTitle()

internal fun Channel.episodeTitle() = name.trim().replaceFirst(episodeLabel, "").ifBlank { name }

private const val matchingSeries = "SELECT id FROM items WHERE available=1 AND groupId=(SELECT groupId FROM items WHERE id=?)"

private fun LibraryStore.episodeVersions(parentId: String, season: Int, episode: Int): List<Channel> =
    combineEpisodes(queryItems("""SELECT $decoratedColumns FROM items i LEFT JOIN progress p ON p.itemId=i.id
        WHERE i.parentId IN ($matchingSeries) AND i.available=1 AND i.type='episode'
          AND i.season=? AND i.episode=? ORDER BY i.sortOrder,i.id""",
        listOf(parentId, season.toString(), episode.toString())))

// Home and the end-of-playback prompt must advance through the same numbered episodes.
internal fun LibraryStore.nextEpisode(after: Channel): Channel? {
    if (after.type != "episode" || after.season <= 0 || after.episode <= 0 || after.parentId.isBlank()) return null
    // Read only episode numbers and completion flags when checking for gaps. Fetch artwork,
    // plots and alternative versions only for the candidate the viewer could play.
    val sql = """SELECT i.season,i.episode,MIN(CASE WHEN p.duration>0 AND p.position>=p.duration*.95 THEN 1 ELSE 0 END)
        FROM items i LEFT JOIN progress p ON p.itemId=i.id
        WHERE i.parentId IN ($matchingSeries) AND i.available=1 AND i.type='episode' AND i.episode>0
          AND i.season>=? AND (i.season>? OR i.episode>?)
        GROUP BY i.season,i.episode ORDER BY i.season,i.episode"""
    val args = arrayOf(after.parentId, after.season.toString(), after.season.toString(), after.episode.toString())
    readableDatabase.rawQuery(sql, args).use { cursor ->
        var previousSeason = after.season
        var previousEpisode = after.episode
        while (cursor.moveToNext()) {
            val season = cursor.getInt(0)
            val number = cursor.getInt(1)
            val consecutive = if (season == previousSeason) number == previousEpisode + 1
                else season == previousSeason + 1 && number == 1
            if (!consecutive) break
            previousSeason = season
            previousEpisode = number
            if (cursor.getInt(2) == 1) continue
            val options = episodeVersions(after.parentId, season, number)
            // When providers disagree about episode identity, stay with the same edition.
            val episode = options.singleOrNull() ?: options.firstOrNull { it.parentId == after.parentId } ?: break
            val latest = episode.versions.maxBy { it.updatedAt }
            if (latest.position == 0L || latest.inProgress()) return episode
        }
    }
    return null
}

// Only check shows watched to the end of the cached run, and only during provider sync.
internal fun LibraryStore.seriesAwaitingEpisodes(sourceId: String): List<Channel> = queryItems("""
    SELECT parent.* FROM items parent WHERE parent.sourceId=? AND parent.available=1 AND parent.type='series'
    AND parent.id IN (
        SELECT show.id FROM progress p
        JOIN items watched ON watched.id=p.itemId
        JOIN items series ON series.id=watched.parentId
        JOIN items show ON show.groupId=series.groupId
        WHERE show.sourceId=? AND show.available=1 AND series.available=1
          AND watched.available=1 AND watched.season>0 AND watched.episode>0
          AND p.duration>0 AND p.position>=p.duration*.95
          AND NOT EXISTS (
              SELECT 1 FROM items other JOIN items later ON later.parentId=other.id
              WHERE other.groupId=series.groupId AND other.available=1 AND later.available=1 AND later.episode>0
                AND (later.season>watched.season OR (later.season=watched.season AND later.episode>watched.episode))
          )
        GROUP BY show.id ORDER BY MAX(p.updatedAt) DESC LIMIT 6
    )
""".trimIndent(), listOf(sourceId, sourceId))

internal fun LibraryStore.continueWatching(): List<Channel> {
    // Narrow the potentially large watched history first. Completed films can
    // suppress an older copy but should never require loading their full metadata.
    val keys = readableDatabase.rawQuery("""
        SELECT i.id, COALESCE(parent.groupId,i.groupId), i.type, p.position, p.duration, parent.name, i.season, i.episode
        FROM progress p JOIN items i ON p.itemId=i.id
        LEFT JOIN items parent ON i.type='episode' AND parent.id=i.parentId
        WHERE i.available=1 AND (i.type='movie' OR parent.available=1)
        ORDER BY p.updatedAt DESC,p.rowid DESC
    """.trimIndent(), null).use { cursor ->
        val seen = mutableSetOf<String>()
        buildList {
            while (cursor.moveToNext()) {
                val position = cursor.getLong(3)
                val duration = cursor.getLong(4)
                val episode = cursor.getString(2) == "episode"
                val completed = duration > 0 && position >= duration * .95
                if (episode && (position <= 0 || completed && (cursor.getInt(6) <= 0 || cursor.getInt(7) <= 0))) continue
                if (!seen.add(cursor.getString(1))) continue
                if (position > 0 && (episode || !completed)) add(cursor.getString(0) to cursor.getString(5).orEmpty())
            }
        }
    }
    val chosen = mutableListOf<Channel>()
    for ((key, title) in keys) {
        val row = item(key)?.takeIf { it.available } ?: continue
        if (row.type == "movie") {
            combinedItem(row)?.let { chosen.add(it) }
        } else {
            val entry = if (row.inProgress()) {
                val match = episodeVersions(row.parentId, row.season, row.episode)
                    .firstOrNull { entry -> entry.versions.any { it.id == row.id } } ?: continue
                row.copy(copies = match.copies)
            } else nextEpisode(row) ?: continue
            chosen.add(entry.copy(seriesTitle = title, updatedAt = row.updatedAt))
        }
        if (chosen.size == 18) break
    }
    return chosen
}

fun LibraryStore.importPlexProgress(itemId: String, position: Long, duration: Long, updatedAt: Long) {
    if (updatedAt <= 0 || position < 0 || duration < 0) return
    writableDatabase.execSQL("""INSERT OR REPLACE INTO progress(itemId,position,duration,updatedAt)
        SELECT i.id,?,?,? FROM items i JOIN sources s ON s.id=i.sourceId WHERE i.id=? AND s.type='plex' AND i.available=1
        AND NOT EXISTS(SELECT 1 FROM progress latest WHERE latest.itemId=i.id AND latest.updatedAt>=?)""",
        arrayOf<Any>(position, duration, updatedAt, itemId, updatedAt))
}
fun LibraryStore.importPlexProgress(batch: List<Channel>) = transaction {
    for (item in batch) importPlexProgress(item.id, item.position, item.progressDuration, item.updatedAt)
}
