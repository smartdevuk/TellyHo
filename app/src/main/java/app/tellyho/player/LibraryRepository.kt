package app.tellyho.player

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

class LibraryRepository internal constructor(context: Context, val secrets: Secrets = DeviceSecrets(),
                                             val store: LibraryStore = LibraryStore(context, secrets),
                                             plexTransport: PlexTransport = PlexTransport()) {
    internal val cache = context.cacheDir
    val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    val changes = MutableStateFlow(0L)
    internal val ratings = TitleRatings(this)
    internal val plex = PlexLibraryClient(this, plexTransport)
    private val refreshLock = Mutex()
    private val channelGuideLock = Mutex()
    private val channelGuideRetryAt = android.util.LruCache<Pair<String, String>, Long>(2048)
    private val refreshRetries = ConcurrentHashMap<String, Boolean>()
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun changed() { changes.update { it + 1 } }
    fun recordLive(id: String) {
        val watchedAt = System.currentTimeMillis()
        progressScope.launch { runCatching { store.recordLive(id, watchedAt) }.onSuccess { changed() } }
    }
    fun saveProgress(item: Channel, position: Long, duration: Long, complete: Boolean = false) {
        val updatedAt = System.currentTimeMillis()
        progressScope.launch { runCatching { store.progress(item, position, duration, updatedAt) }.onSuccess { changed() } }
        reportPlexProgress(item, position, duration, complete)
    }
    fun reportPlexProgress(item: Channel, position: Long, duration: Long, complete: Boolean = false) {
        if (!preferences.getBoolean("syncPlex", false)) return
        progressScope.launch { runCatching { plex.report(item, position, duration, complete) } }
    }
    fun forgetPlex(id: String) = plex.forget(id)
    private suspend fun refreshPlex(source: Source): Boolean {
        val task = currentCoroutineContext()
        return try {
            if (StatFs(cache.absolutePath).availableBytes <= 268_435_456) throw InsufficientImportSpace()
            plex.refresh(source) { task.ensureActive() }
            store.sourceState(source.id, "ready", syncedAt = System.currentTimeMillis())
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            store.clearStaging(source.id)
            if (error is PlexFailure && error.revoked) {
                forgetPlex(source.id)
            } else {
                if (error is PlexFailure && error.status in listOf(401, 403, 498)) plex.restrict(source.id)
                val message = when (error) {
                    is PlexFailure -> error.userMessage
                    is InsufficientImportSpace -> "Free up some storage and refresh Plex again."
                    is java.io.IOException -> PlexOffline
                    else -> PlexInvalid
                }
                refreshRetries[source.id] = error is java.io.IOException && error !is PlexFailure && error !is InsufficientImportSpace
                store.sourceState(source.id, "error", message)
            }
            false
        } finally { changed() }
    }
    suspend fun refresh(id: String): Boolean = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val source = store.source(id) ?: return@withLock true
            var catalogueUpdated = false
            var guideUpdated = false
            var timezone = source.timezone
            var stage = "Provider details"
            val issues = mutableListOf<Pair<String, Exception>>()
            val updated = mutableListOf<String>()
            refreshRetries[id] = false
            store.sourceState(id, "syncing")
            changed()
            if (source.type == "plex") return@withLock refreshPlex(source)
            try {
                if (StatFs(cache.absolutePath).availableBytes <= 268_435_456) throw InsufficientImportSpace()
                val connection = store.connection(id)
                val task = currentCoroutineContext()
                val client = ProviderClient(cache, connection.userAgent) { task.ensureActive() }
                val oldIds = store.keys(id)
                val batch = mutableListOf<Channel>()
                store.clearStaging(id)
                fun receive(item: Channel) {
                    task.ensureActive()
                    batch.add(item.copy(id = oldIds["${item.type}:${item.key}"] ?: item.id))
                    if (batch.size >= 400) { store.stage(batch); batch.clear() }
                }
                if (source.type == "xtream") {
                    stage = "Provider login"
                    timezone = client.authenticate(connection)
                    for ((type, label) in listOf("live" to "Live TV", "movie" to "Movies", "series" to "Series")) {
                        stage = label
                        batch.clear()
                        try {
                            client.catalogueSection(source, connection, type, ::receive)
                            task.ensureActive()
                            if (batch.isNotEmpty()) store.stage(batch)
                            store.commitCatalogue(id, setOf(type))
                            catalogueUpdated = true
                            updated.add(label)
                            changed()
                        } catch (error: Exception) {
                            if (error is CancellationException || error is SQLiteException || error is InsufficientImportSpace || providerRequiresCooldown(error)) throw error
                            store.clearStaging(id, type)
                            issues.add(label to error)
                        }
                    }
                } else {
                    stage = "Playlist"
                    val path = client.download(connection.address)
                    try { path.inputStream().use { PlaylistParsers.m3u(it, id, secrets, ::receive) } } finally { path.delete() }
                    task.ensureActive()
                    if (batch.isNotEmpty()) store.stage(batch)
                    store.commitCatalogue(id)
                    catalogueUpdated = true
                    updated.add("Playlist")
                    timezone = "UTC"
                }
                store.sourceState(id, "syncing", timezone = timezone)
                changed()
                stage = "Programme guide"
                try {
                    guideUpdated = refreshGuide(id, connection.guideUrls(source.type), client)
                    if (guideUpdated) updated.add("guide")
                } catch (error: Exception) {
                    if (error is CancellationException || error is SQLiteException || providerRequiresCooldown(error)) throw error
                    issues.add(stage to error)
                }
                extendFavouriteGuide(source, connection, client)
                if (issues.isEmpty()) {
                    if (source.type == "xtream") for (parent in store.seriesAwaitingEpisodes(id)) {
                        task.ensureActive()
                        try {
                            val episodes = client.episodes(parent, connection, oldIds)
                            task.ensureActive()
                            store.saveEpisodes(parent, episodes, extending = true)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { break } // Keep the cached run if this optional check fails.
                    }
                    store.sourceState(id, "ready", syncedAt = System.currentTimeMillis(), timezone = timezone)
                    true
                } else {
                    refreshRetries[id] = issues.any { providerRefreshCanRetry(it.second) }
                    val message = refreshIssueMessage(issues, updated)
                    store.sourceState(id, "error", message, syncedAt = System.currentTimeMillis().takeIf { catalogueUpdated || guideUpdated }, timezone = timezone)
                    false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                store.clearStaging(id)
                store.clearGuideStaging(id)
                issues.add(stage to error)
                refreshRetries[id] = providerRefreshCanRetry(error)
                store.sourceState(id, "error", refreshIssueMessage(issues, updated),
                    syncedAt = System.currentTimeMillis().takeIf { catalogueUpdated || guideUpdated }, timezone = timezone)
                false
            } finally { changed() }
        }
    }
    fun shouldRetryRefresh(id: String): Boolean = refreshRetries[id] == true
    private fun providerRequiresCooldown(error: Exception): Boolean = error is ProviderRequestException &&
        (error.httpStatus == 429 || error.retryAfterMillis > 10_000)
    private suspend fun extendFavouriteGuide(source: Source, connection: Connection, client: ProviderClient) {
        if (source.type != "xtream" || connection.epg.isNotBlank()) return
        val favourites = store.favourites().filter { it.sourceId == source.id }.mapNotNull { it.channel }
        val now = System.currentTimeMillis()
        extendChannels(connection, favourites, now, now + 7 * 86_400_000L, client)
    }
    suspend fun extendVisibleGuide(channels: List<Channel>, start: Long, end: Long,
                                   onUpdated: (Channel) -> Unit = { changed() }) = withContext(Dispatchers.IO) {
        if (end <= start) return@withContext
        for ((sourceId, visible) in channels.take(24).groupBy { it.sourceId }) {
            if (store.source(sourceId)?.type != "xtream") continue
            val connection = runCatching { store.connection(sourceId) }.getOrNull() ?: continue
            if (connection.epg.isBlank()) {
                try {
                    val task = currentCoroutineContext()
                    val client = ProviderClient(cache, connection.userAgent) { task.ensureActive() }
                    extendChannels(connection, visible, start, end, client, onUpdated)
                } catch (_: SQLiteException) {
                    // A low-storage device can keep browsing the guide already on disk.
                    return@withContext
                }
            }
        }
    }
    private suspend fun extendChannels(connection: Connection, channels: List<Channel>, start: Long, end: Long, client: ProviderClient,
                                       onUpdated: (Channel) -> Unit = { changed() }) {
        for (channel in channels.distinctBy { it.epg }) {
            if (channel.epg.isBlank() || !channel.available || channel.type != "live") continue
            channelGuideLock.withLock {
                currentCoroutineContext().ensureActive()
                val key = channel.sourceId to channel.key
                val now = System.currentTimeMillis()
                if ((channelGuideRetryAt.get(key) ?: 0L) > now || store.coversGuideWindow(channel, start, end)) return@withLock
                val programmes = try {
                    client.channelGuide(connection, channel, now)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    channelGuideRetryAt.put(key, now + 15 * 60_000L)
                    if (error is UnknownHostException || error is ConnectException || error is SocketTimeoutException || error is InsufficientImportSpace ||
                        (error is ProviderRequestException && (error.retryable || error.httpStatus in listOf(401, 403, 429)))) return
                    return@withLock
                }
                if (programmes.isNotEmpty()) {
                    store.supplementGuide(channel, programmes)
                    onUpdated(channel)
                }
                channelGuideRetryAt.put(key, now + 6 * 3_600_000L)
            }
        }
    }
    private suspend fun refreshGuide(id: String, urls: List<String>, client: ProviderClient): Boolean {
        if (urls.isEmpty()) return false
        val epgIds = store.epgIds(id)
        if (epgIds.isEmpty()) return false
        val history = store.guideHistoryDays(id)
        val task = currentCoroutineContext()
        store.clearGuideStaging(id)
        for ((index, url) in urls.withIndex()) {
            val generation = newId()
            try {
                val batch = mutableListOf<Programme>()
                client.readGuide(url) { input ->
                    PlaylistParsers.xmltv(input, id, epgIds, history) { programme ->
                        batch.add(programme)
                        if (batch.size >= 500) {
                            task.ensureActive()
                            store.stageGuide(batch, generation)
                            batch.clear()
                        }
                    }
                }
                task.ensureActive()
                if (batch.isNotEmpty()) store.stageGuide(batch, generation)
                store.commitGuide(id, generation, history)
                return true
            } catch (error: Exception) {
                if (error is CancellationException || error is SQLiteException || providerRequiresCooldown(error) || index == urls.lastIndex) throw error
            } finally { store.clearGuideStaging(id) }
        }
        return false
    }
    suspend fun details(item: Channel): Pair<Channel, List<Channel>> = withContext(Dispatchers.IO) {
        val task = currentCoroutineContext()
        if (store.source(item.sourceId)?.type == "plex") return@withContext plex.details(item) { task.ensureActive() }
        val connection = store.connection(item.sourceId)
        val client = ProviderClient(cache, connection.userAgent) { task.ensureActive() }
        if (item.type == "series") {
            val episodes = client.episodes(item, connection, store.keys(item.sourceId)) { if (it != item) store.updateDetails(it) }
            store.saveEpisodes(item, episodes)
            changed()
            item to store.episodes(item.id, combined = false)
        } else if (item.type == "movie") {
            val updated = client.filmDetails(item, connection)
            store.updateDetails(updated)
            changed()
            updated to emptyList()
        } else item to emptyList()
    }
    fun playbackUrl(item: Channel, programme: Programme? = null, position: Long = 0,
                    source: Source = store.source(item.sourceId) ?: error("This provider has been removed.")): Pair<String, Long> {
        require(source.id == item.sourceId)
        return when {
            source.type == "plex" -> plex.playbackUri(item) to 0L
            programme != null -> Catchup.url(store.connection(item.sourceId), source, item, programme, position)
            source.type == "m3u" -> secrets.decrypt(item.streamCipher) to 0L
            else -> store.connection(item.sourceId).stream(item) to 0L
        }
    }
}
