package app.tellyho.player

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

enum class OfflineStatus { Queued, Downloading, Paused, Ready, Failed }

data class OfflineItem(
    val id: String, val sourceId: String, val channelKey: String, val epg: String, val channelName: String,
    val title: String, val start: Long, val end: Long, val description: String = "", val archiveOffset: Long = 0,
    val status: OfflineStatus = OfflineStatus.Queued, val bytes: Long = 0, val totalBytes: Long = -1,
    val position: Long = 0, val error: String = "", val artworkPath: String = "",
    val positionUpdatedAt: Long = 0, val estimatedSeconds: Long = 0,
    val mediaId: String = "", val mediaType: String = "live", val plex: Boolean = false, val plexSection: String = "",
) {
    val isVod: Boolean get() = mediaType == "movie" || mediaType == "episode"
    val duration: Long get() = (end - start).coerceAtLeast(0)
    val watched: Boolean get() = status == OfflineStatus.Ready && duration > 0 && position >= duration * .95
}

data class OfflineState(val items: List<OfflineItem> = emptyList(), val wifiOnly: Boolean = true,
                        val freeBytes: Long = 0, val usedBytes: Long = 0, val streaming: Boolean = false,
                        val message: String = "")

fun offlineId(channel: Channel, programme: Programme): String = MessageDigest.getInstance("SHA-256")
    .digest("${channel.sourceId}\u0000${channel.key}\u0000${programme.start}".toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it.toInt() and 255) }

fun canDownloadOffline(channel: Channel, programme: Programme, source: Source?, now: Long = System.currentTimeMillis()): Boolean =
    source != null && source.id == channel.sourceId && source.type == "xtream" && programme.end <= now &&
        programme.duration in 1..86_400_000L && Catchup.available(channel, programme, now)

