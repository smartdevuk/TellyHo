package app.tellyho.player

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.LruCache
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun createRatingsIndex(db: SQLiteDatabase) {
    db.execSQL("CREATE INDEX IF NOT EXISTS rated_titles ON items(imdb,type) WHERE imdbRating>0")
}

internal const val resolvedRating = """
    CASE WHEN i.imdbRating>0 OR i.imdb='' OR i.type NOT IN ('movie','series') THEN 0
    ELSE COALESCE((SELECT score FROM title_ratings r WHERE r.imdb=i.imdb),
        (SELECT r.imdbRating FROM items r WHERE r.imdbRating>0 AND r.available=1
            AND r.imdb=i.imdb AND r.type=i.type AND r.name=i.name COLLATE NOCASE
            AND (r.year=i.year OR r.year='' OR i.year='') LIMIT 1),0) END"""

internal const val posterScore = "CASE WHEN i.imdbRating>0 THEN i.imdbRating ELSE $resolvedRating END"

// Filter titles first, then read scores from every available edition of those titles just as the
// poster does. Explicit scores outrank locally matched scores, with the preferred edition first.
internal fun LibraryStore.topRatedTitles(conditions: String, args: List<String>, limit: Int, source: String, plex: String): List<Channel> {
    val priority = if (preferences.getBoolean("preferPlex", true)) "DESC" else "ASC"
    val keys = """
        SELECT matched.groupId FROM (
            SELECT i.groupId, MIN(i.name COLLATE NOCASE) AS title FROM items i WHERE $conditions GROUP BY i.groupId
        ) matched
        ORDER BY (
            SELECT $posterScore AS rating FROM items i
            WHERE i.groupId=matched.groupId AND i.available=1 AND (i.imdbRating>0 OR i.imdb!='') AND rating>0
            ORDER BY (i.imdbRating>0) DESC,(i.sourceId=?) $priority,i.sortOrder,i.id LIMIT 1
        ) DESC,matched.title COLLATE NOCASE,matched.groupId
    """
    return groupedTitles(keys, args + plex, limit, source)
}

// A lightweight list refresh often omits the fields returned by the individual metadata endpoint.
// Do not carry a previous score to a new title when a provider reuses a catalogue key.
internal fun SQLiteDatabase.keepStagedRatings(selection: String, arguments: Array<String>) {
    execSQL("""
        UPDATE item_staging SET
            imdb=CASE WHEN imdb='' THEN (SELECT imdb FROM items WHERE id=item_staging.id) ELSE imdb END,
            imdbRating=CASE WHEN imdbRating=0 THEN (SELECT imdbRating FROM items WHERE id=item_staging.id) ELSE imdbRating END
        WHERE $selection AND type IN ('movie','series') AND (imdb='' OR imdbRating=0)
        AND EXISTS (SELECT 1 FROM items old WHERE old.id=item_staging.id
            AND old.sourceId=item_staging.sourceId AND old.key=item_staging.key AND old.type=item_staging.type
            AND old.name=item_staging.name COLLATE NOCASE
            AND (old.year='' OR item_staging.year='' OR old.year=item_staging.year)
            AND (old.imdb='' OR item_staging.imdb='' OR old.imdb=item_staging.imdb)
            AND (old.tmdb='' OR item_staging.tmdb='' OR old.tmdb=item_staging.tmdb)
            AND (old.tvdb='' OR item_staging.tvdb='' OR old.tvdb=item_staging.tvdb)
            AND ((item_staging.imdb='' AND old.imdb!='') OR (item_staging.imdbRating=0 AND old.imdbRating>0)))
    """, arguments)
}

internal fun Channel.sameRatingTitle(other: Channel): Boolean =
    id == other.id && type == other.type && sourceId == other.sourceId && key == other.key &&
        name.equals(other.name, ignoreCase = true) && (year.isEmpty() || other.year.isEmpty() || year == other.year) &&
        !matchIdentity().conflicts(other.matchIdentity())

private fun Channel.withScoreFrom(other: Channel): Channel =
    copy(imdb = other.imdb, imdbRating = other.imdbRating, localRating = other.localRating)

internal fun LibraryStore.savePosterRating(expected: Channel, metadata: Channel): Channel? {
    if (!expected.sameRatingTitle(metadata)) return null
    var saved: Channel? = null
    transaction { db ->
        val current = item(expected.id) ?: return@transaction
        if (!current.available || !expected.sameRatingTitle(current) || !current.sameRatingTitle(metadata)) return@transaction
        val fields = ContentValues()
        if (current.imdb.isEmpty() && metadata.imdb.isNotEmpty()) fields.put("imdb", metadata.imdb)
        if (current.imdbRating == 0 && metadata.imdbRating in 10..100) fields.put("imdbRating", metadata.imdbRating)
        if (fields.size() > 0) db.update("items", fields, "id=?", arrayOf(expected.id))
        saved = item(expected.id)
    }
    return saved
}

internal fun Channel.imdbLabel(): String? {
    val score = versions.firstOrNull { it.imdbRating in 10..100 }?.imdbRating
        ?: versions.firstOrNull { it.localRating in 10..100 }?.localRating ?: return null
    return "IMDb ${score / 10}.${score % 10}"
}

