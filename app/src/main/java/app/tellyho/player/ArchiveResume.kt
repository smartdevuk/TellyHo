package app.tellyho.player

import android.database.sqlite.SQLiteDatabase

data class ArchiveResume(val channel: Channel, val programme: Programme, val position: Long, val updatedAt: Long = 0L)

internal fun createCatchupProgress(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS archive_progress (
        channelId TEXT NOT NULL REFERENCES items(id) ON DELETE CASCADE,
        epg TEXT NOT NULL, start INTEGER NOT NULL, end INTEGER NOT NULL, title TEXT NOT NULL, poster TEXT NOT NULL,
        position INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(channelId,start))""")
}

internal fun LibraryStore.saveArchive(channel: Channel, programme: Programme, position: Long, now: Long = System.currentTimeMillis()) {
    if (channel.sourceId != programme.sourceId || channel.epg != programme.epg || channel.type != "live") return
    // Keep a completed entry until the replay expires so earlier saves cannot restore an old position.
    writableDatabase.execSQL("""INSERT OR REPLACE INTO archive_progress(channelId,epg,start,end,title,poster,position,updatedAt)
        SELECT ?,?,?,?,?,?,?,? WHERE EXISTS (SELECT 1 FROM items WHERE id=? AND epg=? AND sourceId=?)
        AND NOT EXISTS (SELECT 1 FROM archive_progress WHERE channelId=? AND start=? AND updatedAt>?)""",
        arrayOf<Any>(channel.id, programme.epg, programme.start, programme.end, programme.title, programme.poster,
            position.coerceIn(0, programme.duration), now, channel.id, channel.epg, channel.sourceId, channel.id, programme.start, now))
    writableDatabase.delete("archive_progress", "end<?", arrayOf((now - 30L * 86_400_000).toString()))
}

internal fun LibraryStore.archivePosition(channelId: String, programme: Programme, includeCompleted: Boolean = false): Long = readableDatabase.rawQuery(
    "SELECT position FROM archive_progress WHERE channelId=? AND epg=? AND start=? AND title=?",
    arrayOf(channelId, programme.epg, programme.start.toString(), programme.title)).use {
    if (it.moveToFirst()) it.getLong(0).takeIf { p -> includeCompleted || p < programme.duration * .95 } ?: 0L else 0L
}

internal fun LibraryStore.archiveResumes(now: Long = System.currentTimeMillis()): List<ArchiveResume> {
    val sql = """SELECT a.channelId,a.epg,a.title,a.start,a.end,a.poster,a.position,a.updatedAt
        FROM archive_progress a JOIN items i ON i.id=a.channelId AND i.epg=a.epg
        WHERE i.available=1 AND a.position>0 AND a.position<(a.end-a.start)*.95
        AND a.start>=? - MIN(i.catchupDays,30)*86400000 ORDER BY a.updatedAt DESC LIMIT 18"""
    return readableDatabase.rawQuery(sql, arrayOf(now.toString())).use { c ->
        buildList {
            while (c.moveToNext()) {
                val channel = item(c.getString(0)) ?: continue
                val programme = Programme(channel.sourceId, c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), poster = c.getString(5))
                if (Catchup.available(channel, programme, now)) add(ArchiveResume(channel, programme, c.getLong(6), c.getLong(7)))
            }
        }
    }
}

internal data class ResumeEntry(
    val id: String, val title: String, val caption: String, val image: String, val position: Long,
    val duration: Long, val updatedAt: Long, val item: Channel? = null, val archive: ArchiveResume? = null,
    val offline: OfflineItem? = null,
) {
    val nextEpisode: Boolean get() = item?.type == "episode" && position == 0L
}

// Older paused downloads are still playable from Offline. On Home, only the most recent
// episode for the series should appear, even when its newer progress came from Plex.
internal fun LibraryStore.supersededEpisodeDownloads(downloads: List<OfflineItem>): Set<String> = buildSet {
    for (copy in downloads) {
        if (copy.mediaType != "episode" || copy.status != OfflineStatus.Ready || copy.position <= 0 || copy.watched) continue
        val newer = readableDatabase.rawQuery("""
            SELECT 1 FROM items old JOIN items series ON series.id=old.parentId
            JOIN items other ON other.groupId=series.groupId
            JOIN items episode ON episode.parentId=other.id
            JOIN progress p ON p.itemId=episode.id
            WHERE old.id=? AND old.sourceId=? AND old.key=? AND old.name=? AND old.type='episode'
              AND old.available=1 AND series.available=1 AND other.available=1 AND episode.available=1
              AND episode.season>0 AND episode.episode>0 AND p.position>0 AND p.updatedAt>?
            LIMIT 1
        """, arrayOf(copy.mediaId, copy.sourceId, copy.channelKey, copy.title, copy.positionUpdatedAt.toString())).use { it.moveToFirst() }
        if (newer) add(copy.id)
    }
}

internal fun resumeEntries(state: LibraryState, downloads: List<OfflineItem>): List<ResumeEntry> {
    val copies = downloads.filter { it.status == OfflineStatus.Ready }.associateBy { it.id }.toMutableMap()
    val entries = mutableListOf<ResumeEntry>()
    val savedMedia = copies.values.filter { it.isVod }.associateBy { it.mediaId }
    fun local(copy: OfflineItem, position: Long = copy.position, updated: Long = copy.positionUpdatedAt) {
        if (position > 0 && position < copy.duration * .95)
            entries.add(ResumeEntry("saved:" + copy.id, copy.title, "Offline", copy.artworkPath,
                position, copy.duration, updated, offline = copy))
    }
    for (item in state.unfinished) {
        val downloaded = item.versions.mapNotNull { version ->
            savedMedia[version.id]?.takeIf { it.matchesMedia(version) }
        }
        downloaded.forEach { copies.remove(it.id) }
        val exact = downloaded.firstOrNull { it.mediaId == item.id }
        val latest = downloaded.maxByOrNull { it.positionUpdatedAt }
        if (item.type == "episode") {
            // An unstarted recommendation can play any verified, ready version offline.
            // A resume must use the same cut so that its timestamp stays meaningful.
            val ready = when {
                latest != null && latest.positionUpdatedAt > item.updatedAt -> latest
                exact != null -> exact
                item.position == 0L -> downloaded.firstOrNull { !it.watched }
                else -> null
            }
            val newer = ready?.takeIf { it.positionUpdatedAt > item.updatedAt }
            val position = newer?.position ?: item.position
            if (newer?.watched == true) continue
            val duration = ready?.duration ?: item.progressDuration.takeIf { it > 0 } ?: item.duration
            val caption = "S${item.season} · E${item.episode}" + if (ready != null) " · Offline" else ""
            entries.add(ResumeEntry(item.id, item.seriesTitle.ifBlank { item.name }, caption,
                ready?.artworkPath ?: item.logo, position, duration, maxOf(ready?.positionUpdatedAt ?: 0, item.updatedAt),
                item = item, offline = ready))
        } else if (latest != null && latest.positionUpdatedAt > item.updatedAt) {
            local(latest)
        } else if (exact != null && item.position > 0) {
            local(exact, item.position, item.updatedAt)
        } else {
            entries.add(ResumeEntry(item.id, item.name, "Film", item.logo, item.position, item.progressDuration, item.updatedAt, item = item))
        }
    }
    for (saved in state.catchupProgress) {
        val programme = saved.programme
        val id = offlineId(saved.channel, programme)
        val copy = copies[id]
        if (copy != null && copy.title == programme.title && copy.epg == programme.epg) {
            copies.remove(id)
            if (copy.positionUpdatedAt >= saved.updatedAt) local(copy) else local(copy, saved.position, saved.updatedAt)
        } else {
            val hours = (programme.start + saved.channel.catchupDays.coerceAtMost(30) * 86_400_000L - System.currentTimeMillis()) / 3_600_000
            val expiry = if (hours < 24) "Ends in ${hours.coerceAtLeast(1)}h" else "Catch-up"
            entries.add(ResumeEntry("archive:" + id, programme.title, expiry, programme.poster, saved.position, programme.duration, saved.updatedAt, archive = saved))
        }
    }
    copies.values.forEach { if (it.id !in state.supersededEpisodeDownloads) local(it) }
    return entries.sortedByDescending { it.updatedAt }
}

internal fun LibraryStore.positionForOffline(item: OfflineItem): Long = readableDatabase.rawQuery("""
    SELECT a.position FROM archive_progress a JOIN items i ON i.id=a.channelId
    WHERE i.sourceId=? AND i.key=? AND i.type='live' AND a.epg=? AND a.start=? AND a.title=? AND a.updatedAt>?
""", arrayOf(item.sourceId, item.channelKey, item.epg, item.start.toString(), item.title, item.positionUpdatedAt.toString())).use {
    if (it.moveToFirst()) it.getLong(0) else item.position
}
