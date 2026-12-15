package app.tellyho.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Playing(val item: Channel, val programme: Programme? = null, val archiveOffset: Long = 0, val offlineId: String? = null)
enum class LoadingStage(val label: String) {
    Opening("Opening stream"), Connecting("Connecting to provider"), Offline("Opening download"),
    Buffering("Buffering"), Rebuffering("Refilling buffer"), Seeking("Finding your place"),
    Alternate("Trying another stream format"), Compatibility("Trying compatibility mode"), Retry("Retrying playback")
}
data class PlaybackState(val playing: Playing? = null, val fullscreen: Boolean = false, val guide: Boolean = false,
                         val position: Long = 0, val duration: Long = 0, val isPlaying: Boolean = false, val buffering: Boolean = false,
                         val error: String = "", val next: Channel? = null, val playWhenReady: Boolean = false,
                         val holdingDoubleSpeed: Boolean = false, val errorDetails: String = "",
                         val canRetryCompatibility: Boolean = false, val compatibilityMode: Boolean = false,
                         val tracks: Tracks = Tracks.EMPTY, val loadingStage: LoadingStage? = null,
                         val recoveryDetails: List<String> = emptyList(), val alternatives: List<Channel> = emptyList()) {
    val canEnterPictureInPicture: Boolean get() = playing != null && playWhenReady && error.isBlank() && (isPlaying || buffering)
}