internal class TitleRatings(private val repository: LibraryRepository) {
    val updating = MutableStateFlow(false)
    val status = MutableStateFlow("")
    private val posters = Mutex()
    private val checked = LruCache<String, Long>(1500)
    private val paused = LruCache<String, Long>(32)
    private var nextRequest = 0L

    // Each waiting caller belongs to a visible poster. Scrolling away cancels its place in the queue.
    suspend fun poster(item: Channel): Channel = withContext(Dispatchers.IO) {
        if (item.type !in listOf("movie", "series") || item.imdbLabel() != null) return@withContext item
        val store = repository.store
        val versions = item.versions
        fun rated(found: Channel): Channel {
            val primary = if (item.id == found.id) item.withScoreFrom(found) else item
            return if (item.copies.isEmpty()) primary else primary.copy(copies = versions.map {
                if (it.id == found.id) it.withScoreFrom(found) else it
            })
        }
        // A second shelf or another edition may have found a score since the screen loaded.
        for (version in versions) {
            val saved = store.item(version.id) ?: continue
            if (saved.available && version.sameRatingTitle(saved) && saved.imdbLabel() != null) return@withContext rated(saved)
        }
        for (version in versions.distinctBy { it.sourceId }.take(2)) {
            val found = posters.withLock { lookup(version) } ?: continue
            if (found.imdbLabel() != null) return@withContext rated(found)
        }
        item
    }

    private suspend fun lookup(version: Channel): Channel? {
        val store = repository.store
        val source = store.source(version.sourceId) ?: return null
        if (source.status != "ready" || source.type !in listOf("xtream", "plex")) return null
        val now = SystemClock.elapsedRealtime()
        val item = store.item(version.id)?.takeIf { it.available && it.sameRatingTitle(version) } ?: return null
        if (item.imdbLabel() != null) return item
        if ((paused.get(source.id) ?: 0L) > now || (checked.get(item.id) ?: 0L) > now) return null
        delay(nextRequest - now)
        val task = currentCoroutineContext()
        task.ensureActive()
        nextRequest = SystemClock.elapsedRealtime() + 600
        return try {
            val fresh = if (source.type == "plex") repository.plex.posterInfo(item) else {
                val connection = store.connection(source.id)
                ProviderClient(repository.cache, connection.userAgent) { task.ensureActive() }.posterInfo(item, connection)
            }
            task.ensureActive()
            val result = store.savePosterRating(item, fresh)
            checked.put(item.id, SystemClock.elapsedRealtime() + 6 * 3_600_000L)
            result
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            val retry = (error as? ProviderRequestException)?.retryAfterMillis ?: 0L
            paused.put(source.id, SystemClock.elapsedRealtime() + maxOf(retry, 120_000L))
            null
        }
    }

    // Only the explicit settings action fetches IMDb's dataset. No library information leaves the device.
    suspend fun update() {
        if (!updating.compareAndSet(false, true)) return
        status.value = ""
        try {
            withContext(Dispatchers.IO) {
                val wanted = repository.store.readableDatabase.rawQuery("""
                    SELECT DISTINCT imdb FROM items WHERE available=1 AND type IN ('movie','series')
                    AND imdb!='' AND imdbRating=0
                """, null).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                if (wanted.isEmpty()) {
                    status.value = "No missing scores with IMDb IDs. Refresh your providers to check for new IDs."
                    return@withContext
                }
                val connection = URL("https://datasets.imdbws.com/title.ratings.tsv.gz").openConnection() as HttpURLConnection
                val task = currentCoroutineContext()
                val matches = try {
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 24_000
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    if (connection.responseCode != 200 || connection.contentLengthLong > 48L * 1024 * 1024) throw IOException()
                    connection.inputStream.use { readTitleRatings(it, wanted) { task.ensureActive() } }
                } finally { connection.disconnect() }
                task.ensureActive()
                if (matches.isNotEmpty()) {
                    repository.store.saveTitleRatings(matches)
                    repository.changed()
                }
                status.value = if (matches.isEmpty()) "No additional scores found." else "Updated ${matches.size} IMDb scores."
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            status.value = "Couldn’t refresh IMDb scores. Saved ratings are still available."
        } finally {
            updating.value = false
        }
    }
}

internal fun LibraryStore.saveTitleRatings(matches: Map<String, Int>) = transaction { db ->
    db.compileStatement("INSERT OR REPLACE INTO title_ratings(imdb,score) VALUES(?,?)").use { statement ->
        for ((id, score) in matches) {
            statement.bindString(1, id)
            statement.bindLong(2, score.toLong())
            statement.executeInsert()
        }
    }
    db.execSQL("DELETE FROM title_ratings WHERE imdb NOT IN (SELECT imdb FROM items WHERE imdb!='' AND available=1)")
}

internal fun readTitleRatings(input: InputStream, wanted: Set<String>, checkActive: () -> Unit = {}): Map<String, Int> {
    val results = mutableMapOf<String, Int>()
    GZIPInputStream(input, 65536).reader().buffered(65536).use { reader ->
        require(reader.readLine() == "tconst\taverageRating\tnumVotes")
        var count = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (++count % 4096 == 0) checkActive()
            require(count <= 6_000_000 && line.length <= 128)
            val id = line.substringBefore('\t')
            if (id !in wanted) continue
            val score = line.substringAfter('\t').substringBefore('\t').toDoubleOrNull() ?: continue
            if (score in 1.0..10.0) results[id] = kotlin.math.round(score * 10).toInt()
        }
    }
    return results
}