fun offlineId(item: Channel): String = MessageDigest.getInstance("SHA-256")
    .digest("vod\u0000${item.sourceId}\u0000${item.type}\u0000${item.key}\u0000${item.id}".toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal val supportedFiles = setOf("mp4", "m4v", "mkv", "webm", "ts", "mov")
fun canDownloadOffline(item: Channel, source: Source?): Boolean =
    source != null && source.id == item.sourceId && source.type in listOf("xtream", "plex") &&
        item.available && item.type in listOf("movie", "episode") && item.key.isNotBlank() &&
        item.extension.lowercase() in supportedFiles && item.duration in 0..86_400_000L

internal fun OfflineItem.matchesMedia(media: Channel?): Boolean = media != null && isVod && media.available &&
    media.id == mediaId && media.type == mediaType && media.sourceId == sourceId && media.key == channelKey &&
    media.name.take(255) == title

internal fun LibraryStore.saveOfflineMedia(item: OfflineItem, position: Long, updatedAt: Long): Boolean {
    if (!item.isVod || item.duration <= 0) return false
    val database = writableDatabase
    return database.compileStatement("""INSERT OR REPLACE INTO progress(itemId,position,duration,updatedAt)
        SELECT id,?,?,? FROM items WHERE id=? AND sourceId=? AND type=? AND key=? AND name=? AND available=1
        AND NOT EXISTS(SELECT 1 FROM progress WHERE itemId=items.id AND updatedAt>?)""").use {
        it.bindLong(1, position.coerceIn(0, item.duration)); it.bindLong(2, item.duration); it.bindLong(3, updatedAt)
        it.bindString(4, item.mediaId); it.bindString(5, item.sourceId); it.bindString(6, item.mediaType)
        it.bindString(7, item.channelKey); it.bindString(8, item.title); it.bindLong(9, updatedAt)
        it.executeInsert() != -1L
    }
}

internal data class OfflineRecord(val item: OfflineItem, val urlCipher: String, val etag: String, val lastModified: String, val posterCipher: String = "")

// A download can outlive its provider. Never apply its position to a different show at the same time.
internal fun LibraryStore.saveOfflineArchive(item: OfflineItem, position: Long, updatedAt: Long): Boolean {
    val match = readableDatabase.rawQuery("""
        SELECT i.id, COALESCE(NULLIF(a.poster,''), p.poster, '')
        FROM items i
        LEFT JOIN archive_progress a ON a.channelId=i.id AND a.start=?
        LEFT JOIN programmes p ON p.sourceId=i.sourceId AND p.epg=i.epg AND p.start=?
        WHERE i.sourceId=? AND i.type='live' AND i.key=? AND i.epg=?
            AND (a.title IS NULL OR (a.title=? AND a.epg=i.epg AND a.updatedAt<=?))
            AND (p.title IS NULL OR p.title=?)
    """.trimIndent(), arrayOf(item.start.toString(), item.start.toString(), item.sourceId, item.channelKey, item.epg,
        item.title, updatedAt.toString(), item.title)).use {
        if (!it.moveToFirst()) return false
        it.getString(0) to it.getString(1)
    }
    val channel = Channel(match.first, item.sourceId, item.channelKey, name = item.channelName, epg = item.epg)
    val programme = Programme(item.sourceId, item.epg, item.title, item.start, item.end, poster = match.second)
    saveArchive(channel, programme, position, updatedAt)
    return true
}

internal class OfflineStore(context: Context, private val secrets: Secrets, name: String? = "offline.db") : SQLiteOpenHelper(context, name, null, 4) {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE downloads(id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,channelKey TEXT NOT NULL,epg TEXT NOT NULL,channelName TEXT NOT NULL,title TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,description TEXT NOT NULL,archiveOffset INTEGER NOT NULL,status TEXT NOT NULL,bytes INTEGER NOT NULL,totalBytes INTEGER NOT NULL,position INTEGER NOT NULL,error TEXT NOT NULL,urlCipher TEXT NOT NULL,etag TEXT NOT NULL,lastModified TEXT NOT NULL,queuedAt INTEGER NOT NULL,posterCipher TEXT NOT NULL DEFAULT '',positionUpdatedAt INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX offline_queue ON downloads(status,queuedAt)")
        addMediaColumns(db)
    }
    private fun addMediaColumns(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE downloads ADD COLUMN mediaId TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE downloads ADD COLUMN mediaType TEXT NOT NULL DEFAULT 'live'")
        db.execSQL("ALTER TABLE downloads ADD COLUMN plex INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE downloads ADD COLUMN plexSection TEXT NOT NULL DEFAULT ''")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE downloads ADD COLUMN posterCipher TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 3) db.execSQL("ALTER TABLE downloads ADD COLUMN positionUpdatedAt INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 4) addMediaColumns(db)
    }

    fun hasPlex(): Boolean = readableDatabase.rawQuery("SELECT 1 FROM downloads WHERE plex=1 LIMIT 1", null).use { it.moveToFirst() }
    fun all(): List<OfflineItem> = readableDatabase.rawQuery("""
        SELECT * FROM downloads
        ORDER BY CASE status WHEN 'Downloading' THEN 0 WHEN 'Queued' THEN 1 ELSE 2 END,
            CASE WHEN status='Queued' THEN queuedAt END, queuedAt DESC,id
    """.trimIndent(), null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.item()) }
    }
    fun record(id: String): OfflineRecord? = readableDatabase.rawQuery("SELECT * FROM downloads WHERE id=?", arrayOf(id)).use { cursor ->
        if (!cursor.moveToFirst()) null else OfflineRecord(cursor.item(), cursor.text("urlCipher"), cursor.text("etag"), cursor.text("lastModified"), cursor.text("posterCipher"))
    }
    fun nextQueued(): OfflineRecord? = readableDatabase.rawQuery("SELECT * FROM downloads WHERE status=? ORDER BY queuedAt,id LIMIT 1", arrayOf(OfflineStatus.Queued.name)).use { cursor ->
        if (!cursor.moveToFirst()) null else OfflineRecord(cursor.item(), cursor.text("urlCipher"), cursor.text("etag"), cursor.text("lastModified"), cursor.text("posterCipher"))
    }
    fun prioritise(id: String) {
        writableDatabase.execSQL("""
            UPDATE downloads SET queuedAt=(SELECT MIN(queuedAt)-1 FROM downloads WHERE status='Queued')
            WHERE id=? AND status='Queued'
        """.trimIndent(), arrayOf(id))
    }
    fun save(item: OfflineItem, url: String, now: Long = System.currentTimeMillis(), posterUrl: String = ""): OfflineItem {
        require(item.id.matches(Regex("[a-f0-9]{64}")))
        val poster = posterUrl.trim().takeIf { it.length <= 2048 && runCatching { httpUrl(it) }.isSuccess }.orEmpty()
        val values = ContentValues().apply {
            put("id", item.id); put("sourceId", item.sourceId); put("channelKey", item.channelKey); put("epg", item.epg)
            put("channelName", item.channelName.take(255)); put("title", item.title.take(255)); put("start", item.start); put("end", item.end)
            put("description", item.description.take(8192)); put("archiveOffset", item.archiveOffset); put("status", item.status.name)
            put("bytes", item.bytes); put("totalBytes", item.totalBytes); put("position", item.position); put("error", item.error)
            put("urlCipher", if (url.isEmpty()) "" else secrets.encrypt(url)); put("etag", ""); put("lastModified", ""); put("queuedAt", now)
            put("posterCipher", if (poster.isBlank()) "" else secrets.encrypt(poster))
            put("positionUpdatedAt", item.positionUpdatedAt)
            put("mediaId", item.mediaId); put("mediaType", item.mediaType); put("plex", if (item.plex) 1 else 0); put("plexSection", item.plexSection)
        }
        writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        return record(item.id)!!.item
    }
    fun url(record: OfflineRecord): String = secrets.decrypt(record.urlCipher)
    fun poster(record: OfflineRecord): String = if (record.posterCipher.isBlank()) "" else secrets.decrypt(record.posterCipher)
    fun artworkSaved(id: String) {
        writableDatabase.update("downloads", ContentValues().apply { put("posterCipher", "") }, "id=?", arrayOf(id))
    }
    fun updateUrl(id: String, url: String) {
        writableDatabase.update("downloads", ContentValues().apply { put("urlCipher", secrets.encrypt(url)) }, "id=?", arrayOf(id))
    }
    fun authorizeSection(id: String, section: String) {
        writableDatabase.update("downloads", ContentValues().apply { put("plexSection", section) }, "id=? AND plex=1", arrayOf(id))
    }
    fun complete(id: String, bytes: Long, mediaDuration: Long? = null) {
        writableDatabase.update("downloads", ContentValues().apply {
            if (mediaDuration != null) {
                require(mediaDuration in 1..86_400_000L)
                put("end", mediaDuration)
            }
            put("status", OfflineStatus.Ready.name); put("bytes", bytes); put("totalBytes", bytes); put("error", "")
            put("urlCipher", ""); put("etag", ""); put("lastModified", "")
        }, "id=?", arrayOf(id))
    }
    fun status(id: String, status: OfflineStatus, error: String = "", expected: OfflineStatus? = null) {
        writableDatabase.update("downloads", ContentValues().apply { put("status", status.name); put("error", error.take(512)) },
            if (expected == null) "id=?" else "id=? AND status=?", if (expected == null) arrayOf(id) else arrayOf(id, expected.name))
    }
    fun checkpoint(id: String, bytes: Long, totalBytes: Long, etag: String, lastModified: String) {
        writableDatabase.update("downloads", ContentValues().apply {
            put("bytes", bytes.coerceAtLeast(0)); put("totalBytes", totalBytes); put("etag", etag.take(2048)); put("lastModified", lastModified.take(256))
        }, "id=?", arrayOf(id))
    }
    fun progress(id: String, position: Long, updatedAt: Long = System.currentTimeMillis()) {
        val item = record(id)?.item ?: return
        writableDatabase.update("downloads", ContentValues().apply {
            put("position", position.coerceIn(0, if (item.isVod && item.duration == 0L) 86_400_000L else item.duration))
            put("positionUpdatedAt", updatedAt)
        }, "id=? AND positionUpdatedAt<=?", arrayOf(id, updatedAt.toString()))
    }
    fun remove(id: String) { writableDatabase.delete("downloads", "id=?", arrayOf(id)) }
    fun recoverInterrupted() {
        writableDatabase.update("downloads", ContentValues().apply { put("status", OfflineStatus.Paused.name); put("error", "Download interrupted. Tap Resume to continue.") },
            "status=?", arrayOf(OfflineStatus.Downloading.name))
    }
    private fun Cursor.text(name: String): String = getString(getColumnIndexOrThrow(name)).orEmpty()
    private fun Cursor.number(name: String): Long = getLong(getColumnIndexOrThrow(name))
    private fun Cursor.item(): OfflineItem = OfflineItem(text("id"), text("sourceId"), text("channelKey"), text("epg"), text("channelName"),
        text("title"), number("start"), number("end"), text("description"), number("archiveOffset"),
        runCatching { OfflineStatus.valueOf(text("status")) }.getOrDefault(OfflineStatus.Failed), number("bytes"), number("totalBytes"), number("position"), text("error"),
        positionUpdatedAt = number("positionUpdatedAt"), mediaId = text("mediaId"), mediaType = text("mediaType"), plex = number("plex") == 1L, plexSection = text("plexSection"))
}
