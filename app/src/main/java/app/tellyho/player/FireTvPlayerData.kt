package app.tellyho.player

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
    val pinnableGroups: Set<String> = emptySet(),
    val pinnedGroups: Set<String> = emptySet(),
    val recentGroups: Set<String> = emptySet(),
    val togglePin: (String) -> Unit = {},
    val catchupOnly: Boolean = false,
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

    // Labels can collide with collection names or the built-in Favourites group.
    val categories = groups.filterValues { !it.favourites && it.category.isNotEmpty() }.mapValues { it.value.category }

    fun orderedGroups(shortcuts: FireTvGroups, hasFavourites: Boolean): List<String> {
        val labels = categories.entries.associate { (label, name) -> name to label }
        val special = groups.keys.filter { it !in categories && (hasFavourites || groups[it]?.favourites != true) }
        return special + shortcuts.ordered(labels.keys.toList()).mapNotNull(labels::get)
    }
}

internal fun LibraryStore.tvLineup(defaults: Filters, state: LibraryState? = null): FireTvLineup {
    val source = defaults.source.takeIf { it.isEmpty() || source(it) != null }.orEmpty()
    val categories = categories("live", source)
    val collections = collections(includeChannels = false)
    val saved = state?.takeUnless { it.loading }?.favourites ?: favourites()
    val favourites = saved.mapNotNullTo(hashSetOf()) { it.channel?.id }
    val current = defaults.availableGuideGroups(categories, collections, source, saved.hasChannelsFor(source))
        .copy(limit = 120, search = "")
    val byLabel = linkedMapOf<String, Filters>()
    val base = Filters(source = source, catchup = current.catchup, favourites = false)
    fun add(label: String, filters: Filters) {
        var name = label
        var suffix = 2
        while (name in byLabel) name = "$label (${suffix++})"
        byLabel[name] = filters
    }
    // Reserve this label even before the first favourite is saved. The browser hides it while empty.
    add("Favourites", current.copy(favourites = true))
    add("All channels", base)
    if (current.groups.size > 1) add("Selected groups · ${current.groups.size}", current.copy(favourites = false))
    for (collection in collections) add(collection.name, base.copy(collection = collection.id))
    for (category in categories.filter { it.isNotBlank() }) {
        add(category, base.copy(category = category))
    }
    val label = byLabel.entries.firstOrNull { it.value == current }?.key ?: "All channels"
    val selected = byLabel.getValue(label)
    val guide = state?.takeIf {
        it.section == Section.Guide && !it.loading && it.displayedGuideFilters == selected.copy(limit = 0)
    }
    val known = guide?.items.orEmpty()
    val channels = when {
        guide?.guideEnd == true || known.size >= FireTvChannelLimit -> known
        known.isEmpty() -> tvGuideRows(selected.copy(limit = FireTvChannelLimit), saved)
        else -> known.appendTvPage(tvGuideRows(selected.copy(limit = FireTvChannelLimit - known.size), saved, offset = known.size)) {
            tvGuideRows(selected.copy(limit = FireTvChannelLimit), saved)
        }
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
    var groupRequest by remember { mutableIntStateOf(0) }
    var lineup by remember { mutableStateOf(FireTvLineup(), referentialEqualityPolicy()) }
    var loading by remember { mutableStateOf(true) }
    val favouriteIds = remember(state.favourites, state.loading, lineup.favourites) {
        if (state.loading) lineup.favourites else state.favourites.mapNotNullTo(linkedSetOf()) { it.channel?.id }
    }
    // A history write or toggling a heart in All channels must not reload a large lineup.
    LaunchedEffect(groupRequest, state.sources, live) {
        if (current.type != "live" || playing.offlineId != null) return@LaunchedEffect
        loading = true
        try {
            val requested = filters
            val loaded = withContext(Dispatchers.IO) { store.tvLineup(requested, state) }
            lineup = loaded
            if (requested.favourites && loaded.filters?.favourites == false) {
                filters = requireNotNull(loaded.filters)
                library.saveGuideFilters(filters)
            }
        } catch (_: SQLiteException) {
            library.message("Couldn’t load the channel list. Reopen the guide to retry.")
        } finally { loading = false }
    }
    // The preference may name Favourites even when it was empty on entry. Stay on the current
    // channel as people build their first list, and switch only when they explicitly ask.
    val effective = lineup.filters ?: filters
    val warmGuide = live && !loading && !state.loading && state.section != Section.Guide && current.id == confirmed.firstOrNull()
    LaunchedEffect(warmGuide, current.id, effective, changes) {
        if (!warmGuide) return@LaunchedEffect
        // Leave startup and quick channel changes alone. Disposing the full-screen player cancels this read.
        playback.state.first { it.isPlaying && it.playing?.item?.id == current.id }
        delay(350)
        if (playback.state.value.isPlaying) library.warmTvGuide(effective, current.id)
    }
    val hasFavourites = if (state.loading) lineup.favourites.isNotEmpty() else state.favourites.hasChannelsFor(effective.source)
    val channels = remember(lineup.channels, effective, state.favourites, state.loading) {
        if (state.loading || !effective.favourites) lineup.channels
        else state.favourites.mapNotNull { it.channel }.filter {
            (effective.source.isBlank() || effective.source == it.sourceId) && (!effective.catchup || it.catchupDays > 0)
        }
    }
    LaunchedEffect(effective, state.loading, hasFavourites, loading) {
        if (!loading && !state.loading && effective.favourites && !hasFavourites) {
            val all = effective.withGuideGroups(emptySet()).copy(favourites = false)
            filters = all
            groupRequest++
            library.saveGuideFilters(all)
        }
    }
    var shortcuts by remember(effective.source, lineup.selected) {
        mutableStateOf(FireTvGroups.load(library.guidePreferences, effective.source))
    }
    val groups = remember(lineup.groups, shortcuts, hasFavourites) {
        lineup.orderedGroups(shortcuts, hasFavourites)
    }
    val pinnedLabels = remember(lineup.groups, shortcuts.pinned) { lineup.categories.filterValues { it in shortcuts.pinned }.keys }
    val recentLabels = remember(lineup.groups, shortcuts.recent) { lineup.categories.filterValues { it in shortcuts.recent }.keys }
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
        val target = if (loading) filters else effective
        val list = if (!loading) channels else if (state.displayedGuideFilters == target.copy(limit = 0)) state.items else emptyList()
        open(target, channel, list.indexOfFirst { it.id == channel?.id })
    }
    val history = recent.filterNot { live && it.id == current.id }.take(preferences.recentCount)
    return FireTvPlayerData(
        previous = history.firstOrNull(), recent = history, preferences = preferences,
        channels = channels, groups = groups, selectedGroup = lineup.selected, catchupOnly = effective.catchup,
        favouriteIds = favouriteIds, favourite = library::favourite,
        pinnableGroups = lineup.categories.keys,
        pinnedGroups = pinnedLabels, recentGroups = recentLabels,
        togglePin = { label -> lineup.categories[label]?.let { name -> shortcuts = shortcuts.toggle(name) } },
        loadGroup = { name -> lineup.groups[name]?.let { next ->
            if (effective != next) {
                loading = true
                library.saveGuideFilters(next)
                filters = next
                groupRequest++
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