@OptIn(UnstableApi::class)
class Playback(context: Context, private val repository: LibraryRepository) {
    private val offline = (context.applicationContext as TellyHoApplication).offline
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(PlaybackState())
    val state = mutable.asStateFlow()
    private val decoders = PlaybackDecoders(context)
    private val http = DefaultHttpDataSource.Factory().setUserAgent("TellyHo/${BuildConfig.VERSION_NAME} Android").setConnectTimeoutMs(15_000).setReadTimeoutMs(30_000).setAllowCrossProtocolRedirects(true)
    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(decoders)
        .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, offline.playbackHttpFactory(http)), DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)))
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 60_000, 1500, 4000).setTargetBufferBytes(64 * 1024 * 1024).build())
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true).build()
    private var request = 0L
    private var recordOnPlayback: String? = null
    internal val tvHistory = if (BuildConfig.IS_FIRE_TV) FireTvHistory(scope,
        { FireTvRemoteSettings.load(repository.preferences).historyDelaySeconds }, repository::recordLive,
        onConfirmed = repository::rememberTvChannel) else null
    private var lastSaved = 0L
    private var liveFallbackAllowed = false
    private var liveFallbackUsed = false
    private var hasBeenReady = false
    private val saves = (context.applicationContext as TellyHoApplication).backgroundScope
    private var originalLive: Channel? = null
    private var allowAnother = true
    private val triedLiveVersions = mutableSetOf<String>()
    private var rememberAlternative = false
    private var playOnOpen = true
    private var playbackAllowed = true
    private var speedBeforeHold: PlaybackParameters? = null
    private var streamingTracks: TrackSelectionParameters? = null

    // A download starts with captions off, even if a previous file had a default or forced track.
    private fun startOfflineSubtitlesOff() {
        if (streamingTracks == null) streamingTracks = player.trackSelectionParameters
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    private fun restoreStreamingSubtitles() {
        val saved = streamingTracks ?: return
        streamingTracks = null
        val tracks = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, C.TRACK_TYPE_TEXT in saved.disabledTrackTypes)
        saved.overrides.values.filter { it.type == C.TRACK_TYPE_TEXT }.forEach { tracks.addOverride(it) }
        player.trackSelectionParameters = tracks.build()
    }
    init {
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (state.value.playing != null && player.currentMediaItem?.mediaId == state.value.playing?.item?.id) {
                    mutable.update { it.copy(tracks = tracks,
                        loadingStage = if (!tracks.isEmpty && it.loadingStage == LoadingStage.Connecting) LoadingStage.Buffering else it.loadingStage) }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                mutable.update { it.copy(isPlaying = isPlaying) }
                if (tvHistory != null) {
                    val current = state.value.playing
                    tvHistory.playing(current?.item?.id?.takeIf {
                        isPlaying && current.item.type == "live" && current.programme == null &&
                            current.offlineId == null && it == player.currentMediaItem?.mediaId
                    })
                    return
                }
                val channelId = recordOnPlayback ?: return
                if (isPlaying && channelId == player.currentMediaItem?.mediaId) {
                    recordOnPlayback = null
                    repository.recordLive(channelId)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) endDoubleSpeed()
                mutable.update { it.copy(playWhenReady = playWhenReady) }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) mutable.update {
                    it.copy(buffering = true, loadingStage = it.loadingStage ?: if (hasBeenReady) LoadingStage.Rebuffering else LoadingStage.Buffering)
                }
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    if (playbackState == Player.STATE_READY && rememberAlternative) {
                        rememberAlternative = false
                        val original = originalLive
                        val replacement = state.value.playing?.item
                        if (original != null && replacement != null) rememberVersion(original, replacement)
                    }
                    hasBeenReady = true
                    mutable.update { it.copy(buffering = false, loadingStage = null, alternatives = emptyList()) }
                }
                if (playbackState == Player.STATE_ENDED) {
                    endDoubleSpeed()
                    val current = state.value.playing ?: return
                    if (current.item.type == "live" && current.programme == null && current.offlineId == null) {
                        if (!playbackAllowed || player.currentMediaItem?.mediaId != current.item.id) return
                        mutable.update { it.copy(error = "The live stream ended.", errorDetails = "The provider stopped sending live TV.", isPlaying = false) }
                        offerAlternative(allowAutomatic = true)
                    } else completed()
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                endDoubleSpeed()
                if (!playbackAllowed || state.value.playing == null) return
                val media = player.currentMediaItem ?: return
                if (media.mediaId != state.value.playing?.item?.id) return
                val uri = media.localConfiguration?.uri?.toString().orEmpty()
                val failure = playbackFailure(error)
                if (liveFallbackAllowed && !liveFallbackUsed && uri.endsWith(".m3u8") && failure.canTryLiveTransport) {
                    liveFallbackUsed = true
                    val fallback = media.buildUpon().setUri(uri.removeSuffix(".m3u8") + ".ts").build()
                    recover(media, LoadingStage.Alternate, "Live stream (HLS) · " + failure.details) {
                        player.stop()
                        player.setMediaItem(fallback)
                        player.prepare()
                    }
                    return
                }
                if (failure.canTryCompatibility && !decoders.compatibilityMode && repository.preferences.getBoolean("autoCompatibility", true)) {
                    recover(media, LoadingStage.Compatibility, "Standard playback · " + failure.details) { retryCompatibility() }
                    return
                }
                val plexFailure = generateSequence<Throwable>(error) { it.cause }.take(12).filterIsInstance<PlexFailure>().firstOrNull()
                val message = plexFailure?.userMessage ?: if (state.value.playing?.offlineId != null && failure.canTryLiveTransport)
                    "This download could not be read. Download another copy when you’re connected." else failure.message
                mutable.update { it.copy(error = message, errorDetails = failure.details, loadingStage = null,
                    canRetryCompatibility = failure.canTryCompatibility && !decoders.compatibilityMode, buffering = false) }
                offerAlternative(allowAutomatic = failure.canTryCompatibility || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES || "HTTP 404" in failure.details)
            }
        })
        scope.launch {
            while (true) {
                delay(1000)
                val playing = state.value.playing ?: continue
                val position = (player.currentPosition.coerceAtLeast(0) + playing.archiveOffset).coerceAtLeast(0)
                val duration = playing.programme?.duration ?: player.duration.takeIf { it > 0 } ?: playing.item.duration
                mutable.update { it.copy(position = position, duration = duration.coerceAtLeast(0)) }
                if ((playing.item.type != "live" || playing.programme != null) && System.currentTimeMillis() - lastSaved >= 10_000 && player.isPlaying) saveProgress()
            }
        }
    }
    // Media3 delivers the error before STATE_IDLE. Let that transition finish before preparing again.
    private fun recover(media: MediaItem, stage: LoadingStage, detail: String, prepare: () -> Unit) {
        val serial = request
        mutable.update { it.copy(buffering = true, loadingStage = stage, error = "", errorDetails = "",
            canRetryCompatibility = false, recoveryDetails = (it.recoveryDetails + detail).takeLast(2)) }
        scope.launch(Dispatchers.Main) {
            if (serial != request || !playbackAllowed || player.currentMediaItem != media || state.value.loadingStage != stage) return@launch
            prepare()
        }
    }
    private fun rememberVersion(original: Channel, replacement: Channel) {
        repository.preferences.edit().putString("channelVersion:${original.id}", replacement.id).apply()
    }

    internal fun checkSlowChannel(id: String) {
        val state = state.value
        if (state.buffering && state.playing?.item?.id == id && state.playing.item.type == "live" && state.alternatives.isEmpty()) {
            offerAlternative(allowAutomatic = false, slow = true)
        }
    }

    private fun offerAlternative(allowAutomatic: Boolean, slow: Boolean = false) {
        val current = state.value.playing ?: return
        if (current.programme != null || current.offlineId != null) return
        val serial = request
        val live = current.item.type == "live"
        scope.launch(Dispatchers.Main) {
            val options = if (live) withContext(Dispatchers.IO) {
                runCatching { repository.store.channelAlternatives(current.item) }.getOrDefault(emptyList())
            } else current.item.versions.filter { it.id != current.item.id && it.available }
            if (serial != request || !playbackAllowed || state.value.playing?.item?.id != current.item.id) return@launch
            if (slow && !state.value.buffering || !slow && state.value.error.isBlank()) return@launch
            if (live) triedLiveVersions.add(current.item.id)
            val ranked = if (live) options.sortedBy { it.id in triedLiveVersions }.take(12) else options
            if (ranked.isEmpty()) return@launch
            mutable.update { it.copy(alternatives = ranked) }
            if (live && allowAutomatic && allowAnother && player.playWhenReady && repository.preferences.getBoolean("autoAlternative", false)) {
                tryVersion(ranked.first(), false)
            }
        }
    }

    internal fun versionSources(): List<Source> = repository.store.sources()

    fun tryVersion(option: Channel, remember: Boolean) {
        val current = state.value.playing ?: return
        if (!playbackAllowed || current.programme != null || current.offlineId != null || option !in state.value.alternatives) return
        if (state.value.error.isBlank() && !(state.value.buffering && current.item.type == "live")) return
        val first = originalLive
        startItem(if (current.item.type == "live") option else option.copy(copies = current.item.versions), null, true,
            original = first, alternative = true, remember = remember)
    }

    fun play(item: Channel, programme: Programme? = null, resume: Boolean = true) {
        if (!playbackAllowed) return
        if (programme == null && (item.type == "movie" || item.type == "episode")) {
            val copy = offline.item(offlineId(item))
            if (copy?.status == OfflineStatus.Ready && copy.matchesMedia(item)) {
                playOffline(copy, resume)
                return
            }
        }
        if (programme != null) {
            val copy = offline.item(offlineId(item, programme))
            if (copy?.status == OfflineStatus.Ready && copy.title == programme.title && copy.epg == programme.epg) {
                playOffline(copy, resume)
                return
            }
        }
        startItem(item, programme, resume, original = item.takeIf { it.type == "live" && programme == null })
    }

    internal fun recall(channel: Channel) {
        if (!BuildConfig.IS_FIRE_TV || channel.type != "live" || !channel.available || !playbackAllowed) return
        startItem(channel, null, true, original = channel, exactVersion = true)
    }

    private fun startItem(requested: Channel, programme: Programme?, resume: Boolean, original: Channel?,
                          alternative: Boolean = false, remember: Boolean = false, exactVersion: Boolean = false) {
        originalLive = original
        allowAnother = !alternative
        if (!alternative) triedLiveVersions.clear()
        rememberAlternative = remember
        var item = requested
        if (!playbackAllowed) return
        endDoubleSpeed()
        saveProgress()
        val serial = ++request
        recordOnPlayback = null
        tvHistory?.reset()
        player.stop()
        player.clearMediaItems()
        restoreStreamingSubtitles()
        offline.reserveStreaming()
        liveFallbackAllowed = false
        liveFallbackUsed = false
        hasBeenReady = false
        playOnOpen = true
        decoders.compatibilityMode = false
        mutable.update { PlaybackState(playing = Playing(item, programme), fullscreen = true, guide = it.guide,
            duration = programme?.duration ?: item.duration, buffering = true, loadingStage = LoadingStage.Opening,
            playWhenReady = player.playWhenReady) }
        scope.launch {
            try {
                offline.awaitDownloadStopped()
                if (serial != request) return@launch
                val (url, offset, canFallback) = withContext(Dispatchers.IO) {
                    if (original != null && !alternative && !exactVersion) {
                        val preferred = repository.preferences.getString("channelVersion:${original.id}", null)
                        if (!preferred.isNullOrBlank()) {
                            val candidate = repository.store.item(preferred)
                            if (candidate != null && sameStation(original, candidate)) item = candidate
                        }
                    }
                    val source = repository.store.source(item.sourceId) ?: throw NoSuchElementException()
                    val start = if (programme != null && resume) repository.store.archivePosition(item.id, programme) else 0L
                    val address = repository.playbackUrl(item, programme, start, source)
                    Triple(address.first, address.second, item.type == "live" && programme == null && source.type == "xtream")
                }
                if (serial != request) return@launch
                liveFallbackAllowed = canFallback
                val media = MediaItem.Builder().setUri(url).setMediaId(item.id).build()
                if (url.startsWith("plex-media://")) player.setMediaSource(plexMediaSource(repository, media)) else player.setMediaItem(media)
                recordOnPlayback = item.id.takeIf { !BuildConfig.IS_FIRE_TV && item.type == "live" }
                mutable.update { it.copy(playing = Playing(item, programme, offset), loadingStage = LoadingStage.Connecting) }
                if (programme == null && item.type != "live" && resume && item.position > 0 && (item.progressDuration == 0L || item.position < item.progressDuration * 0.95)) player.seekTo(item.position)
                player.prepare(); player.playWhenReady = playOnOpen
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { if (serial == request) {
                offline.releaseStreaming()
                val message = when {
                    error is PlexFailure -> error.userMessage
                    error is NoSuchElementException -> "This provider is no longer saved. Check your providers in Settings."
                    error is java.security.GeneralSecurityException -> "The saved provider details could not be unlocked. Edit and save the provider again."
                    programme != null && !Catchup.available(item, programme) -> "This programme is outside the channel’s catch-up window."
                    else -> "This programme or provider is currently unavailable. Refresh the source and try again."
                }
                mutable.update { it.copy(error = message, errorDetails = "Could not open the saved stream details.", buffering = false, loadingStage = null) }
                offerAlternative(allowAutomatic = false)
            } }
        }
    }
    fun playOffline(download: OfflineItem, resume: Boolean = true) {
        if (!playbackAllowed) return
        endDoubleSpeed()
        saveProgress()
        val serial = ++request
        recordOnPlayback = null
        tvHistory?.reset()
        player.stop()
        player.clearMediaItems()
        startOfflineSubtitlesOff()
        offline.releaseStreaming()
        originalLive = null
        rememberAlternative = false
        liveFallbackAllowed = false
        liveFallbackUsed = false
        hasBeenReady = false
        playOnOpen = true
        decoders.compatibilityMode = false
        val item = Channel(id = "offline:${download.id}", sourceId = download.sourceId, key = download.channelKey,
            type = "offline", name = if (download.isVod) download.title else download.channelName, duration = download.duration)
        val programme = if (download.isVod) null else Programme(download.sourceId, download.epg, download.title, download.start, download.end, download.description)
        mutable.update { PlaybackState(playing = Playing(item, programme, offlineId = download.id), fullscreen = true,
            duration = download.duration, buffering = true, loadingStage = LoadingStage.Offline, playWhenReady = player.playWhenReady) }
        scope.launch {
            val saved = try { offline.readyItem(download.id) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (serial != request) return@launch
            if (saved == null) {
                mutable.update { it.copy(error = "This saved copy is unavailable. Open Offline and download it again.",
                    errorDetails = "The local file is missing, incomplete or unreadable.", buffering = false, loadingStage = null) }
                return@launch
            }
            val (metadata, file) = saved
            val media = MediaItem.Builder().setMediaId(item.id).setUri(Uri.fromFile(file)).apply {
                if (!metadata.isVod) setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs((-metadata.archiveOffset).coerceAtLeast(0))
                    .setEndPositionMs(metadata.duration - metadata.archiveOffset).build())
            }.build()
            val start = if (!resume) 0L else if (metadata.isVod) metadata.position else withContext(Dispatchers.IO) {
                try { repository.store.positionForOffline(metadata) }
                catch (_: android.database.sqlite.SQLiteException) { metadata.position }
            }
            if (serial != request) return@launch
            // A local-only source cannot silently fall back to the provider while at sea.
            player.setMediaSource(DefaultMediaSourceFactory(DataSource.Factory { FileDataSource() }, DefaultExtractorsFactory())
                .createMediaSource(media))
            if (start > 0 && start < metadata.duration * .95) player.seekTo(start)
            player.prepare()
            player.playWhenReady = playOnOpen
        }
    }
    fun seek(position: Long) {
        if (!playbackAllowed) return
        endDoubleSpeed()
        val playing = state.value.playing ?: return
        if (player.currentMediaItem?.mediaId != playing.item.id) return
        if (playing.offlineId != null || playing.programme == null) {
            player.seekTo(position.coerceIn(0, state.value.duration.coerceAtLeast(0)))
            if (player.playbackState == Player.STATE_BUFFERING) mutable.update { it.copy(loadingStage = LoadingStage.Seeking) }
            return
        }
        val serial = ++request
        scope.launch {
            try {
                val (url, offset) = withContext(Dispatchers.IO) { repository.playbackUrl(playing.item, playing.programme, position) }
                if (serial != request) return@launch
                val paused = !player.playWhenReady
                player.stop()
                mutable.update { it.copy(playing = playing.copy(archiveOffset = offset), position = position, error = "", errorDetails = "",
                    canRetryCompatibility = false, buffering = true, loadingStage = LoadingStage.Seeking) }
                player.setMediaItem(MediaItem.Builder().setUri(url).setMediaId(playing.item.id).build()); player.prepare(); player.playWhenReady = !paused
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { if (serial == request) mutable.update { it.copy(error = "This part of the archive is not available yet. Try an earlier position.",
                errorDetails = "Could not open the requested catch-up position.", buffering = false, loadingStage = null) } }
        }
    }
    fun setPlaying(shouldPlay: Boolean) {
        if (!playbackAllowed || state.value.playing == null) return
        if (player.currentMediaItem == null && state.value.buffering) {
            playOnOpen = shouldPlay
            player.playWhenReady = shouldPlay
            return
        }
        if (!shouldPlay) { endDoubleSpeed(); player.pause() }
        else { if (player.playbackState == Player.STATE_IDLE) player.prepare(); player.play() }
    }
    fun togglePlay() = setPlaying(!player.playWhenReady)
    fun beginDoubleSpeed(): Boolean {
        val playing = state.value.playing ?: return false
        if (!playbackAllowed || !player.playWhenReady || state.value.error.isNotBlank() || player.playbackState == Player.STATE_ENDED || speedBeforeHold != null) return false
        if (playing.programme == null && playing.item.type !in listOf("movie", "episode")) return false
        val previous = player.playbackParameters
        speedBeforeHold = previous
        player.playbackParameters = PlaybackParameters(2f, previous.pitch)
        mutable.update { it.copy(holdingDoubleSpeed = true) }
        return true
    }
    fun endDoubleSpeed() {
        val previous = speedBeforeHold ?: return
        speedBeforeHold = null
        player.playbackParameters = previous
        mutable.update { it.copy(holdingDoubleSpeed = false) }
    }
    fun fullscreen(value: Boolean) { mutable.update { it.copy(fullscreen = value, guide = if (value) it.guide else false) } }
    fun fullscreenVideo() { mutable.update { it.copy(fullscreen = true, guide = false) } }
    fun guide(value: Boolean) { mutable.update { it.copy(guide = value, fullscreen = if (value) true else it.fullscreen) } }
    fun retry() {
        if (!playbackAllowed || state.value.playing == null) return
        endDoubleSpeed()
        val playing = state.value.playing ?: return
        if (player.currentMediaItem?.mediaId != playing.item.id ||
            (playing.item.type == "live" && playing.programme == null && player.playbackState == Player.STATE_ENDED)) {
            if (playing.offlineId != null) {
                offline.item(playing.offlineId)?.let { playOffline(it) }
                return
            }
            play(playing.item, playing.programme)
            return
        }
        mutable.update { it.copy(error = "", errorDetails = "", canRetryCompatibility = false, buffering = true, alternatives = emptyList(), loadingStage = LoadingStage.Retry) }
        if (player.playbackState == Player.STATE_READY) mutable.update { it.copy(buffering = false, loadingStage = null) }
        player.prepare(); player.play()
    }
    fun retryCompatibility() {
        val playing = state.value.playing ?: return
        if (!playbackAllowed || decoders.compatibilityMode || player.currentMediaItem?.mediaId != playing.item.id) return
        endDoubleSpeed()
        val shouldPlay = state.value.error.isNotBlank() || player.playWhenReady
        decoders.compatibilityMode = true
        mutable.update { it.copy(compatibilityMode = true, alternatives = emptyList(), error = "", errorDetails = "", canRetryCompatibility = false,
            buffering = true, loadingStage = LoadingStage.Compatibility) }
        // Stopping releases the failed codec before preparing an alternative on the same player.
        val position = player.currentPosition.coerceAtLeast(0)
        player.stop()
        if (playing.item.type == "live" && playing.programme == null) player.seekToDefaultPosition()
        else player.seekTo(position)
        player.prepare()
        player.playWhenReady = shouldPlay
    }
    fun dismissNext() { mutable.update { it.copy(next = null) } }
    fun onVisible() { playbackAllowed = true }
    fun onHidden() { playbackAllowed = false; stop() }
    fun stop() {
        endDoubleSpeed()
        saveProgress()
        ++request
        recordOnPlayback = null
        tvHistory?.reset()
        liveFallbackAllowed = false
        player.pause()
        player.stop()
        player.clearMediaItems()
        restoreStreamingSubtitles()
        offline.releaseStreaming()
        mutable.value = PlaybackState()
    }
    fun saveProgress() {
        val playing = state.value.playing ?: return
        if (player.currentMediaItem?.mediaId != playing.item.id) return
        if (playing.offlineId != null) {
            if (!hasBeenReady && player.currentPosition <= 0L) return
            lastSaved = System.currentTimeMillis()
            offline.saveProgress(playing.offlineId, if (player.playbackState == Player.STATE_ENDED) playing.item.duration else player.currentPosition.coerceIn(0, playing.item.duration))
            return
        }
        if (playing.item.type == "live") {
            val programme = playing.programme ?: return
            if (!hasBeenReady) return
            val position = if (player.playbackState == Player.STATE_ENDED && !programme.current()) programme.duration
                else (player.currentPosition + playing.archiveOffset).coerceIn(0, programme.duration)
            val time = System.currentTimeMillis()
            lastSaved = time
            saves.launch {
                runCatching { repository.store.saveArchive(playing.item, programme, position, time) }.onSuccess { repository.changed() }
                offline.saveStreamPosition(playing.item, programme, position, time)
            }
            return
        }
        // The end event has already saved the full duration. Stopping or switching items
        // must not overwrite it with the player's final (sometimes reset) position.
        if (player.playbackState == Player.STATE_ENDED || (!hasBeenReady && player.currentPosition <= 0)) return
        val position = player.currentPosition.coerceAtLeast(0)
        val duration = player.duration.takeIf { it > 0 } ?: playing.item.duration
        lastSaved = System.currentTimeMillis()
        repository.saveProgress(playing.item, position, duration)
        offline.saveVodPosition(playing.item, position, duration)
    }
    private fun completed() {
        val playing = state.value.playing ?: return
        if (playing.offlineId != null) { offline.saveProgress(playing.offlineId, playing.item.duration); return }
        if (playing.item.type == "live") { saveProgress(); return }
        val serial = request
        val total = player.duration.takeIf { it > 0 } ?: state.value.duration.takeIf { it > 0 } ?: player.currentPosition.coerceAtLeast(0)
        if (total <= 0) return
        repository.saveProgress(playing.item, total, total, complete = true)
        offline.saveVodPosition(playing.item, total, total)
        if (playing.item.type != "episode") return
        scope.launch {
            val next = withContext(Dispatchers.IO) { repository.store.nextEpisode(playing.item) }
            if (serial != request || !playbackAllowed) return@launch
            mutable.update { it.copy(next = next) }
        }
    }
    fun release() { endDoubleSpeed(); playbackAllowed = false; ++request; saveProgress(); player.release(); offline.releaseStreaming(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
}
