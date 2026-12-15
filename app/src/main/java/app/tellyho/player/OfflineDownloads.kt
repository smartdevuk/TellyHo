package app.tellyho.player

import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal fun interface OfflineDownloadHost { fun finishIfIdle() }

internal class TransferEstimate {
    private var startedAt = -1L
    private var initialBytes = 0L
    private var lastBytes = 0L

    fun secondsRemaining(bytes: Long, totalBytes: Long, now: Long = SystemClock.elapsedRealtime()): Long {
        if (startedAt < 0 || bytes < lastBytes) {
            startedAt = now
            initialBytes = bytes
        }
        lastBytes = bytes
        val elapsed = now - startedAt
        val transferred = bytes - initialBytes
        if (elapsed < 3_000 || transferred <= 0 || totalBytes <= bytes) return 0
        return kotlin.math.ceil((totalBytes - bytes).toDouble() / transferred * elapsed / 1000).toLong()
    }
}

@OptIn(UnstableApi::class)
class OfflineDownloads internal constructor(
    private val context: Context,
    private val repository: LibraryRepository,
    internal val store: OfflineStore = OfflineStore(context, repository.secrets),
    internal val directory: File = File(context.filesDir, "offline"),
    private val serviceLauncher: (() -> Unit)? = null,
    private val networkReady: ((Boolean) -> Boolean)? = null,
    private val transferFactory: ((File, Long, Long) -> OfflineTransferTask)? = null,
    private val artworkGenerator: (File, File, String) -> Boolean = { video, image, poster -> OfflineArtwork.generate(video, image, poster) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        showStorageFailure()
        synchronized(gate) { service }?.finishIfIdle()
    })
    private val cancellationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val gate = Any()
    private val initialized = CompletableDeferred<Unit>()
    private val shutdown = CompletableDeferred<Unit>()
    private val mutable = MutableStateFlow(OfflineState(wifiOnly = repository.preferences.getBoolean("offlineWifiOnly", true)))
    val state = mutable.asStateFlow()
    private var streaming = false
    private var streamGeneration = 0L
    private var playbackConnections = 0
    private var transfer: OfflineTransferTask? = null
    private var transferId: String? = null
    private var estimatedSeconds = 0L
    private var transferFinished: CompletableDeferred<Unit>? = null
    private var artworkInProgress = false
    private var service: OfflineDownloadHost? = null
    private var runner: Job? = null
    @Volatile private var closed = false
    private val pendingPause = mutableSetOf<String>()
    private val removing = mutableSetOf<String>()

    init {
        scope.launch {
            try {
                check(directory.isDirectory || directory.mkdirs())
                store.recoverInterrupted()
                store.all().filter { it.status == OfflineStatus.Ready }.forEach { item ->
                    if (!isReadyFile(item)) store.status(item.id, OfflineStatus.Failed, "The saved file is missing or incomplete. Download it again.")
                }
                purgeRevokedMedia()
                publish()
                initialized.complete(Unit)
            } catch (_: Exception) {
                mutable.update { it.copy(message = "Offline storage could not be opened. Check the device’s free space.") }
                initialized.completeExceptionally(IOException("Offline storage is unavailable."))
            }
        }
        scope.launch {
            initialized.await()
            repository.changes.collect { if (store.hasPlex()) purgeRevokedMedia() }
        }
    }

    private fun permitted(item: OfflineItem): Boolean = !item.plex ||
        (repository.store.source(item.sourceId)?.type == "plex" && repository.plex.retainsDownload(item) &&
            item.matchesMedia(repository.store.item(item.mediaId)))

    private fun purgeRevokedMedia() {
        val revoked = store.all().filter { it.plex && !permitted(it) }
        if (revoked.isEmpty()) return
        val ids = revoked.mapTo(mutableSetOf()) { it.id }
        mutable.update { it.copy(items = it.items.filterNot { item -> item.id in ids }) }
        revoked.forEach { remove(it.id) }
    }

    internal suspend fun awaitInitialized() { initialized.await() }
    fun item(id: String): OfflineItem? = state.value.items.firstOrNull { it.id == id }
    fun readyFile(id: String): File? = item(id)?.takeIf { it.status == OfflineStatus.Ready && isReadyFile(it) }?.let { videoFile(it) }
    suspend fun readyItem(id: String): Pair<OfflineItem, File>? = withContext(Dispatchers.IO) {
        initialized.await()
        val item = store.record(id)?.item ?: return@withContext null
        if (item.status != OfflineStatus.Ready || !permitted(item)) return@withContext null
        if (!isReadyFile(item)) {
            store.status(id, OfflineStatus.Failed, "The saved file is missing or incomplete. Download it again."); publish()
            return@withContext null
        }
        val latest = if (item.isVod) runCatching { repository.store.item(item.mediaId) }.getOrNull() else null
        val local = if (latest != null && item.matchesMedia(latest) && latest.updatedAt > item.positionUpdatedAt)
            item.copy(position = latest.position.coerceIn(0L, item.duration), positionUpdatedAt = latest.updatedAt) else item
        withArtwork(local) to videoFile(item)
    }

    suspend fun enqueue(channel: Channel, programme: Programme, initialPosition: Long = 0L): OfflineItem = withContext(Dispatchers.IO) {
        initialized.await()
        val result = operations.withLock {
            val source = repository.store.source(channel.sourceId)
            require(canDownloadOffline(channel, programme, source)) { "Only finished programmes available on Xtream catch-up can be downloaded." }
            val id = offlineId(channel, programme)
            check(synchronized(gate) { id !in removing }) { "Wait for this download to finish being removed." }
            val existing = store.record(id)?.item
            if (existing != null) {
                if (existing.status in listOf(OfflineStatus.Paused, OfflineStatus.Failed)) {
                    store.status(id, OfflineStatus.Queued)
                    synchronized(gate) { pendingPause.remove(id) }
                }
                store.record(id)!!.item
            } else {
                require(directory.usableSpace > ReserveBytes) { "Free at least 256 MB of storage before downloading." }
                val (url, offset) = repository.playbackUrl(channel, programme)
                store.save(OfflineItem(id, channel.sourceId, channel.key, channel.epg, channel.name, programme.title,
                    programme.start, programme.end, programme.description, offset,
                    position = initialPosition.coerceIn(0L, programme.duration)), url, posterUrl = programme.poster)
            }
        }
        publish()
        if (result.status != OfflineStatus.Ready) launchService()
        result
    }

    suspend fun enqueue(item: Channel): OfflineItem = withContext(Dispatchers.IO) {
        initialized.await()
        val result = operations.withLock {
            val source = repository.store.source(item.sourceId)
            val media = repository.store.item(item.id)
            if (source == null || media == null || !canDownloadOffline(media, source) ||
                media.type != item.type || media.key != item.key || media.name != item.name) {
                throw OfflineTransferException("This version isn’t available to download. Try another source.")
            }
            val id = offlineId(media)
            if (synchronized(gate) { id in removing }) throw OfflineTransferException("The previous download is still being removed.")
            val existing = store.record(id)?.item
            if (existing != null) {
                if (!existing.matchesMedia(media)) throw OfflineTransferException("Remove the older version from Offline before downloading this title.")
                if (existing.status in listOf(OfflineStatus.Paused, OfflineStatus.Failed)) {
                    store.status(id, OfflineStatus.Queued)
                    synchronized(gate) { pendingPause.remove(id) }
                }
                store.record(id)!!.item
            } else {
                if (directory.usableSpace <= ReserveBytes) throw OfflineTransferException("Free at least 256 MB of storage before downloading.")
                val parent = if (media.type == "episode") repository.store.item(media.parentId) else null
                if (media.type == "episode" && (parent == null || !parent.available || parent.sourceId != source.id)) {
                    throw OfflineTransferException("Refresh this series before downloading an episode.")
                }
                val label = if (parent != null) "S${media.season} E${media.episode} · ${parent.name}" else
                    listOf("Film", media.year, media.quality).filter(String::isNotBlank).joinToString(" · ")
                val duration = media.duration.takeIf { it > 0 } ?: media.progressDuration.coerceIn(0L, 86_400_000L)
                // Resolve credentials from the current account only when this queue entry actually starts.
                store.save(OfflineItem(id, media.sourceId, media.key, "", label, media.name, 0L, duration, media.description,
                    position = media.position, positionUpdatedAt = media.updatedAt, mediaId = media.id, mediaType = media.type,
                    plex = source.type == "plex"), "", posterUrl = media.logo.ifBlank { parent?.logo.orEmpty() })
            }
        }
        publish()
        if (result.status != OfflineStatus.Ready) launchService()
        result
    }

    fun pause(id: String) {
        val active = synchronized(gate) { pendingPause.add(id); transfer.takeIf { transferId == id } }
        cancelTransfer(active)
        scope.launch {
            initialized.await()
            operations.withLock {
                if (synchronized(gate) { id in pendingPause } && store.record(id)?.item?.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading)) {
                    store.status(id, OfflineStatus.Paused)
                }
            }
            publish()
        }
    }

    fun resume(id: String) {
        synchronized(gate) { pendingPause.remove(id) }
        scope.launch {
            initialized.await()
            operations.withLock {
                val saved = store.record(id)?.item ?: return@withLock
                val interruptedWrite = saved.status == OfflineStatus.Downloading && item(id)?.status == OfflineStatus.Paused && synchronized(gate) { transferId != id }
                if ((saved.status in listOf(OfflineStatus.Paused, OfflineStatus.Failed, OfflineStatus.Queued) || interruptedWrite) && synchronized(gate) { id !in removing && id !in pendingPause }) {
                    store.status(id, OfflineStatus.Queued)
                }
            }
            publish(); launchService()
        }
    }

    fun remove(id: String) {
        val active = synchronized(gate) { removing.add(id); pendingPause.add(id); transfer.takeIf { transferId == id } }
        cancelTransfer(active)
        scope.launch {
            initialized.await()
            operations.withLock { store.status(id, OfflineStatus.Paused) }
            val completion = synchronized(gate) { transferFinished.takeIf { transferId == id } }
            completion?.await()
            operations.withLock {
                if (validId(id)) {
                    val ownFiles = listOf("part", "ts", "video", "jpg", "tmp").map { file(id, it) }
                    if (ownFiles.map { !it.exists() || it.delete() }.all { it }) store.remove(id)
                    else store.status(id, OfflineStatus.Failed, "This file could not be removed. Try again.")
                }
                synchronized(gate) { removing.remove(id); pendingPause.remove(id) }
            }
            publish()
        }
    }

    fun saveProgress(id: String, position: Long) {
        val whenWatched = System.currentTimeMillis()
        // Capture the copy before a subsequent Remove can delete the record and its media.
        val copy = item(id)
        scope.launch {
            initialized.await()
            val saved = copy ?: store.record(id)?.item ?: return@launch
            store.progress(id, position, whenWatched)
            // Local playback still works when the source is removed or the library is unavailable.
            val changed = runCatching {
                if (saved.isVod) repository.store.saveOfflineMedia(saved, position, whenWatched)
                else repository.store.saveOfflineArchive(saved, position, whenWatched)
            }.getOrDefault(false)
            if (changed) {
                repository.changed()
            }
            publish()
        }
    }

    internal fun saveVodPosition(item: Channel, position: Long, duration: Long) {
        if (item.type != "movie" && item.type != "episode") return
        val saved = state.value.items.firstOrNull { it.matchesMedia(item) } ?: return
        val updated = System.currentTimeMillis()
        scope.launch {
            store.progress(saved.id, if (duration > 0 && position >= duration && saved.duration > 0) saved.duration else position, updated)
            publish()
        }
    }

    internal fun saveStreamPosition(channel: Channel, programme: Programme, position: Long, updatedAt: Long) {
        if (channel.sourceId != programme.sourceId || channel.epg != programme.epg || channel.type != "live") return
        scope.launch {
            initialized.await()
            if (state.value.items.isEmpty()) return@launch
            val id = offlineId(channel, programme)
            val copy = store.record(id)?.item ?: return@launch
            if (copy.title != programme.title || copy.epg != programme.epg || copy.positionUpdatedAt > updatedAt) return@launch
            store.progress(id, position, updatedAt)
            publish()
        }
    }
    fun prioritise(id: String) {
        scope.launch {
            initialized.await()
            operations.withLock { store.prioritise(id) }
            publish()
        }
    }

    // Read the local video and inspect its track headers. Never contact the provider or open a player.
    suspend fun checkFiles(): String = withContext(Dispatchers.IO) {
        initialized.await()
        val saved = store.all().filter { it.status == OfflineStatus.Ready }
        if (saved.isEmpty()) return@withContext "No saved programmes to check."
        val damaged = mutableListOf<String>()
        val uncertain = mutableListOf<String>()
        for (item in saved) {
            ensureActive()
            val video = videoFile(item)
            val complete = isReadyFile(item) && runCatching {
                if (item.isVod) OfflineVideo.verify(video, item.duration) else OfflineTransportStream.verify(video, item.duration - item.archiveOffset)
            }.isSuccess
            if (!complete) {
                damaged.add(item.title)
                continue
            }
            val hasBothTracks = runCatching {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(video.absolutePath)
                    val types = (0 until extractor.trackCount).mapNotNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.substringBefore('/')
                    }
                    "video" in types && "audio" in types
                } finally { extractor.release() }
            }.getOrDefault(false)
            if (!hasBothTracks) uncertain.add(item.title)
        }
        buildList {
            add("Video and audio tracks found in ${saved.size - damaged.size - uncertain.size} of ${saved.size} saved programmes.")
            if (damaged.isNotEmpty()) add("Missing or damaged files\n" + damaged.joinToString("\n"))
            if (uncertain.isNotEmpty()) add("Couldn’t confirm both tracks\n" + uncertain.joinToString("\n"))
            add("Play a few seconds before you travel to check the picture and sound on this device.")
        }.joinToString("\n\n")
    }
    fun setWifiOnly(value: Boolean) {
        repository.preferences.edit { putBoolean("offlineWifiOnly", value) }
        mutable.update { it.copy(wifiOnly = value) }
        if (!connectionReady()) cancelTransfer(synchronized(gate) { transfer })
        startDownloads()
    }
    fun startDownloads() { scope.launch { initialized.await(); publish(); if (state.value.items.any { it.status == OfflineStatus.Queued }) launchService() } }

    fun reserveStreaming() {
        val active = synchronized(gate) { streaming = true; streamGeneration++; transfer }
        mutable.update { it.copy(streaming = true) }
        cancelTransfer(active)
    }
    suspend fun awaitDownloadStopped() { synchronized(gate) { transferFinished }?.await() }
    fun releaseStreaming() {
        val stillOpen = synchronized(gate) { streaming = false; streamGeneration++; playbackConnections > 0 }
        mutable.update { it.copy(streaming = stillOpen) }
    }

    fun playbackHttpFactory(delegate: DataSource.Factory): DataSource.Factory = DataSource.Factory {
        val createdGeneration = synchronized(gate) { streamGeneration }
        val upstream = delegate.createDataSource()
        object : DataSource {
            private var opened = false
            override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
            override fun getUri() = upstream.uri
            override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
            override fun open(dataSpec: DataSpec): Long {
                synchronized(gate) {
                    if (closed || !streaming || createdGeneration != streamGeneration || transfer != null) throw IOException("Streaming is paused while the download connection closes.")
                    check(!opened)
                    opened = true; playbackConnections++
                }
                return try { upstream.open(dataSpec) } catch (error: Exception) { close(); throw error }
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)
            override fun close() {
                try { upstream.close() } finally {
                    val stillStreaming = synchronized(gate) { if (opened) { opened = false; playbackConnections-- }; streaming || playbackConnections > 0 }
                    mutable.update { it.copy(streaming = stillStreaming) }
                }
            }
        }
    }

    internal fun attachService(value: OfflineDownloadHost) {
        synchronized(gate) { service = value }
        startLoop()
    }
    internal fun detachService(value: OfflineDownloadHost) {
        val active = synchronized(gate) { if (service === value) service = null; transfer }
        cancelTransfer(active)
    }
    internal fun pauseAll(message: String = "") {
        synchronized(gate) { pendingPause.addAll(state.value.items.filter { it.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading) }.map { it.id }) }
        cancelTransfer(synchronized(gate) { transfer })
        scope.launch {
            initialized.await()
            operations.withLock {
                store.all().filter { it.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading) }.forEach { store.status(it.id, OfflineStatus.Paused, message) }
            }
            publish()
        }
    }
    internal fun needsService(): Boolean = synchronized(gate) { artworkInProgress } || state.value.items.any { it.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading) }
    internal fun isInitialized(): Boolean = initialized.isCompleted && !initialized.isCancelled

    private fun startLoop() {
        synchronized(gate) {
            if (closed || service == null || runner?.isActive == true) return
            runner = scope.launch {
                var storageFailed = false
                try {
                    initialized.await()
                    while (synchronized(gate) { service != null && !closed }) {
                        val next = store.nextQueued() ?: break
                        val blocked = synchronized(gate) { streaming || playbackConnections > 0 || next.item.id in pendingPause || next.item.id in removing }
                        if (blocked || !connectionReady()) { publish(); delay(1500); continue }
                        val prepared = prepare(next)
                        if (prepared != null) download(prepared)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    storageFailed = true
                    showStorageFailure()
                } finally {
                    val currentService = synchronized(gate) { runner = null; service }
                    if (!storageFailed) runCatching { publish() }.onFailure { storageFailed = true; showStorageFailure() }
                    if (!storageFailed && currentService != null && needsService() && !closed) startLoop() else currentService?.finishIfIdle()
                }
            }
        }
    }

    private fun prepare(record: OfflineRecord): OfflineRecord? {
        val item = record.item
        val source = repository.store.source(item.sourceId)
        if (source == null) {
            store.status(item.id, OfflineStatus.Failed, "This provider was removed. Saved programmes are still available.", OfflineStatus.Queued); publish(); return null
        }
        if (item.isVod) {
            val media = repository.store.item(item.mediaId)
            if (media == null || !item.matchesMedia(media) || !canDownloadOffline(media, source) || item.plex != (source.type == "plex")) {
                store.status(item.id, OfflineStatus.Failed, "This title is no longer available. Refresh your library.", OfflineStatus.Queued)
                publish()
                return null
            }
            return try {
                if (!item.plex) store.updateUrl(item.id, repository.playbackUrl(media, source = source).first)
                store.record(item.id)
            } catch (_: Exception) {
                store.status(item.id, OfflineStatus.Failed, "Check the provider connection and retry.", OfflineStatus.Queued)
                publish()
                null
            }
        }
        val channelId = repository.store.readableDatabase.rawQuery(
            "SELECT id FROM items WHERE sourceId=? AND type='live' AND key=? AND available=1", arrayOf(item.sourceId, item.channelKey)
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        val channel = channelId?.let(repository.store::item)
        val programme = Programme(item.sourceId, item.epg, item.title, item.start, item.end, item.description)
        if (channel == null || !canDownloadOffline(channel, programme, source)) {
            store.status(item.id, OfflineStatus.Failed, "This programme is no longer available on catch-up.", OfflineStatus.Queued); publish(); return null
        }
        return try {
            store.updateUrl(item.id, repository.playbackUrl(channel, programme).first)
            store.record(item.id)
        } catch (_: Exception) {
            store.status(item.id, OfflineStatus.Failed, "The provider connection could not be opened. Check its settings and try again.", OfflineStatus.Queued); publish(); null
        }
    }

    private suspend fun download(record: OfflineRecord) {
        val id = record.item.id
        val part = file(id, "part")
        val expected = record.item.duration - record.item.archiveOffset
        val task = transferFactory?.invoke(part, expected, ReserveBytes) ?: OfflineTransfer(part, expected, ReserveBytes,
            vod = record.item.isVod, plex = if (record.item.plex) repository.plex.download(record.item) { store.authorizeSection(id, it) } else null,
            userAgent = if (record.item.plex) "" else runCatching { repository.store.connection(record.item.sourceId).userAgent }.getOrDefault(""))
        val completion = CompletableDeferred<Unit>()
        val wake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TellyHo:OfflineDownload")
        val claimed = operations.withLock {
            synchronized(gate) {
                if (closed || service == null || streaming || playbackConnections != 0 || transfer != null || id in pendingPause || id in removing || store.nextQueued()?.item?.id != id) false
                else { store.status(id, OfflineStatus.Downloading); transfer = task; transferId = id; estimatedSeconds = 0L; transferFinished = completion; true }
            }
        }
        if (!claimed) return
        var nextSourceCheck = 0L
        var sourcePresent = true
        var completed = false
        val estimate = TransferEstimate()
        try {
            wake.acquire(10 * 60_000L)
            publish()
            val result = task.download(if (record.item.plex) "" else store.url(record), OfflineResume(record.item.totalBytes, record.etag, record.lastModified), onCheckpoint = { progress ->
                store.checkpoint(id, progress.bytes, progress.totalBytes, progress.etag, progress.lastModified)
                synchronized(gate) { estimatedSeconds = estimate.secondsRemaining(progress.bytes, progress.totalBytes) }
                if (!wake.isHeld) wake.acquire(10 * 60_000L)
                publish()
            }, shouldContinue = {
                if (System.currentTimeMillis() >= nextSourceCheck) {
                    sourcePresent = repository.store.source(record.item.sourceId) != null && permitted(record.item)
                    nextSourceCheck = System.currentTimeMillis() + 1500
                }
                synchronized(gate) { !closed && service != null && !streaming && id !in pendingPause && id !in removing } && connectionReady() && sourcePresent
            })
            operations.withLock {
                val mayFinish = synchronized(gate) { !closed && service != null && !streaming && id !in pendingPause && id !in removing }
                val pending = store.record(id)?.item
                if (mayFinish && pending?.status == OfflineStatus.Downloading && permitted(pending)) {
                    if (!part.renameTo(videoFile(record.item))) throw IOException("Could not save the finished download.")
                    synchronized(gate) { artworkInProgress = true }
                    try { store.complete(id, result.bytes, result.durationMs.takeIf { record.item.isVod }); completed = true }
                    catch (error: Exception) { synchronized(gate) { artworkInProgress = false }; throw error }
                } else if (pending?.status == OfflineStatus.Downloading) store.status(id, OfflineStatus.Queued)
            }
        } catch (error: OfflineTransferPaused) {
            val manuallyPaused = error.timedOut || synchronized(gate) { id in pendingPause || id in removing || service == null || closed }
            store.status(id, if (manuallyPaused) OfflineStatus.Paused else OfflineStatus.Queued,
                if (error.timedOut) "This long download was paused. Tap Resume to continue." else "", OfflineStatus.Downloading)
        } catch (error: OfflineTransferException) {
            store.status(id, OfflineStatus.Failed, error.message ?: "Download failed. Try again.", OfflineStatus.Downloading)
        } catch (_: Exception) {
            store.status(id, OfflineStatus.Failed, "The download could not be saved. Check free space and try again.", OfflineStatus.Downloading)
        } finally {
            runCatching { if (wake.isHeld) wake.release() }
            try {
                if (!completed) store.record(id)?.takeIf { it.item.status != OfflineStatus.Ready }?.let { current ->
                    val partial = file(id, "part")
                    store.checkpoint(id, partial.length(), if (partial.exists()) current.item.totalBytes else -1,
                        if (partial.exists()) current.etag else "", if (partial.exists()) current.lastModified else "")
                }
            } finally {
                synchronized(gate) { transfer = null; transferId = null; transferFinished = null }
                completion.complete(Unit)
            }
            if (completed) {
                try { publish() } finally { createArtwork(id) }
            } else publish()
        }
    }

    private suspend fun createArtwork(id: String) {
        try {
            runCatching {
                operations.withLock {
                    if (closed || synchronized(gate) { id in removing }) return@withLock
                    val record = store.record(id)?.takeIf { it.item.status == OfflineStatus.Ready && isReadyFile(it.item) } ?: return@withLock
                    if (directory.usableSpace <= ReserveBytes) return@withLock
                    val poster = runCatching { store.poster(record) }.getOrDefault("")
                    if (artworkGenerator(videoFile(record.item), file(id, "jpg"), poster)) {
                        store.artworkSaved(id)
                        publish()
                    }
                }
            }
        } finally {
            val host = synchronized(gate) { artworkInProgress = false; service }
            host?.finishIfIdle()
        }
    }

    private fun connectionReady(): Boolean {
        networkReady?.let { return it(state.value.wifiOnly) }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (!state.value.wifiOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
    private fun launchService() {
        if (closed) return
        try {
            if (serviceLauncher != null) serviceLauncher.invoke()
            else ContextCompat.startForegroundService(context, Intent(context, OfflineDownloadService::class.java).setAction(OfflineDownloadService.Start))
        } catch (_: IllegalStateException) { mutable.update { it.copy(message = "Open Offline and tap Start downloads to continue.") } }
        catch (_: SecurityException) { mutable.update { it.copy(message = "Android could not start the download. Open Offline and try again.") } }
    }
    private fun publish() {
        if (closed) return
        val items = store.all().filter { !it.plex || synchronized(gate) { it.id !in removing } }.map { item ->
            val withPicture = withArtwork(item)
            if (item.status != OfflineStatus.Downloading) withPicture else withPicture.copy(
                estimatedSeconds = synchronized(gate) { if (item.id == transferId) estimatedSeconds else 0L })
        }
        val streaming = synchronized(gate) { streaming || playbackConnections > 0 }
        val queued = items.any { it.status == OfflineStatus.Queued }
        val message = when {
            queued && streaming -> "Downloads are waiting while TV is streaming. Stop playback to continue."
            queued && !connectionReady() -> if (state.value.wifiOnly) "Waiting for an unmetered internet connection." else "Waiting for an internet connection."
            else -> ""
        }
        mutable.update { it.copy(items = items, freeBytes = directory.usableSpace,
            usedBytes = directory.listFiles()?.filter { file -> file.isFile && file.extension in listOf("ts", "part", "video", "jpg", "tmp") }?.sumOf { it.length() } ?: 0,
            streaming = streaming, message = message) }
    }
    private fun showStorageFailure() {
        if (closed) return
        val message = "Downloads paused because storage could not be updated. Check free space, then tap Resume."
        val active = synchronized(gate) {
            pendingPause.addAll(state.value.items.filter { it.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading) }.map { it.id })
            transferId?.let { pendingPause.add(it) }
            transfer
        }
        mutable.update { state -> state.copy(message = message, items = state.items.map { item ->
            if (item.status in listOf(OfflineStatus.Queued, OfflineStatus.Downloading)) item.copy(status = OfflineStatus.Paused, error = message) else item
        }) }
        cancelTransfer(active)
    }
    private fun validId(id: String) = id.matches(Regex("[a-f0-9]{64}"))
    internal fun file(id: String, extension: String): File { require(validId(id) && extension in listOf("ts", "part", "video", "jpg", "tmp")); return File(directory, "$id.$extension") }
    private fun withArtwork(item: OfflineItem): OfflineItem = item.copy(artworkPath =
        if (validId(item.id)) file(item.id, "jpg").takeIf { it.isFile && it.length() > 0 }?.absolutePath.orEmpty() else "")
    private fun videoFile(item: OfflineItem): File = file(item.id, if (item.isVod) "video" else "ts")
    private fun isReadyFile(item: OfflineItem): Boolean = validId(item.id) && videoFile(item).let { it.isFile && it.length() > 0 && it.length() == item.bytes }
    internal fun close() {
        val active = synchronized(gate) { if (closed) return; closed = true; streaming = false; streamGeneration++; transfer }
        cancellationScope.launch {
            try { active?.cancel(); scope.coroutineContext[Job]?.cancel(); scope.coroutineContext[Job]?.join(); store.close() }
            finally { shutdown.complete(Unit); cancellationScope.cancel() }
        }
    }
    internal suspend fun closeAndJoin() { close(); shutdown.await() }
    private fun cancelTransfer(active: OfflineTransferTask?) { if (active != null) cancellationScope.launch { active.cancel() } }

    companion object { const val ReserveBytes = 256L * 1024 * 1024 }
}
