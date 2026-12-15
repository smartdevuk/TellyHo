package app.tellyho.player

import android.content.ContentValues
import java.time.Instant
import java.time.ZoneId

fun LibraryStore.myList(limit: Int = 10_000): List<Channel> = groupedTitles(
    """SELECT i.groupId FROM saved_titles s JOIN items i ON i.id=s.itemId
        WHERE i.available=1 ORDER BY s.added DESC,s.rowid DESC""", emptyList(), limit)

fun LibraryStore.savedIds(): Set<String> = readableDatabase.rawQuery("""
    SELECT i.id FROM items i WHERE i.available=1 AND i.groupId IN (
        SELECT item.groupId FROM saved_titles s JOIN items item ON item.id=s.itemId
    )
""".trimIndent(), null).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

fun LibraryStore.toggleSaved(item: Channel): Boolean {
    var saved = false
    transaction { db ->
        require(item.type == "movie" || item.type == "series")
        val current = this.item(item.id)?.takeIf { it.available } ?: return@transaction
        val removed = db.delete("saved_titles", "itemId IN (SELECT id FROM items WHERE groupId=?)", arrayOf(current.groupId))
        if (removed == 0) {
            db.execSQL("INSERT INTO saved_titles(itemId,added) SELECT id,? FROM items WHERE groupId=? AND available=1",
                arrayOf<Any>(System.currentTimeMillis(), current.groupId))
            saved = true
        }
    }
    return saved
}

fun LibraryStore.collections(includeChannels: Boolean = true): List<ChannelCollection> =
    readableDatabase.rawQuery("SELECT id,name FROM collections ORDER BY rowid", null).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val members = if (includeChannels) library("live", collection = id, limit = 10_000) else emptyList()
                add(ChannelCollection(id, cursor.getString(1), members))
            }
        }
    }

fun LibraryStore.saveCollection(name: String, channels: List<Channel>, id: String = "") = transaction { db ->
    val label = name.trim()
    require(label.length in 1..64 && channels.size <= 10_000 && channels.all { it.available && it.type == "live" })
    val key = id.ifEmpty { newId() }
    val values = ContentValues().apply { put("name", label) }
    if (id.isEmpty()) {
        values.put("id", key)
        db.insertOrThrow("collections", null, values)
    } else {
        require(db.update("collections", values, "id=?", arrayOf(id)) == 1)
        db.delete("collection_members", "collectionId=?", arrayOf(id))
    }
    db.compileStatement("INSERT INTO collection_members(collectionId,itemId,position) VALUES(?,?,?)").use { insert ->
        insert.bindString(1, key)
        channels.distinctBy { it.id }.forEachIndexed { index, channel ->
            insert.bindString(2, channel.id); insert.bindLong(3, index.toLong()); insert.executeInsert()
        }
    }
}

fun LibraryStore.deleteCollection(id: String) { writableDatabase.delete("collections", "id=?", arrayOf(id)) }

fun LibraryStore.channelAlternatives(channel: Channel): List<Channel> {
    if (channel.type != "live") return emptyList()
    val target = LiveStation.from(channel.name, channel.epg)
    if (target.name.isBlank()) return emptyList()
    val ids = readableDatabase.rawQuery("""
        SELECT id,name,epg FROM items WHERE sourceId=? AND type='live' AND available=1 AND id<>? AND name LIKE ?
        ORDER BY CASE WHEN epg=? THEN 0 ELSE 1 END,sortOrder
    """.trimIndent(), arrayOf(channel.sourceId, channel.id, target.namePattern, channel.epg)).use { cursor ->
        buildList {
            while (size < 64 && cursor.moveToNext()) {
                if (LiveStation.from(cursor.getString(1), cursor.getString(2)) == target) add(cursor.getString(0))
            }
        }
    }
    if (ids.isEmpty()) return emptyList()
    val preference = mapOf("hd" to 4, "fhd" to 3, "sd" to 2, "uhd" to 1)
    return queryItems("SELECT * FROM items WHERE sourceId=? AND available=1 AND id IN (${ids.joinToString(",") { "?" }})",
        listOf(channel.sourceId) + ids)
        .filter { sameStation(channel, it) }
        .sortedWith(compareByDescending<Channel> { channel.epg.isNotBlank() && it.epg.equals(channel.epg, true) }
            .thenByDescending { it.catchupDays > 0 }
            .thenByDescending { preference[ChannelMatcher.quality(it.name)] ?: 0 }
            .thenBy { it.order }.thenBy { it.id })
}

fun LibraryStore.followed(): Set<String> = readableDatabase.rawQuery("SELECT title FROM follows ORDER BY title", null)
    .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

