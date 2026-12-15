package app.tellyho.player

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException

// Applies only to live TV. Individual guide reads are paged and EPG requests stay viewport-sized.
internal const val FireTvChannelLimit = 50_000

internal fun List<Favourite>.hasChannelsFor(source: String) =
    any { it.channel != null && (source.isEmpty() || it.sourceId == source) }

internal val LibraryState.hasTvFavourites: Boolean get() = favourites.hasChannelsFor(filters.source)

// A recent channel, a search result or a different stream version can sit outside the saved guide.
// Show its own group for this visit without replacing the viewer's saved selection.
internal fun LibraryStore.tvGuideDestination(filters: Filters, target: String, favourites: List<Favourite>): Filters {
    if (filters.search.isNotBlank()) return filters
    val channel = item(target)?.takeIf { it.available && it.type == "live" } ?: return filters
    val inGroup = when {
        filters.favourites -> favourites.none { it.channel != null } || favourites.any { it.itemId == target }
        filters.collection.isNotEmpty() -> readableDatabase.rawQuery(
            "SELECT 1 FROM collection_members WHERE collectionId=? AND itemId=?", arrayOf(filters.collection, target)
        ).use { it.moveToFirst() }
        else -> filters.selectedGroups.isEmpty() || channel.category in filters.selectedGroups
    }
    val sourceMatches = filters.source.isBlank() || filters.source == channel.sourceId
    val catchup = filters.catchup && channel.catchupDays > 0
    if (sourceMatches && inGroup) return filters.copy(catchup = catchup)
    return Filters(source = if (filters.source.isBlank()) "" else channel.sourceId, favourites = false,
        category = channel.category, catchup = catchup)
}

// A playlist refresh may move a row across the page boundary. Never give a lazy list two identical keys.
internal fun List<Channel>.appendTvPage(page: List<Channel>, reload: () -> List<Channel>): List<Channel> {
    if (page.isEmpty()) return this + page
    val ids = page.mapTo(HashSet(page.size)) { it.id }
    return if (any { it.id in ids }) reload() else this + page
}

internal fun LibraryState.withTvPageListings(next: Map<String, List<Programme>>, visible: Set<String>): Map<String, List<Programme>> {
    // The viewport has its own long-range cache. Keep a small overlap when paging in either direction.
    if (programmes.size + next.size <= 96) return programmes + next
    return programmes.filterKeys { it in visible || it in guideBuffer.rows } + next
}

internal fun LibraryStore.tvGuideRows(filters: Filters, favourites: List<Favourite>, offset: Int = 0,
                                     throughChannel: String? = null): List<Channel> {
    val ids = favourites.mapNotNullTo(hashSetOf()) { it.channel?.id }
    val first = tvChannels(filters, filters.limit, offset, compact = true)
    // Back can be pressed before the player's asynchronous channel list knows the index.
    val rows = if (throughChannel != null && offset == 0 && first.size == filters.limit &&
        first.none { it.id == throughChannel } && first.size < FireTvChannelLimit) {
        val all = tvChannels(filters, FireTvChannelLimit, compact = true)
        val index = all.indexOfFirst { it.id == throughChannel }
        if (index >= 0) all.take((index / 120 + 1) * 120) else all.take(filters.limit)
    } else first
    return if (ids.isEmpty()) rows else rows.map { if (it.id in ids) it.copy(favourite = true) else it }
}

internal data class FireTvGroups private constructor(
    val pinned: List<String>, val recent: List<String>,
    private val preferences: SharedPreferences, private val source: String,
) {
    fun ordered(names: List<String>): List<String> {
        val remaining = names.filterTo(linkedSetOf()) { it.isNotBlank() }
        val shortcuts = (pinned + recent).filter { remaining.remove(it) }
        return shortcuts + sortedGroups(remaining.toList(), emptySet())
    }

    fun toggle(name: String): FireTvGroups {
        if (name.isBlank()) return this
        val next = if (name in pinned) pinned - name else pinned + name
        preferences.edit { putString("tv.pins.$source", JSONArray(next).toString()) }
        return copy(pinned = next)
    }

    fun visit(name: String): FireTvGroups {
        if (name.isBlank() || recent.firstOrNull() == name) return this
        val next = (listOf(name) + (recent - name)).take(6)
        preferences.edit { putString("tv.recent.$source", JSONArray(next).toString()) }
        return copy(recent = next)
    }

    companion object {
        fun load(preferences: SharedPreferences, source: String): FireTvGroups {
            fun values(key: String): List<String> = try {
                val array = JSONArray(preferences.getString("tv.$key.$source", "[]"))
                (0 until array.length()).mapNotNull { array.opt(it) as? String }.filter(String::isNotBlank).distinct()
            } catch (_: JSONException) {
                emptyList()
            }
            return FireTvGroups(values("pins"), values("recent"), preferences, source)
        }
    }
}
