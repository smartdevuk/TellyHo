package app.tellyho.player

import java.util.Locale

// Only load the fields used while choosing channels. No stream URLs or programme schedules are needed here.
internal data class FireTvStation(
    val id: String, val name: String, val group: String, val sourceId: String, val logo: String, val days: Int,
) {
    val fullHd = fullHdToken.containsMatchIn(name)

    companion object {
        private val fullHdToken = Regex("\\b(fhd|full[ -]*hd|1080[pi]?)\\b", RegexOption.IGNORE_CASE)
    }
}

internal data class FireTvFavouriteChanges(val add: List<String>, val remove: Map<String, String>)

internal data class FireTvStationFilter(val search: String = "", val catchup: Boolean = false, val fullHd: Boolean = false)

internal class FireTvMatches(val filter: FireTvStationFilter, stations: FireTvStations, shortcuts: FireTvGroups) {
    val all = stations.matching(filter.search, filter.catchup, filter.fullHd)
    private val members = all.groupBy { it.group }
    val groups = listOf("") + shortcuts.ordered(members.keys.toList())
    fun channels(group: String) = if (group.isBlank()) all else members[group].orEmpty()
}

internal data class FireTvStations(val channels: List<FireTvStation>, val saved: Map<String, String>) {
    fun changes(selected: Set<String>) = FireTvFavouriteChanges(
        selected.filterNot(saved::containsKey), saved.filterKeys { it !in selected })

    fun matching(search: String, catchup: Boolean, fullHd: Boolean): List<FireTvStation> {
        if (search.isBlank() && !catchup && !fullHd) return channels
        val tokens = search.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        return channels.filter { station ->
            (!catchup || station.days > 0) && (!fullHd || station.fullHd) &&
                tokens.all { station.name.contains(it, ignoreCase = true) || station.group.contains(it, ignoreCase = true) }
        }
    }
}

internal fun LibraryStore.tvStations(source: String): FireTvStations {
    val where = if (source.isBlank()) "" else "AND i.sourceId=?"
    val channels = mutableListOf<FireTvStation>()
    val saved = linkedMapOf<String, String>()
    readableDatabase.rawQuery("""
        SELECT i.id,i.name,i.category,i.sourceId,i.logo,i.catchupDays,f.id
        FROM items i LEFT JOIN favourites f ON f.itemId=i.id
        WHERE i.type='live' AND i.available=1 $where
        ORDER BY i.sortOrder,i.id
    """.trimIndent(), if (source.isBlank()) null else arrayOf(source)).use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getString(0)
            channels.add(FireTvStation(id, cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getString(4), cursor.getInt(5)))
            if (!cursor.isNull(6)) saved[id] = cursor.getString(6)
        }
    }
    return FireTvStations(channels, saved)
}

// Only edit the slots the viewer touched. A provider refresh may have replaced a slot since the editor opened.
internal fun LibraryStore.applyTvFavourites(changes: FireTvFavouriteChanges, source: String): String? {
    var first: String? = null
    transaction { db ->
        for ((id, slot) in changes.remove) {
            val channel = item(id)
            check(channel != null && channel.available && (source.isEmpty() || channel.sourceId == source))
            check(db.delete("favourites", "id=? AND itemId=?", arrayOf(slot, id)) == 1)
        }
        for (id in changes.add) {
            val channel = item(id)
            check(channel != null && channel.available && channel.type == "live" && (source.isEmpty() || channel.sourceId == source))
            if (!channel.favourite) appendFavourite(db, channel)
        }
        first = favourites().firstOrNull { it.channel != null && (source.isEmpty() || it.sourceId == source) }?.itemId
    }
    return first
}
