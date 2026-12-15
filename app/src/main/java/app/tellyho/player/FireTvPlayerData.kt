package app.tellyho.player

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class FireTvPlayerData(
    val previous: Channel? = null,
    val channels: List<Channel> = emptyList(),
    val groups: List<String> = emptyList(),
    val selectedGroup: String = "",
    val loadGroup: (String) -> Unit = {},
    val programmes: Map<String, List<Programme>> = emptyMap(),
    val openGuideAt: (Channel) -> Unit = {},
    val favourite: (Channel) -> Unit = {},
    val variants: suspend (Channel) -> List<Channel> = { emptyList() },
    val settings: () -> Unit = {},
    val preferences: FireTvRemoteSettings = FireTvRemoteSettings(),
    val loadProgrammes: (List<Channel>) -> Unit = {},
    val loading: Boolean = false,
    val favouriteIds: Set<String> = emptySet(),
    val pictureSize: String = "Fit",
    val changePictureSize: () -> Unit = {},
    val recent: List<Channel> = emptyList(),
    val showGuide: () -> Unit = {},
)

internal fun LibraryStore.tvChannels(filters: Filters, count: Int, offset: Int = 0, compact: Boolean = false) =
    library("live", filters.search, if (filters.favourites) "" else filters.category, filters.source,
        favouritesOnly = filters.favourites, catchupOnly = filters.catchup, limit = count,
        collection = if (filters.favourites) "" else filters.collection,
        groups = if (filters.favourites) emptySet() else filters.groups, offset = offset, compactLive = compact)

internal data class FireTvLineup(
    val groups: Map<String, Filters> = emptyMap(),
    val selected: String = "",
    val channels: List<Channel> = emptyList(),
    val favourites: Set<String> = emptySet(),
) {
    val filters get() = groups[selected]
}

internal fun LibraryStore.tvLineup(defaults: Filters): FireTvLineup {
    val source = defaults.source.takeIf { it.isEmpty() || source(it) != null }.orEmpty()
    val categories = categories("live", source)
    val collections = collections(includeChannels = false)
    val favourites = favourites().mapNotNullTo(hashSetOf()) { it.channel?.id }
    val current = defaults.availableGuideGroups(categories, collections, source, favourites.isNotEmpty())
        .copy(limit = 120, search = "")
    val byLabel = linkedMapOf<String, Filters>()
    val base = Filters(source = source, catchup = current.catchup, favourites = false)
    fun add(label: String, filters: Filters) {
        var name = label
        var suffix = 2
        while (name in byLabel) name = "$label (${suffix++})"
        byLabel[name] = filters
    }
    if (favourites.isNotEmpty()) add("Favourites", current.copy(favourites = true))
    add("All channels", base)
    if (current.groups.size > 1) add("Selected groups · ${current.groups.size}", current.copy(favourites = false))
    for (collection in collections) add(collection.name, base.copy(collection = collection.id))
    for (category in sortedGroups(categories.filter { it.isNotBlank() }, current.selectedGroups)) {
        add(category, base.copy(category = category))
    }
    val label = byLabel.entries.firstOrNull { it.value == current }?.key ?: "All channels"
    val channels = tvChannels(byLabel.getValue(label), 10000, compact = true).map {
        if (it.id in favourites) it.copy(favourite = true) else it
    }
    return FireTvLineup(byLabel, label, channels, favourites)
}

internal fun LibraryStore.tvHistory(confirmed: List<String>, saved: List<Channel>, current: String): List<Channel> {
    val pinned = confirmed.mapNotNull { id -> item(id)?.takeIf { it.available && it.type == "live" } }
    return (pinned + saved).distinctBy { it.id }.filter { it.id != current && it.available && it.type == "live" }
}

@Composable internal fun fireTvPlayerData(
    library: LibraryViewModel, state: LibraryState, playback: Playback, playing: Playing,
    pictureSize: String, changePictureSize: () -> Unit, settings: () -> Unit,
    open: (Filters, Channel?, Int) -> Unit,
): FireTvPlayerData {
    val store = library.repository.store
    val preferences = remember(library) { FireTvRemoteSettings.load(library.repository.preferences) }
    val changes by library.repository.changes.collectAsStateWithLifecycle()
    val confirmed by requireNotNull(playback.tvHistory).lastTwo.collectAsStateWithLifecycle()
    val current = playing.item
    val live = current.type == "live" && playing.programme == null && playing.offlineId == null
    var filters by remember { mutableStateOf(library.guideDefaults()) }
    var lineup by remember { mutableStateOf(FireTvLineup()) }
    var loading by remember { mutableStateOf(true) }
    // A history write must not rebuild a large channel group while the viewer is surfing.
    val favouriteIds = remember(state.favourites) { state.favourites.mapNotNull { it.itemId } }
    LaunchedEffect(filters, state.sources, favouriteIds, live) {
        if (current.type != "live" || playing.offlineId != null) return@LaunchedEffect
        loading = true
        try {
            lineup = withContext(Dispatchers.IO) { store.tvLineup(filters) }
        } catch (_: SQLiteException) {
            library.message("Couldn’t load the channel list. Reopen the guide to retry.")
        } finally { loading = false }
    }
    var recent by remember { mutableStateOf(state.recent) }
    LaunchedEffect(confirmed, changes, state.recent, current.id, live) {
        val currentId = if (live) current.id else ""
        recent = try {
            withContext(Dispatchers.IO) { store.tvHistory(confirmed, state.recent, currentId) }
        } catch (_: SQLiteException) { state.recent.filterNot { it.id == currentId } }
    }
    var visible by remember { mutableStateOf(emptyList<Channel>()) }
    var programmes by remember { mutableStateOf(emptyMap<String, List<Programme>>()) }
    LaunchedEffect(visible, current.id, recent, changes) {
        val channels = (listOf(current) + visible + recent).distinctBy { it.id }
        while (true) {
            val now = System.currentTimeMillis()
            try {
                programmes = withContext(Dispatchers.IO) { store.guide(channels, now, now + 1) }
            } catch (_: SQLiteException) {
                // A transient guide failure must leave the live picture and the browser usable.
            }
            delay(60_000 - now % 60_000)
        }
    }
    fun showGuide(channel: Channel?) {
        val index = lineup.channels.indexOfFirst { it.id == channel?.id }
        open(lineup.filters ?: filters, channel, index)
    }
    val history = recent.filterNot { live && it.id == current.id }.take(preferences.recentCount)
    return FireTvPlayerData(
        previous = history.firstOrNull(), recent = history, preferences = preferences,
        channels = lineup.channels, groups = lineup.groups.keys.toList(), selectedGroup = lineup.selected,
        favouriteIds = lineup.favourites, favourite = library::favourite,
        loadGroup = { name -> lineup.groups[name]?.let { next ->
            if (filters != next) {
                loading = true
                filters = next
                library.saveGuideFilters(next)
            }
        } },
        programmes = state.homeProgrammes + programmes,
        loadProgrammes = { visible = it.take(24) },
        variants = { channel -> withContext(Dispatchers.IO) {
            try { store.channelAlternatives(channel) } catch (_: SQLiteException) { emptyList() }
        } },
        settings = settings, pictureSize = pictureSize, changePictureSize = changePictureSize,
        loading = loading, openGuideAt = { showGuide(it) }, showGuide = { showGuide(current) }
    )
}