fun LibraryStore.toggleFollow(title: String, reminders: ProgrammeReminders): Boolean {
    require(title.isNotBlank())
    val name = title.trim()
    val active = synchronized(reminders) {
        val removed = writableDatabase.delete("follows", "title=?", arrayOf(name))
        if (removed == 0) {
            writableDatabase.execSQL("INSERT INTO follows(title) VALUES(?)", arrayOf(name))
            true
        } else {
            val scheduled = readableDatabase.rawQuery("""
                SELECT reminderId FROM follow_alarms f JOIN reminders r ON r.id=f.reminderId
                WHERE f.title=? AND r.delivered=0 AND r.dismissed=0
            """.trimIndent(), arrayOf(name)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            scheduled.forEach(reminders::dismiss)
            writableDatabase.delete("follow_alarms", "title=?", arrayOf(name))
            false
        }
    }
    if (active) scheduleFollows(reminders)
    return active
}

// Follow exact titles, deduplicating simulcasts and respecting dismissed and manually booked reminders.
fun LibraryStore.scheduleFollows(reminders: ProgrammeReminders, now: Long = System.currentTimeMillis()) = synchronized(reminders) {
    if (followed().isEmpty()) return@synchronized
    val known = readableDatabase.rawQuery("SELECT title,start FROM reminders WHERE end>?", arrayOf(now.toString()))
        .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0).lowercase() to cursor.getLong(1)) } }
    val upcoming = programmeSearch("", "follow-future", now).distinctBy { it.first.title.lowercase() to it.first.start }
    for ((show, channel) in upcoming) {
        if ((show.title.lowercase() to show.start) in known || show.start <= now) continue
        val entry = saveReminder(channel, show, now)
        writableDatabase.execSQL("INSERT OR REPLACE INTO follow_alarms(reminderId,title) VALUES(?,?)", arrayOf(entry.id, entry.title))
        reminders.schedule(entry, now)
    }
}

internal data class Highlights(
    val tonight: List<Pair<Programme, Channel>> = emptyList(),
    val soon: List<Pair<Programme, Channel>> = emptyList(),
    val catchup: List<Pair<Programme, Channel>> = emptyList(),
    val expiring: List<Pair<Programme, Channel>> = emptyList(),
)

internal fun LibraryStore.highlights(now: Long = System.currentTimeMillis()): Highlights {
    val preferred = (favourites().mapNotNull { it.channel } + recent()).distinctBy { it.id }
    val stations = (preferred + library("live", limit = 64)).filter { it.epg.isNotEmpty() }
        .distinctBy { it.sourceId to it.epg }.take(64)
    val local = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
    val evening = local.toLocalDate().atTime(18, 0).atZone(local.zone).toInstant().toEpochMilli()
    val midnight = local.toLocalDate().plusDays(1).atStartOfDay(local.zone).toInstant().toEpochMilli()
    val programmes = guide(stations, now - 86_400_000L, maxOf(midnight, now + 5_400_000L))
    val entries = stations.flatMap { channel ->
        programmes["${channel.sourceId}:${channel.epg}"].orEmpty().map { it to channel }
    }
    fun top(matches: List<Pair<Programme, Channel>>) = matches.distinctBy { it.first.title.lowercase() }.take(18)
    val tonight = top(entries.filter { it.first.start >= evening && it.first.start < midnight && it.first.end > now }.sortedBy { it.first.start })
    val soon = top(entries.filter { it.first.start in (now + 1)..(now + 5_400_000L) }.sortedBy { it.first.start })
    val replay = top(entries.filter { (show, channel) -> show.end <= now && Catchup.available(channel, show, now) }.sortedByDescending { it.first.end })
    val ending = stations.filter { it.catchupDays > 0 }.groupBy { it.catchupDays.coerceAtMost(30) }
        .flatMap { (days, channels) ->
            val start = now - days * 86_400_000L
            val window = guide(channels, start, start + 86_400_000L)
            channels.flatMap { channel ->
                window["${channel.sourceId}:${channel.epg}"].orEmpty()
                    .filter { it.start >= start && it.end <= now && it.end > it.start }
                    .map { it to channel }
            }
        }.sortedBy { (show, channel) -> show.start + channel.catchupDays.coerceAtMost(30) * 86_400_000L }
    return Highlights(tonight, soon, replay, top(ending))
}

internal fun LibraryStore.namedChannels(term: String, limit: Int): List<Channel> {
    if (term.isBlank()) return library("live", limit = limit)
    val encoded = term.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    return queryItems("""SELECT $decoratedColumns FROM items i LEFT JOIN progress p ON p.itemId=i.id
        WHERE i.type='live' AND i.available=1 AND i.name LIKE ? ESCAPE '\'
        ORDER BY i.sortOrder,i.id LIMIT ${limit.coerceIn(1, 1000)}""", listOf("%$encoded%"))
}

internal fun LibraryStore.suggestions(): List<Channel> {
    val affinity = readableDatabase.rawQuery("""
        SELECT CASE WHEN i.type='episode' THEN parent.genres ELSE i.genres END
        FROM progress p JOIN items i ON p.itemId=i.id LEFT JOIN items parent ON i.parentId=parent.id
        WHERE i.available=1 AND p.position>0 AND (i.type='movie' OR parent.available=1)
        ORDER BY p.updatedAt DESC LIMIT 30
    """.trimIndent(), null).use { cursor ->
        buildList {
            while (cursor.moveToNext()) addAll(cursor.getString(0).orEmpty().split('|').filter(String::isNotBlank))
        }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3).map { it.key }
    }
    if (affinity.isEmpty()) return emptyList()
    val terms = affinity.joinToString(" OR ") { "instr('|' || i.genres || '|', ?) > 0" }
    return groupedTitles("""
        SELECT i.groupId FROM items i WHERE i.type IN('movie','series') AND i.available=1 AND ($terms)
        AND i.groupId NOT IN (
            SELECT COALESCE(parent.groupId,watched.groupId) FROM progress p JOIN items watched ON p.itemId=watched.id
            LEFT JOIN items parent ON watched.parentId=parent.id WHERE watched.available=1 AND p.position>0
        ) ORDER BY i.added DESC, i.name COLLATE NOCASE
    """.trimIndent(), affinity.map { "|$it|" }, 18)
}
