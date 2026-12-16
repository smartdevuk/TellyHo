package app.tellyho.player

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Section(val title: String) { Home("Home"), Guide("TV guide"), Discover("Discover"), Live("Live TV"), Movies("Films"), Series("Series"), MyList("My List"), Search("Search"), Offline("Offline"), Settings("Settings") }
private const val GuideHour = 3_600_000L
fun guideAnchor(time: Long): Long = java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.systemDefault()).toLocalDate().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() - (if (BuildConfig.IS_FIRE_TV) 12 else 24) * GuideHour
private val Channel.scheduleKey: String get() = "$sourceId:$epg"
private data class GuideViewport(val channels: Map<String, Channel>, val start: Long, val end: Long)
private data class TvGuideSeed(val filters: Filters, val channelId: String, val hour: Long, val revision: Long,
                               val items: List<Channel>, val programmes: Map<String, List<Programme>>)
data class GuideBuffer(val start: Long = 0, val end: Long = 0, val rows: Map<String, List<Programme>> = emptyMap())

// Retain a short trail for a direction reversal without collecting the provider's entire EPG.
// Only rows from the exact same time window can be reused, including known empty schedules.
internal fun GuideBuffer.withTvRows(from: Long, until: Long, visible: Map<String, List<Programme>>,
                                    invalidated: Set<String>): GuideBuffer {
    if (from != start || until != end) return GuideBuffer(from, until, visible)
    val recent = LinkedHashMap(visible)
    for ((key, listings) in rows) {
        if (recent.size >= 48) break
        if (key !in invalidated && key !in recent) recent[key] = listings
    }
    return GuideBuffer(from, until, recent)
}
enum class LibrarySort(val label: String) { Recent("Recently added"), Rating("IMDb rating"), Title("Title A–Z") }
data class Filters(val search: String = "", val category: String = "", val source: String = "", val genre: String = "", val favourites: Boolean = true, val catchup: Boolean = false, val sort: LibrarySort = LibrarySort.Recent, val limit: Int = 120, val collection: String = "", val groups: Set<String> = emptySet())
data class LibraryState(
    val section: Section = Section.Home, val sources: List<Source> = emptyList(), val filters: Filters = Filters(),
    val items: List<Channel> = emptyList(), val categories: List<String> = emptyList(), val genres: List<String> = emptyList(),
    val favourites: List<Favourite> = emptyList(), val recent: List<Channel> = emptyList(), val unfinished: List<Channel> = emptyList(),
    val films: List<Channel> = emptyList(), val series: List<Channel> = emptyList(),
    val guideStart: Long = System.currentTimeMillis() / 3_600_000 * 3_600_000,
    val guideAnchor: Long = guideAnchor(guideStart), val guideJump: Int = 0,
    val programmes: Map<String, List<Programme>> = emptyMap(), val homeProgrammes: Map<String, List<Programme>> = emptyMap(),
    val programmeSearch: Boolean = false, val programmeScope: String = "soon", val programmeResults: List<Pair<Programme, Channel>> = emptyList(),
    val detail: Channel? = null, val episodes: List<Channel> = emptyList(), val detailsLoading: Boolean = false,
    val message: String = "", val loading: Boolean = true,
    val reminders: List<ProgrammeReminder> = emptyList(),
    val homeChannels: List<Channel> = recent.take(6), val homeTime: Long = System.currentTimeMillis(),
    val guideBuffer: GuideBuffer = GuideBuffer(),
    val guideEnd: Boolean = false, val guidePageError: Int = 0,
    val displayedGuideFilters: Filters? = null,
    val myList: List<Channel> = emptyList(), val savedIds: Set<String> = emptySet(),
    val followed: Set<String> = emptySet(), val following: List<Pair<Programme, Channel>> = emptyList(),
    val tonight: List<Pair<Programme, Channel>> = emptyList(), val soon: List<Pair<Programme, Channel>> = emptyList(),
    val catchup: List<Pair<Programme, Channel>> = emptyList(), val searchChannels: List<Channel> = emptyList(),
    val expiring: List<Pair<Programme, Channel>> = emptyList(), val suggestions: List<Channel> = emptyList(),
    val collections: List<ChannelCollection> = emptyList(), val catchupProgress: List<ArchiveResume> = emptyList(),
    val supersededEpisodeDownloads: Set<String> = emptySet(),
) {
    fun guideListings(channel: Channel): List<Programme> {
        val key = channel.scheduleKey
        val base = programmes[key].orEmpty()
        val nearby = guideBuffer.rows[key] ?: return base
        if (nearby.isEmpty()) return base
        if (base.isEmpty()) return nearby
        val first = nearby.binarySearchBy(base.first().start) { it.start }
        if (first >= 0 && first + base.size <= nearby.size && base.indices.all { base[it] == nearby[first + it] }) return nearby
        // A long fling can move the local buffer beyond the last settled position before the base rows update.
        return (base + nearby).distinctBy { it.start }.sortedBy { it.start }
    }
}

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    val repository = (application as TellyHoApplication).repository
    val reminders = (application as TellyHoApplication).reminders
    private val mutableState = MutableStateFlow(LibraryState())
    val state = mutableState.asStateFlow()
    private val mutableFavouriteFeedback = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val favouriteFeedback = mutableFavouriteFeedback.asSharedFlow()
    private val favouriteLock = Mutex()
    private var loadJob: Job? = null
    private var guideWindowJob: Job? = null
    private var guidePageJob: Job? = null
    private val guideDepths = linkedMapOf<Filters, Int>()
    private var pendingGuideChannel: String? = null
    private var guideRevision = -1L
    private var tvGuideSeed: TvGuideSeed? = null
    private var guidePrefetchJob: Job? = null
    private var latestViewport: GuideViewport? = null
    private val changedSchedules = mutableSetOf<String>()
    private var detailsJob: Job? = null
    private var groupOrigin: LibraryState? = null
    private var groupRevision = -1L
    private var groupPreview: Filters? = null
    private val navigation = mutableListOf<Section>()
    init {
        viewModelScope.launch {
            repository.changes.collect {
                val detail = state.value.detail
                if (detail != null && !withContext(Dispatchers.IO) { repository.store.hasAllVersions(detail) } &&
                    state.value.detail?.id == detail.id) closeDetails()
                reload()
            }
        }
        viewModelScope.launch { reminders.changes.drop(1).collect { reload() } }
        viewModelScope.launch {
            while (true) {
                delay(60_000)
                refreshClock()
            }
        }
    }
    internal val guidePreferences = application.getSharedPreferences("guide", Application.MODE_PRIVATE)
    internal fun guideDefaults(): Filters {
        // Older versions saved a group selection but always reopened the favourites tab over it.
        val groups = guidePreferences.getStringSet("groups", emptySet()).orEmpty().toSet()
        return Filters(
            source = guidePreferences.getString("provider", "").orEmpty(),
            favourites = guidePreferences.getBoolean("favourites", !guidePreferences.contains("groups")),
            catchup = guidePreferences.getBoolean("catchup", false),
        ).withGuideGroups(groups, guidePreferences.getString("collection", "").orEmpty())
    }
    private fun defaults(section: Section): Filters = when (section) {
        Section.Guide -> restoreDepth(guideDefaults())
        Section.Movies, Section.Series -> {
            val saved = repository.preferences.getString("sort.${section.name}", null)
            Filters(favourites = false, sort = LibrarySort.entries.firstOrNull { it.name == saved } ?: LibrarySort.Recent)
        }
        else -> Filters(favourites = false)
    }
    private fun rememberDepth() {
        if (!BuildConfig.IS_FIRE_TV || state.value.section != Section.Guide || groupOrigin != null) return
        val previous = state.value.filters
        if (previous.search.isNotBlank()) return
        val key = previous.copy(limit = 0)
        guideDepths.remove(key)
        guideDepths[key] = previous.limit
        if (guideDepths.size > 32) guideDepths.remove(guideDepths.keys.first())
    }
    private fun restoreDepth(filters: Filters): Filters {
        if (!BuildConfig.IS_FIRE_TV || filters.search.isNotBlank()) return filters
        return filters.copy(limit = maxOf(filters.limit, guideDepths[filters.copy(limit = 0)] ?: 120))
    }
    private fun enter(section: Section, filters: Filters = defaults(section)) {
        rememberDepth()
        pendingGuideChannel = null
        detailsJob?.cancel()
        groupOrigin = null
        groupPreview = null
        mutableState.update {
            it.copy(section = section, filters = filters, programmeSearch = false, programmeScope = "soon", detail = null, episodes = emptyList(),
                detailsLoading = false, items = emptyList(), categories = emptyList(), genres = emptyList(),
                programmes = emptyMap(), guideBuffer = GuideBuffer(), searchChannels = emptyList(), programmeResults = emptyList(),
                loading = true)
        }
    }
    fun navigate(section: Section) {
        if (section == state.value.section || BuildConfig.IS_FIRE_TV && (section == Section.Discover || section == Section.Live)) return
        if (!BuildConfig.IS_FIRE_TV) navigation.add(state.value.section)
        enter(section)
        reload()
    }
    fun back(): Boolean {
        if (state.value.detail != null) { closeDetails(); return true }
        val section = navigation.removeLastOrNull() ?: if (state.value.section != Section.Home) Section.Home else return false
        enter(section)
        reload()
        return true
    }
    fun filter(update: (Filters) -> Filters) {
        cancelTvGroupPreview()
        val previous = state.value.filters
        val currentSection = state.value.section
        rememberDepth()
        val changed = update(previous).copy(limit = 120)
        val next = if (currentSection == Section.Guide) restoreDepth(changed) else changed
        if (next == previous) return
        pendingGuideChannel = null
        if (next.sort != previous.sort && (currentSection == Section.Movies || currentSection == Section.Series)) {
            repository.preferences.edit { putString("sort.${currentSection.name}", next.sort.name) }
        }
        if (currentSection == Section.Guide &&
            (next.favourites != previous.favourites || next.catchup != previous.catchup ||
                next.selectedGroups != previous.selectedGroups || next.collection != previous.collection || next.source != previous.source)) {
            saveGuideFilters(next)
        }
        mutableState.update { it.copy(filters = next) }
        reload(typing = previous.search != next.search && next.search.isNotEmpty())
    }
    // The drawer can move many times before Select. Only a committed destination changes the
    // saved filters or recent groups. Retain the original page by reference for immediate Back.
    internal fun previewTvGroup(filters: Filters) {
        val current = state.value
        if (!BuildConfig.IS_FIRE_TV || current.section != Section.Guide || current.loading) return
        val next = filters.copy(search = "", limit = 120)
        if (next == current.filters && current.displayedGuideFilters == next.copy(limit = 0)) {
            if (groupPreview != null && groupPreview != next) {
                groupPreview = next
                loadJob?.cancel()
            }
            return
        }
        if (groupOrigin == null) {
            rememberDepth()
            groupOrigin = current
            groupRevision = guideRevision
        }
        groupPreview = next
        pendingGuideChannel = null
        reload(preview = true)
    }
    internal fun commitTvGroup(filters: Filters) {
        if (!BuildConfig.IS_FIRE_TV || state.value.section != Section.Guide) return
        rememberDepth()
        groupOrigin = null
        groupPreview = null
        loadJob?.cancel()
        pendingGuideChannel = null
        val next = filters.copy(search = "", limit = 120)
        saveGuideFilters(next)
        val current = state.value
        if (next == current.filters && next.copy(limit = 0) == current.displayedGuideFilters &&
            guideRevision == repository.changes.value) return
        mutableState.update { it.copy(filters = next) }
        reload()
    }
    internal fun cancelTvGroupPreview() {
        val original = groupOrigin ?: return
        groupOrigin = null
        groupPreview = null
        loadJob?.cancel()
        guideWindowJob?.cancel()
        guidePageJob?.cancel()
        guidePrefetchJob?.cancel()
        latestViewport = null
        guideRevision = groupRevision
        mutableState.update {
            it.copy(filters = original.filters, displayedGuideFilters = original.displayedGuideFilters,
                items = original.items, guideEnd = original.guideEnd, programmes = original.programmes,
                guideBuffer = original.guideBuffer)
        }
        if (groupRevision != repository.changes.value || state.value.guideStart != original.guideStart ||
            original.displayedGuideFilters != original.filters.copy(limit = 0)) reload()
    }
    internal fun saveGuideFilters(next: Filters) {
        // Searches, channel jumps and pagination are temporary.
        if (BuildConfig.IS_FIRE_TV && !next.favourites && next.category.isNotBlank()) {
            FireTvGroups.load(guidePreferences, next.source).visit(next.category)
        }
        guidePreferences.edit {
            putStringSet("groups", next.selectedGroups)
            putString("collection", next.collection)
            putString("provider", next.source)
            putBoolean("favourites", next.favourites)
            putBoolean("catchup", next.catchup)
        }
    }
    fun more() {
        if (!BuildConfig.IS_FIRE_TV || state.value.section != Section.Guide) {
            mutableState.update { it.copy(filters = it.filters.copy(limit = (it.filters.limit + 120).coerceAtMost(10_000))) }
            reload()
            return
        }
        if (guidePageJob?.isActive == true) return
        guidePageJob = viewModelScope.launch {
            loadJob?.join()
            val requested = state.value
            if (requested.section != Section.Guide || requested.guideEnd) return@launch
            val offset = requested.items.size
            val count = minOf(120, FireTvChannelLimit - offset)
            if (count <= 0) return@launch
            try {
                val (items, schedules) = withContext(Dispatchers.IO) {
                    val added = repository.store.tvGuideRows(requested.filters.copy(limit = count), requested.favourites, offset)
                    val window = added.take(24)
                    val items = requested.items.appendTvPage(added) {
                        repository.store.tvGuideRows(requested.filters.copy(limit = offset + count), requested.favourites)
                    }
                    items to readGuideWindow(window, requested.guideStart)
                }
                mutableState.update { current ->
                    if (current.items !== requested.items || current.filters != requested.filters) current
                    else current.copy(items = items, filters = current.filters.copy(limit = offset + count),
                        guideEnd = items.size < offset + count || items.size >= FireTvChannelLimit,
                        programmes = if (current.guideStart == requested.guideStart)
                            current.withTvPageListings(schedules, latestViewport?.channels?.keys.orEmpty()) else current.programmes)
                }
            } catch (_: SQLiteException) {
                mutableState.update { it.copy(guidePageError = it.guidePageError + 1) }
                message("Couldn’t load more channels. Press Down to retry.")
            }
        }
    }
    fun guideTime(time: Long) = positionGuide(time, jump = true)
    fun guideViewport(time: Long) = positionGuide(time, jump = false)
    fun prefetchGuide(channels: List<Channel>, start: Long, end: Long) {
        if (state.value.section != Section.Guide || end <= start) return
        val visible = channels.asSequence().filter { it.type == "live" && it.epg.isNotBlank() }
            .distinctBy { it.scheduleKey }.take(32).associateBy { it.scheduleKey }
        latestViewport = GuideViewport(visible, start, end)
        loadNearbyGuide()
        if (BuildConfig.IS_FIRE_TV && !state.value.guideEnd && guidePageJob?.isActive != true) {
            val last = state.value.items.takeLast(12).mapTo(hashSetOf()) { it.id }
            if (channels.any { it.id in last }) more()
        }
    }
    private fun loadNearbyGuide() {
        if (guidePrefetchJob?.isActive == true || latestViewport == null) return
        guidePrefetchJob = viewModelScope.launch {
            // One read at a time. If a fling moves through several bands, go straight to the latest one.
            while (state.value.section == Section.Guide) {
                val viewport = latestViewport ?: break
                val buffer = state.value.guideBuffer
                val covered = viewport.start >= buffer.start + 4 * GuideHour && viewport.end <= buffer.end - 12 * GuideHour
                val from = if (covered) buffer.start else viewport.start - 12 * GuideHour
                val until = if (covered) buffer.end else viewport.end + 48 * GuideHour
                val missing = viewport.channels.filterKeys { !covered || it !in buffer.rows || it in changedSchedules }
                if (missing.isEmpty()) break
                changedSchedules.removeAll(missing.keys)
                val fetched = try {
                    withContext(Dispatchers.IO) { repository.store.guide(missing.values.toList(), from, until) }
                } catch (_: SQLiteException) {
                    // A speculative read should never take away the normal guide.
                    break
                }
                val current = latestViewport ?: break
                if (current.start < from || current.end > until || current.channels.keys.none { it in viewport.channels }) continue
                val rows = viewport.channels.keys.associateWith { key ->
                    if (key in missing) fetched[key].orEmpty() else buffer.rows[key].orEmpty()
                }
                val next = if (BuildConfig.IS_FIRE_TV) buffer.withTvRows(from, until, rows, changedSchedules)
                    else GuideBuffer(from, until, rows)
                mutableState.update { it.copy(guideBuffer = next) }
            }
        }
    }
    suspend fun extendVisibleGuide(channels: List<Channel>, start: Long, end: Long) {
        repository.extendVisibleGuide(channels, start, end) { channel ->
            // The viewport can move on while a completed channel request is being written to disk.
            viewModelScope.launch {
                if (latestViewport?.channels?.containsKey(channel.scheduleKey) == true || channel.scheduleKey in state.value.guideBuffer.rows) {
                    changedSchedules.add(channel.scheduleKey)
                    loadNearbyGuide()
                }
                loadJob?.join()
                guideWindowJob?.join()
                val requested = state.value
                if (requested.section != Section.Guide || requested.items.none { it.sourceId == channel.sourceId && it.epg == channel.epg }) return@launch
                val scheduleKey = "${channel.sourceId}:${channel.epg}"
                val listings = readGuideWindow(listOf(channel), requested.guideStart)[scheduleKey].orEmpty()
                mutableState.update { current ->
                    if (current.section == requested.section && current.items === requested.items &&
                        current.guideStart == requested.guideStart && current.programmes[scheduleKey].orEmpty() != listings) {
                        current.copy(programmes = current.programmes + (scheduleKey to listings))
                    } else current
                }
            }
        }
    }
    private suspend fun readGuideWindow(channels: List<Channel>, start: Long) = withContext(Dispatchers.IO) {
        repository.store.guide(channels, start - 10_800_000, start + 21_600_000)
    }
    private fun positionGuide(time: Long, jump: Boolean) {
        val chosen = time.coerceAtLeast(System.currentTimeMillis() - 30 * 86_400_000L)
        val previous = state.value
        val inGuide = previous.section == Section.Guide
        // Listings extend three hours before and six after this position. Nearby pixel changes use the same rows.
        val stableWindow = inGuide && !BuildConfig.IS_FIRE_TV && !jump && chosen == time &&
            chosen >= previous.guideAnchor + 12 * GuideHour && chosen < previous.guideAnchor + 96 * GuideHour
        val anchor = if (stableWindow) previous.guideAnchor else guideAnchor(chosen)
        if (inGuide && BuildConfig.IS_FIRE_TV && !jump && chosen == time && chosen / 1_800_000 == previous.guideStart / 1_800_000 && anchor == previous.guideAnchor) return
        mutableState.update { it.copy(guideStart = chosen, guideAnchor = anchor,
            guideJump = if (jump || chosen != time) it.guideJump + 1 else it.guideJump) }
        if (!inGuide || previous.loading || loadJob?.isActive == true) {
            reload()
            return
        }
        guideWindowJob?.cancel()
        // Horizontal remote moves inside the prefetched schedule need no second SQLite read.
        if (BuildConfig.IS_FIRE_TV && !jump && chosen == time && anchor == previous.guideAnchor) {
            val buffer = previous.guideBuffer
            val keys = latestViewport?.channels?.keys
            if (!keys.isNullOrEmpty() && chosen >= buffer.start && chosen + 4 * GuideHour <= buffer.end &&
                keys.all { it in buffer.rows && it !in changedSchedules }) return
        }
        guideWindowJob = viewModelScope.launch {
            val rows = if (BuildConfig.IS_FIRE_TV) latestViewport?.channels?.values?.toList() ?: previous.items.take(24) else previous.items
            val programmes = readGuideWindow(rows, chosen)
            mutableState.update { it.copy(programmes = programmes) }
        }
    }
    fun searchMode(programmes: Boolean, scope: String = state.value.programmeScope) { mutableState.update { it.copy(programmeSearch = programmes, programmeScope = scope) }; reload() }
    fun openGuide() {
        openGuideAt(System.currentTimeMillis() / 3_600_000 * 3_600_000, guideDefaults())
    }
    internal suspend fun warmTvGuide(filters: Filters, channelId: String) {
        if (!BuildConfig.IS_FIRE_TV || state.value.section == Section.Guide) return
        val revision = repository.changes.value
        val hour = System.currentTimeMillis() / GuideHour * GuideHour
        val page = filters.copy(limit = 120)
        val seed = try {
            withContext(Dispatchers.IO) {
                // Read one local page only. A deep jump still follows the normal paged guide path.
                val store = repository.store
                val rows = store.tvGuideRows(page, store.favourites())
                val index = rows.indexOfFirst { it.id == channelId }
                if (index < 0) return@withContext null
                TvGuideSeed(page, channelId, hour, revision, rows, readGuideWindow(rows.neighbours(index, 32), hour))
            }
        } catch (_: SQLiteException) {
            null
        }
        if (state.value.section != Section.Guide && revision == repository.changes.value) tvGuideSeed = seed
    }
    internal fun openTvGuide(filters: Filters, channelIndex: Int, channelId: String? = null) {
        val current = state.value
        val limit = ((channelIndex.coerceIn(0, FireTvChannelLimit) / 120 + 1) * 120).coerceAtMost(FireTvChannelLimit)
        val hour = System.currentTimeMillis() / GuideHour * GuideHour
        if (current.section == Section.Guide && current.filters.copy(limit = limit) == filters.copy(limit = limit)) {
            if (current.filters.limit >= limit && current.detail == null &&
                (channelId == null || current.items.any { it.id == channelId })) {
                if (current.guideStart != hour) guideTime(hour)
                return
            }
            // A deep browser jump must not attach focus to the first row of the old page.
            mutableState.update { it.copy(items = emptyList(), loading = true) }
        }
        openGuideAt(hour, filters.copy(limit = limit), channelId)
    }
    fun jumpChannel(channel: Channel, programme: Programme) {
        openGuideAt(programme.start, Filters(search = channel.name, favourites = false), channel.id.takeIf { BuildConfig.IS_FIRE_TV })
    }
    private fun openGuideAt(time: Long, filters: Filters, channelId: String? = null) {
        groupOrigin = null
        groupPreview = null
        val chosen = time.coerceAtLeast(System.currentTimeMillis() - 30 * 86_400_000L)
        rememberDepth()
        if (state.value.section != Section.Guide) {
            if (!BuildConfig.IS_FIRE_TV) navigation.add(state.value.section)
            enter(Section.Guide, filters)
        }
        pendingGuideChannel = channelId
        val page = restoreDepth(filters)
        val seed = tvGuideSeed?.takeIf {
            it.channelId == channelId && it.filters == page && it.hour == chosen && it.revision == repository.changes.value
        }
        tvGuideSeed = null
        mutableState.update {
            val guide = it.copy(section = Section.Guide, filters = page, programmeSearch = false, detail = null,
                guideStart = chosen, guideAnchor = guideAnchor(chosen), guideJump = it.guideJump + 1)
            if (seed == null) guide else guide.copy(items = seed.items, programmes = seed.programmes, loading = false,
                displayedGuideFilters = page.copy(limit = 0), guideEnd = seed.items.size < page.limit)
        }
        reload()
    }
    fun clearMessage() { mutableState.update { it.copy(message = "") } }
    fun message(text: String) { mutableState.update { it.copy(message = text) } }
    private fun type(section: Section) = when (section) { Section.Movies -> "movie"; Section.Series -> "series"; Section.Search -> "all"; else -> "live" }
    internal fun refreshClock() {
        // Programme title searches change with the time. A normal guide only needs fresh listings.
        val current = state.value
        if (current.filters.sort == LibrarySort.Rating) return
        val guide = BuildConfig.IS_FIRE_TV && current.section == Section.Guide
        if (guide && (guidePageJob?.isActive == true || loadJob?.isActive == true)) return
        reload(reuseGuide = guide && groupPreview == null && current.filters.search.isBlank() && current.items.isNotEmpty() &&
            current.displayedGuideFilters == current.filters.copy(limit = 0) && guideRevision == repository.changes.value)
    }
    fun reload(typing: Boolean = false, reuseGuide: Boolean = false, preview: Boolean = false) {
        guideWindowJob?.cancel()
        if (guidePageJob?.isActive == true) {
            guidePageJob?.cancel()
            mutableState.update { it.copy(guidePageError = it.guidePageError + 1) }
        }
        loadJob?.cancel()
        guidePrefetchJob?.cancel()
        changedSchedules.clear()
        if (state.value.section != Section.Guide) latestViewport = null
        loadJob = viewModelScope.launch {
            if (typing) delay(120)
            // Swap preview rows and filters in one publish so the old grid stays visible during a read.
            val requested = groupPreview?.let { state.value.copy(filters = it) } ?: state.value
            val target = pendingGuideChannel
            val revision = repository.changes.value
            val visibleRows = latestViewport?.channels?.values?.toList()
            val previewRows = preview && revision == guideRevision && requested.section == Section.Guide
            val result = withContext(Dispatchers.IO) {
                val store = repository.store
                if (previewRows) {
                    val filters = requested.filters
                    val rows = store.tvGuideRows(filters, requested.favourites)
                    return@withContext requested.copy(items = rows, displayedGuideFilters = filters.copy(limit = 0),
                        guideEnd = rows.size < filters.limit, programmes = readGuideWindow(rows.take(32), requested.guideStart))
                }
                val section = requested.section
                val home = section == Section.Home
                val discover = section == Section.Discover
                val myList = section == Section.MyList
                val guide = section == Section.Guide
                val live = section == Section.Live
                val search = section == Section.Search
                val programmeSearch = search && requested.programmeSearch
                val mediaOnly = search && !programmeSearch && requested.programmeScope == "media"
                val unifiedSearch = search && !programmeSearch && !mediaOnly && requested.programmeScope != "downloads" &&
                    requested.filters.search.isNotBlank()
                val catalogue = guide || live || section == Section.Movies || section == Section.Series || mediaOnly || unifiedSearch
                val mediaType = type(requested.section)
                // Recent TV is also used by the Fire TV player while browsing any screen.
                val recents = if (home || discover || BuildConfig.IS_FIRE_TV) store.recent() else emptyList()
                val favourites = if (guide || BuildConfig.IS_FIRE_TV || section == Section.Settings || ((home || discover) && recents.isEmpty())) store.favourites() else emptyList()
                val sources = store.sources()
                val destination = if (BuildConfig.IS_FIRE_TV && guide && target != null) {
                    store.tvGuideDestination(requested.filters, target, favourites)
                } else requested.filters
                val guideSource = if (guide) destination.source.takeIf { id ->
                    sources.any { it.id == id && it.type != "plex" }
                }.orEmpty() else ""
                val categories = if (catalogue && section != Section.Search) store.categories(mediaType, guideSource) else emptyList()
                val collections = when {
                    guide || live -> store.collections(includeChannels = false)
                    section == Section.Settings -> store.collections()
                    else -> emptyList()
                }
                val genres = if (section == Section.Movies || section == Section.Series) store.genres(mediaType) else emptyList()
                ensureActive()
                val hasFavourites = if (BuildConfig.IS_FIRE_TV) favourites.hasChannelsFor(guideSource) else favourites.isNotEmpty()
                var filters = if (guide) destination.availableGuideGroups(categories, collections, guideSource, hasFavourites)
                    else requested.filters
                val showFavourites = guide && filters.favourites
                val items = if (guide && reuseGuide && target == null && revision == guideRevision && filters == requested.filters) {
                    requested.items
                } else if (guide && BuildConfig.IS_FIRE_TV) {
                    store.tvGuideRows(filters, favourites, throughChannel = target).also { rows ->
                        if (rows.size > filters.limit) filters = filters.copy(limit = minOf((rows.size + 119) / 120 * 120, FireTvChannelLimit))
                    }.let { if (it == requested.items) requested.items else it }
                } else if (catalogue) store.library(mediaType, filters.search, if (showFavourites) "" else filters.category,
                    filters.source, filters.genre, favouritesOnly = showFavourites, catchupOnly = filters.catchup, limit = filters.limit,
                    sort = filters.sort, collection = if (showFavourites) "" else filters.collection,
                    groups = if (showFavourites) emptySet() else filters.groups) else emptyList()
                ensureActive()
                val now = System.currentTimeMillis()
                val homeChannels = if (home || discover) {
                    val channels = if (recents.isEmpty()) favourites.asSequence().mapNotNull { it.channel } else recents.asSequence()
                    channels.take(if (home) 6 else 18).toList()
                } else recents
                val nowPlayingChannels = if (BuildConfig.IS_FIRE_TV && recents.isNotEmpty()) recents else homeChannels
                val programmes = when {
                    guide -> {
                        val initialRows = if (BuildConfig.IS_FIRE_TV) {
                            val targetIndex = if (target == null) -1 else items.indexOfFirst { it.id == target }
                            if (targetIndex >= 0) items.neighbours(targetIndex, 32)
                            else visibleRows?.takeIf { it.isNotEmpty() && requested.items === items } ?: items.take(32)
                        } else items
                        readGuideWindow(initialRows, requested.guideStart)
                    }
                    live -> store.guide(items, now, now + 5_400_000)
                    else -> emptyMap()
                }
                val followed = store.followed()
                val highlights = if (discover) store.highlights(now) else Highlights()
                ensureActive()
                val results = when {
                    programmeSearch -> store.programmeSearch(filters.search, requested.programmeScope, now)
                    unifiedSearch -> store.programmeSearch(filters.search, "all", now)
                    else -> emptyList()
                }
                ensureActive()
                requested.copy(sources = sources, filters = filters, items = items, categories = categories, genres = genres,
                    displayedGuideFilters = if (guide) filters.copy(limit = 0) else null,
                    guideEnd = guide && (items.size < filters.limit || items.size >= if (BuildConfig.IS_FIRE_TV) FireTvChannelLimit else 10_000),
                    favourites = favourites, recent = recents, homeChannels = homeChannels, homeTime = if (home) now else requested.homeTime, reminders = store.reminders(),
                    unfinished = if (home) store.unfinished() else emptyList(),
                    supersededEpisodeDownloads = if (home) store.supersededEpisodeDownloads(
                        getApplication<TellyHoApplication>().offline.state.value.items) else emptySet(),
                    catchupProgress = if (home) store.archiveResumes() else emptyList(),
                    films = if (home || discover) store.library("movie", limit = 18) else emptyList(),
                    series = if (home || discover) store.library("series", limit = 18) else emptyList(),
                    savedIds = if (home || discover || myList || catalogue && !guide && !live) store.savedIds() else emptySet(),
                    myList = if (myList) store.myList() else emptyList(),
                    followed = followed,
                    following = if ((myList || discover) && followed.isNotEmpty()) store.programmeSearch("", "following", now) else emptyList(),
                    tonight = highlights.tonight, catchup = highlights.catchup, soon = highlights.soon,
                    expiring = highlights.expiring, suggestions = if (discover) store.suggestions() else emptyList(),
                    searchChannels = if (unifiedSearch) store.namedChannels(filters.search, 24) else emptyList(),
                    collections = collections,
                    programmes = programmes, guideBuffer = GuideBuffer(), homeProgrammes = store.guide(nowPlayingChannels, now, now + 1),
                    programmeResults = results, loading = false)
            }
            pendingGuideChannel = null
            if (BuildConfig.IS_FIRE_TV && groupOrigin == null && result.section == Section.Guide && requested.filters.favourites && target == null &&
                !result.filters.favourites && result.categories.isNotEmpty() && guideDefaults().favourites) {
                saveGuideFilters(result.filters)
            }
            guidePrefetchJob?.cancel()
            guideRevision = if (result.section == Section.Guide) revision else -1L
            val retainBuffer = result.section == Section.Guide &&
                (if (BuildConfig.IS_FIRE_TV) requested.items === result.items else requested.items == result.items)
            if (retainBuffer) changedSchedules.addAll(state.value.guideBuffer.rows.keys) else latestViewport = null
            mutableState.update { current -> result.copy(detail = current.detail, episodes = current.episodes,
                detailsLoading = current.detailsLoading, message = current.message,
                guideBuffer = if (retainBuffer) current.guideBuffer else GuideBuffer()) }
            loadNearbyGuide()
        }
    }
    fun favourite(channel: Channel) { viewModelScope.launch {
        try {
            val saved = favouriteLock.withLock {
                val before = state.value
                val updateHeart = BuildConfig.IS_FIRE_TV && canUpdateHeart(before)
                val (added, updated) = withContext(Dispatchers.IO) {
                    val store = repository.store
                    store.toggleFavourite(channel)
                    val added = store.item(channel.id)?.favourite == true
                    val update = if (updateHeart) {
                        // The browser can highlight a channel outside the loaded guide rows.
                        val index = before.items.indexOfFirst { it.id == channel.id }
                        val items = if (index < 0) before.items else before.items.toMutableList().apply {
                            this[index] = this[index].copy(favourite = added)
                        }
                        items to store.favourites()
                    } else null
                    added to update
                }
                if (updated != null && canUpdateHeart(before)) {
                    mutableState.update { it.copy(items = updated.first, favourites = updated.second) }
                } else repository.changed()
                added
            }
            mutableFavouriteFeedback.emit("${channel.name} ${if (saved) "added to favourites" else "removed from favourites"}")
        } catch (_: Exception) { message("This favourite could not be saved. Please try again.") }
    } }
    // A heart doesn't change membership in a normal guide. Use the normal reload if a filter, page
    // or provider changed during the write, or if removing a channel will shorten the favourites list.
    private fun canUpdateHeart(before: LibraryState): Boolean {
        val current = state.value
        return current.section == Section.Guide && !current.filters.favourites && !current.loading &&
            current.items === before.items && current.filters == before.filters && guideRevision == repository.changes.value &&
            loadJob?.isActive != true && guidePageJob?.isActive != true
    }
    fun removeFavourite(id: String) { viewModelScope.launch(Dispatchers.IO) { repository.store.removeFavourite(id); repository.changed() } }
    internal suspend fun saveTvFavourites(changes: FireTvFavouriteChanges, show: Boolean, source: String): String? {
        val first = withContext(Dispatchers.IO) {
            favouriteLock.withLock { repository.store.applyTvFavourites(changes, source) }
        }
        if (show && first != null) {
            val base = if (state.value.section == Section.Guide) state.value.filters else Filters()
            val next = base.copy(favourites = true, source = source, search = "", catchup = false, limit = 120)
            saveGuideFilters(next)
            openGuideAt(System.currentTimeMillis() / GuideHour * GuideHour, next, first)
        }
        if (changes.add.isNotEmpty() || changes.remove.isNotEmpty()) repository.changed()
        return first
    }
    fun orderFavourites(ids: List<String>) { viewModelScope.launch(Dispatchers.IO) {
        try { repository.store.orderFavourites(ids); repository.changed() } catch (_: IllegalArgumentException) { message("Your favourites changed. Reopen the list and try again.") }
    } }
    fun refreshRatings() { viewModelScope.launch { repository.ratings.update() } }
    fun refresh(source: Source) { requestRefresh(getApplication(), source.id); message("Refresh queued. You can keep browsing.") }
    fun changePlexProfile(id: String, connection: Connection, done: () -> Unit) {
        viewModelScope.launch {
            try {
                val sourceId = withContext(Dispatchers.IO) { repository.plex.changeProfile(id, connection) }
                done()
                requestRefresh(getApplication(), sourceId)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                message((error as? PlexFailure)?.userMessage ?: "Couldn’t switch Plex users. Try again.")
            }
        }
    }
    fun saveSource(id: String, name: String, type: String, connection: Connection, done: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.store.saveSource(id, name, type, connection) }
                repository.changed(); done(); requestRefresh(getApplication(), id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message(if (type == "plex") "Plex could not be saved. Check your connection and try again."
                    else "Check the provider name, HTTP(S) address, username and password.")
            }
        }
    }
    fun deleteSource(source: Source) { viewModelScope.launch(Dispatchers.IO) {
        reminders.cancelSource(source.id)
        if (source.type == "plex") repository.forgetPlex(source.id) else repository.store.deleteSource(source.id)
        repository.changed()
    } }
    private fun editLibrary(failure: String, action: LibraryStore.() -> String) {
        viewModelScope.launch {
            try {
                val feedback = withContext(Dispatchers.IO) { repository.store.action() }
                repository.changed()
                if (feedback.isNotEmpty()) message(feedback)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message(failure) }
        }
    }
    fun separate(item: Channel, separate: Boolean) {
        closeDetails()
        editLibrary("Could not change these versions.") {
            setSeparated(item, separate)
            if (separate) "Versions separated" else "Automatic matching restored"
        }
    }
    fun toggleSaved(item: Channel) = editLibrary("Could not update My List.") {
        if (this.toggleSaved(item)) "Added to My List" else "Removed from My List"
    }
    fun follow(title: String) = editLibrary("Could not update this programme.") {
        if (toggleFollow(title, reminders)) "Following $title" else "Stopped following $title"
    }
    suspend fun collectionChannels(query: String): List<Channel> = withContext(Dispatchers.IO) {
        repository.store.namedChannels(query, 120)
    }
    fun saveCollection(name: String, channels: List<Channel>, id: String = "") =
        editLibrary("Could not save this collection. Choose a unique name and check your channels.") {
            this.saveCollection(name, channels, id)
            "Collection saved"
        }
    fun deleteCollection(id: String) {
        if (state.value.filters.collection == id) filter { it.copy(collection = "") }
        editLibrary("Could not delete this collection.") { this.deleteCollection(id); "Collection deleted" }
    }
    fun toggleReminder(channel: Channel, programme: Programme, created: () -> Unit = {}) { viewModelScope.launch {
        try {
            val saved = withContext(Dispatchers.IO) {
                val existing = repository.store.reminders().firstOrNull { it.matches(channel, programme) }
                if (existing != null) { reminders.dismiss(existing.id); false } else { reminders.save(channel, programme); true }
            }
            message(if (saved) "Reminder set · 2 minutes before the programme." else "Reminder removed.")
            if (saved) created()
        } catch (_: Exception) { message("The reminder could not be saved. Check that this programme has not already started.") }
    } }
    fun dismissReminder(id: String) { viewModelScope.launch(Dispatchers.IO) { reminders.dismiss(id) } }
    fun seenReminder(id: String) { viewModelScope.launch(Dispatchers.IO) { reminders.shown(id) } }
    fun watchReminder(id: String, play: (Channel) -> Unit) { viewModelScope.launch {
        try {
            val channel = withContext(Dispatchers.IO) {
                val reminder = repository.store.reminder(id)?.takeIf { !it.dismissed && it.end > System.currentTimeMillis() }
                val target = reminder?.let { repository.store.reminderChannel(it) }
                if (target != null) reminders.dismiss(id)
                else if (BuildConfig.IS_FIRE_TV && reminder != null) reminders.shown(id)
                target
            }
            if (channel != null) play(channel) else message("This programme has ended or its channel is unavailable. Try refreshing the provider.")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message("This reminder could not be opened. Try choosing the channel in the guide.")
        }
    } }
    fun details(item: Channel) {
        detailsJob?.cancel()
        mutableState.update { it.copy(detail = item, episodes = emptyList(), detailsLoading = true) }
        detailsJob = viewModelScope.launch {
            try {
                val store = repository.store
                if (item.type == "series") {
                    val cached = withContext(Dispatchers.IO) { store.episodes(item.id) }
                    mutableState.update { if (it.detail?.id == item.id) it.copy(episodes = cached) else it }
                }
                val versions = if (item.type == "series") item.versions else listOf(item.versions.first { it.id == item.id })
                var successes = 0
                val publish = Mutex()
                coroutineScope {
                    // Plex and IPTV may have complementary seasons. Load each provider independently
                    // so a slow or unavailable copy does not block the playable one.
                    versions.groupBy { it.sourceId }.values.forEach { provider ->
                        launch {
                            for (copy in provider) {
                                try {
                                    repository.details(copy)
                                    successes++
                                    publish.withLock {
                                        val episodes = if (item.type == "series") withContext(Dispatchers.IO) { store.episodes(item.id) } else emptyList()
                                        mutableState.update { if (it.detail?.id == item.id) it.copy(episodes = episodes) else it }
                                    }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { /* Retain the previous metadata and other provider's episodes. */ }
                            }
                        }
                    }
                }
                val refreshed = withContext(Dispatchers.IO) { store.combinedItem(item) }
                mutableState.update { current ->
                    if (current.detail?.id != item.id) current
                    else current.copy(detail = refreshed, detailsLoading = false, episodes = if (refreshed == null) emptyList() else current.episodes,
                        message = if (successes == 0) "Could not refresh details. Check the provider connection." else current.message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.update { it.copy(detailsLoading = false, message = "Details could not be refreshed. Check your connection. Saved episodes are still available.") }
            }
        }
    }
    fun closeDetails() { detailsJob?.cancel(); mutableState.update { it.copy(detail = null, episodes = emptyList(), detailsLoading = false) } }
}
