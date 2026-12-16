package app.tellyho.player

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.view.KeyEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay

@Composable private fun BoxScope.LoadingNotice(playing: Playing, stage: LoadingStage, controls: Boolean,
                                              guide: Boolean, versions: (() -> Unit)?, details: () -> Unit) {
    var seconds by remember(playing.item.id, playing.programme?.start) { mutableIntStateOf(0) }
    LaunchedEffect(playing.item.id, playing.programme?.start) {
        while (true) { delay(1000); seconds++ }
    }
    BoxWithConstraints(Modifier.matchParentSize()) {
        val compact = guide || maxHeight < 225.dp
        val small = maxWidth < 240.dp
        val status = if (small) when (stage) {
            LoadingStage.Connecting -> "Connecting"
            LoadingStage.Compatibility -> "Compatibility"
            LoadingStage.Alternate -> "Switching format"
            else -> stage.label
        } else stage.label
        val alignment = when {
            !controls -> Alignment.Center
            guide -> Alignment.TopCenter
            compact -> Alignment.TopStart
            else -> Alignment.Center
        }
        Column(Modifier.align(alignment).then(if (controls && !compact) Modifier.offset(y = (-55).dp) else Modifier)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .background(Color.Black.copy(alpha = .82f), RoundedCornerShape(12.dp))
            .padding(horizontal = if (small) 6.dp else 12.dp, vertical = if (compact) 3.dp else 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                CircularProgressIndicator(Modifier.size(if (small) 12.dp else 16.dp), color = Mint, strokeWidth = 2.dp)
                Text(if (seconds < 3) status else "$status · ${seconds}s", color = Color.White, fontSize = if (small) 10.sp else 12.sp,
                    lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (versions != null && seconds >= 10) {
            FilledTonalButton(onClick = versions, modifier = Modifier.align(if (compact) Alignment.BottomCenter else Alignment.Center)
                .then(if (compact) Modifier else Modifier.offset(y = 48.dp)).fireTvFocus(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                Text(if (small) "Versions" else "Try another version", fontSize = 13.sp, maxLines = 1)
            }
        } else if (!compact && seconds >= 10) {
            TextButton(onClick = details, modifier = Modifier.align(Alignment.Center).offset(y = if (controls) 45.dp else 36.dp)
                .background(Color.Black.copy(alpha = .7f), RoundedCornerShape(20.dp)).fireTvFocus()) {
                Text("Taking longer than usual · Details", color = Mint, fontSize = 12.sp)
            }
        }
    }
}

@Composable internal fun Modifier.videoPlayerGestures(key: Any?, tap: () -> Unit, doubleTap: () -> Unit, hold: () -> Unit, release: () -> Unit): Modifier {
    val latestTap by rememberUpdatedState(tap)
    val latestDoubleTap by rememberUpdatedState(doubleTap)
    val latestHold by rememberUpdatedState(hold)
    val latestRelease by rememberUpdatedState(release)
    return pointerInput(key) {
        detectTapGestures(onTap = { latestTap() }, onDoubleTap = { latestDoubleTap() }, onLongPress = { latestHold() },
            onPress = { try { tryAwaitRelease() } finally { latestRelease() } })
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable internal fun PlayerOverlay(playback: Playback, state: PlaybackState, modifier: Modifier, recentChannels: List<Channel> = emptyList(),
                              recentProgrammes: Map<String, List<Programme>> = emptyMap(),
                              remote: FireTvPlayerData = FireTvPlayerData(), openGuide: () -> Unit) {
    val remoteVideo = BuildConfig.IS_FIRE_TV && state.fullscreen && !state.guide
    // Drop open controls in the same frame as the switch to the guide preview.
    var controls by remember(remoteVideo) { mutableStateOf(!BuildConfig.IS_FIRE_TV) }
    var guideOnNextTap by remember { mutableStateOf(false) }
    var trackType by remember { mutableIntStateOf(0) }
    var chooseVersion by remember(state.playing?.item?.id, state.error) { mutableStateOf(false) }
    var showErrorDetails by remember(state.playing?.item?.id, state.playing?.programme?.start, state.errorDetails) { mutableStateOf(false) }
    var showSlowDetails by remember(state.buffering, state.playing?.item?.id, state.playing?.programme?.start) { mutableStateOf(false) }
    var seeking by remember { mutableStateOf(false) }
    var seekPosition by remember { mutableFloatStateOf(0f) }
    var countdown by remember(state.next?.id) { mutableIntStateOf(10) }
    val playing = state.playing ?: return
    val hasVersions = state.alternatives.isNotEmpty()
    val stalled = hasVersions && state.buffering && playing.item.type == "live" && playing.programme == null
    LaunchedEffect(state.buffering, playing.item.id, playing.programme?.start) {
        if (state.buffering && playing.item.type == "live" && playing.programme == null && playing.offlineId == null) {
            delay(10_000)
            playback.checkSlowChannel(playing.item.id)
        }
    }
    val liveVideo = remoteVideo && playing.item.type == "live" && playing.programme == null && playing.offlineId == null
    val playerRemote = remember(liveVideo, playing.item.id) { FireTvPlayerRemote(playing.item.id) }
    val anchors = remember { mutableMapOf<String, String>() }
    val panelOpen = playerRemote.panel != FireTvPlayerPanel.Video
    val showRecentButton = remoteVideo && state.error.isBlank() && (playing.item.type == "live" || recentChannels.isNotEmpty())
    val videoFocus = remember { FocusRequester() }
    val transportFocus = remember { FocusRequester() }
    val recentFocus = remember { FocusRequester() }
    var recentOpen by remember(remoteVideo, playing.item.id) { mutableStateOf(false) }
    var returnToRecentButton by remember { mutableStateOf(false) }
    var videoFocused by remember { mutableStateOf(false) }
    var playerHasFocus by remember { mutableStateOf(false) }
    var chooseControl by remember { mutableStateOf(false) }
    var remoteInteraction by remember { mutableIntStateOf(0) }
    val haptics = LocalHapticFeedback.current
    val latestGuide by rememberUpdatedState(openGuide)
    fun hidePanel() {
        playerRemote.cancel()
        playerRemote.panel = FireTvPlayerPanel.Video
        controls = false
        guideOnNextTap = false
        videoFocus.requestFocus()
    }
    fun showGuide() {
        hidePanel()
        latestGuide()
    }
    fun changeChannel(channel: Channel) {
        hidePanel()
        if (channel.id != playing.item.id) playback.play(channel)
        else if (state.error.isNotBlank()) playback.retry()
    }
    val dialog = trackType != 0 || chooseVersion || showErrorDetails || showSlowDetails
    val errorBack = if (remoteVideo && state.error.isNotBlank() && !panelOpen && !recentOpen && !dialog)
        LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher else null
    var errorBackStart by remember(errorBack, playing.item.id) { mutableStateOf<Long?>(null) }
    BackHandler(enabled = remoteVideo && !panelOpen && !recentOpen && !dialog &&
        (controls && state.error.isBlank() || playerRemote.preview != null)) { hidePanel() }
    LaunchedEffect(playerRemote, playerRemote.notice) {
        if (playerRemote.notice.isNotEmpty()) {
            delay(2200)
            playerRemote.notice = ""
        }
    }
    LaunchedEffect(playerRemote.panel, remoteInteraction, dialog) {
        if (playerRemote.panel == FireTvPlayerPanel.Recent && !dialog) {
            delay(7000)
            hidePanel()
        }
    }
    DisposableEffect(playback, playing.item.id, playing.programme?.start, state.fullscreen, state.guide) { onDispose { playback.endDoubleSpeed() } }
    LaunchedEffect(controls, state.isPlaying, seeking, guideOnNextTap, remoteInteraction, remoteVideo, trackType, recentOpen) {
        if (controls && state.isPlaying && !seeking && trackType == 0 && !recentOpen) {
            delay(if (remoteVideo) 5000 else 2500)
            if (remoteVideo && playerHasFocus && !panelOpen) videoFocus.requestFocus()
            controls = false
            guideOnNextTap = false
        }
    }
    LaunchedEffect(playing.item.id, playing.programme?.start, state.error, remoteVideo) { controls = !BuildConfig.IS_FIRE_TV; guideOnNextTap = false }
    LaunchedEffect(remoteVideo, playing.item.id, playing.programme?.start, state.error, panelOpen, recentOpen) {
        if (remoteVideo && !panelOpen && !recentOpen) {
            if (state.error.isBlank()) videoFocus.requestFocus() else transportFocus.requestFocus()
        }
        chooseControl = false
    }
    LaunchedEffect(remoteVideo, chooseControl, controls) {
        if (remoteVideo && chooseControl && controls && !panelOpen && !recentOpen) {
            transportFocus.requestFocus()
            chooseControl = false
        }
    }
    LaunchedEffect(returnToRecentButton, recentOpen) {
        if (returnToRecentButton) {
            if (showRecentButton && controls && !recentOpen) recentFocus.requestFocus() else if (remoteVideo) videoFocus.requestFocus()
            returnToRecentButton = false
        }
    }
    LaunchedEffect(state.fullscreen, state.guide) { guideOnNextTap = false }
    val autoplay = androidx.compose.ui.platform.LocalContext.current.let { (it.applicationContext as TellyHoApplication).repository.preferences.getBoolean("autoplay", false) }
    LaunchedEffect(state.next?.id, autoplay) {
        val next = state.next ?: return@LaunchedEffect
        if (autoplay) { while (countdown > 0) { delay(1000); countdown-- }; playback.play(next) }
    }
    val remoteKeys = if (!remoteVideo) Modifier else Modifier.focusRequester(videoFocus)
        .onFocusChanged { videoFocused = it.isFocused; playerHasFocus = it.hasFocus }
        .onPreviewKeyEvent { key ->
            val event = key.nativeKeyEvent
            if (event.action == KeyEvent.ACTION_DOWN) remoteInteraction++
            // Otherwise Compose can move focus from Retry to the video surface and swallow Back.
            if (event.keyCode == KeyEvent.KEYCODE_BACK && errorBack != null) {
                // Holding Back in the guide can create this overlay between key down and key up.
                // Only dispatch a Back gesture that actually began on this playback error.
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) errorBackStart = event.downTime
                if (event.downTime != errorBackStart) return@onPreviewKeyEvent false
                if (event.isCanceled || event.action == KeyEvent.ACTION_UP) {
                    errorBackStart = null
                    if (!event.isCanceled) errorBack.onBackPressed()
                }
                return@onPreviewKeyEvent true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU && playing.item.type == "live" &&
                playing.programme != null && playing.offlineId == null && !dialog && !recentOpen) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) showGuide()
                return@onPreviewKeyEvent true
            }
            if (liveVideo && !dialog && !recentOpen) {
                val used = playerRemote.key(event, videoFocused && state.error.isBlank(), remote, action = { action ->
                    when (action) {
                        FireTvAction.ChannelUp, FireTvAction.ChannelDown -> Unit
                        FireTvAction.Previous -> {
                            val previous = remote.previous
                            if (previous != null && previous.id != playing.item.id) playback.recall(previous)
                            else playerRemote.notice = "No previous channel yet"
                        }
                        FireTvAction.Browser -> {
                            controls = false
                            playerRemote.panel = FireTvPlayerPanel.Browser
                        }
                        FireTvAction.Recent -> {
                            if (remote.preferences.preset == FireTvPreset.Classic) {
                                controls = true
                                recentOpen = true
                            } else {
                                controls = false
                                playerRemote.panel = FireTvPlayerPanel.Recent
                            }
                        }
                        FireTvAction.Guide -> showGuide()
                        FireTvAction.Options -> {
                            if (playerRemote.panel == FireTvPlayerPanel.Options) hidePanel()
                            else {
                                controls = false
                                playerRemote.panel = FireTvPlayerPanel.Options
                            }
                        }
                        FireTvAction.Controls -> { controls = true; chooseControl = true }
                        FireTvAction.ClassicSelect -> {
                            if (controls && guideOnNextTap) showGuide()
                            else { controls = true; guideOnNextTap = true }
                        }
                    }
                }, tune = ::changeChannel)
                if (used) return@onPreviewKeyEvent true
            }
            if (liveVideo || !videoFocused || recentOpen || state.error.isNotBlank()) return@onPreviewKeyEvent false
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        if (controls && guideOnNextTap && playing.item.type == "live") latestGuide()
                        else {
                            controls = true
                            guideOnNextTap = true
                            if (playing.item.type != "live") chooseControl = true
                        }
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        controls = true
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && playing.item.type == "live") recentOpen = true else chooseControl = true
                    }
                    true
                }
                else -> false
            }
        }.focusable()
    Box(modifier.then(remoteKeys).semantics { contentDescription = "Video player" }.videoPlayerGestures(listOf(state.fullscreen, state.guide, playing.item.id, playing.programme?.start), tap = {
            if (state.fullscreen && !state.guide && playing.item.type == "live") {
                if (controls && guideOnNextTap) { controls = false; guideOnNextTap = false; latestGuide() }
                else { controls = true; guideOnNextTap = true }
            } else controls = !controls
        }, doubleTap = {
            if (state.guide) playback.guide(false)
            else if (state.fullscreen && playing.item.type == "live") latestGuide()
            else playback.fullscreen(true)
            controls = false
            guideOnNextTap = false
        }, hold = {
            if (playback.beginDoubleSpeed()) { controls = false; haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
        }, release = playback::endDoubleSpeed)) {
        if (!remoteVideo && !controls && state.fullscreen && !state.guide && playing.item.type == "live") SmallIcon(Icons.Outlined.Tune, "Show playback controls", modifier = Modifier.align(Alignment.BottomEnd), tint = Color.White.copy(alpha = .6f)) { controls = true; guideOnNextTap = true }
        val showControls = controls && (!BuildConfig.IS_FIRE_TV || remoteVideo)
        if (!panelOpen && !recentOpen && (showControls || state.error.isNotBlank())) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .35f)))
            if (!state.guide) Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (!state.buffering || state.fullscreen) {
                        Text(playing.programme?.title ?: playing.item.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (playing.programme != null) Text("${if (playing.offlineId != null) "↓ Offline" else "◷ Catch-up"} · ${playing.item.name}", color = Mint, fontSize = 10.sp)
                    }
                }
                if (state.fullscreen) SmallIcon(Icons.Outlined.FullscreenExit, "Exit fullscreen", tint = Color.White) { playback.fullscreen(false) }
                else SmallIcon(Icons.Outlined.Close, "Stop playback", tint = Color.White) { playback.stop() }
            }
            if (state.error.isBlank() && !(stalled && state.guide)) {
                Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (state.guide) 0.dp else 22.dp)) {
                    if (state.duration > 0 && !state.guide) SmallIcon(Icons.Outlined.Replay10, "Back 10 seconds", tint = Color.White) { playback.seek(state.position - 10_000) }
                    SmallIcon(if (state.playWhenReady) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (state.playWhenReady) "Pause" else "Play", modifier = Modifier.size(50.dp).focusRequester(transportFocus), tint = Color.White) { playback.togglePlay() }
                    if (state.duration > 0 && !state.guide) SmallIcon(Icons.Outlined.Forward30, "Forward 30 seconds", tint = Color.White) { playback.seek(state.position + 30_000) }
                    if (state.guide) SmallIcon(Icons.Outlined.Fullscreen, "Back to fullscreen video", tint = Color.White) { playback.guide(false) }
                }
                if (!state.guide) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 9.dp)) {
                    if (state.duration > 0) {
                        Slider(value = if (seeking) seekPosition else state.position.toFloat().coerceIn(0f, state.duration.toFloat()), valueRange = 0f..state.duration.toFloat().coerceAtLeast(1f),
                            onValueChange = { seeking = true; seekPosition = it }, onValueChangeFinished = { playback.seek(seekPosition.toLong()); seeking = false }, modifier = Modifier.fillMaxWidth().height(22.dp))
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (state.duration > 0) Text("${length(if (seeking) seekPosition.toLong() else state.position)} / ${length(state.duration)}", color = Color.White, fontSize = 10.sp, modifier = Modifier.weight(1f))
                        else Text(if (remoteVideo && videoFocused && guideOnNextTap) "Select for guide   ·   ↓ Recent channels" else "● LIVE", color = Mint, fontSize = 10.sp, modifier = Modifier.weight(1f))
                        if (showRecentButton) {
                            TextButton(onClick = { recentOpen = true }, modifier = Modifier.focusRequester(recentFocus).fireTvFocus()) {
                                Icon(Icons.Outlined.History, null, Modifier.size(18.dp), tint = Mint)
                                Spacer(Modifier.width(6.dp))
                                Text("Recent channels", color = Color.White)
                            }
                        }
                        SmallIcon(Icons.Outlined.Audiotrack, "Audio tracks", tint = Color.White) { trackType = C.TRACK_TYPE_AUDIO }
                        SmallIcon(Icons.Outlined.Subtitles, "Subtitles", tint = Color.White) { trackType = C.TRACK_TYPE_TEXT }
                        if (playing.item.type == "live") SmallIcon(Icons.AutoMirrored.Outlined.ViewList, "Open guide", tint = Color.White) { latestGuide() }
                        if (!state.fullscreen) SmallIcon(Icons.Outlined.Fullscreen, "Enter fullscreen", tint = Color.White) { playback.fullscreen(true) }
                    }
                }
            }
        }
        if (!panelOpen && !recentOpen && state.buffering && state.error.isBlank()) {
            LoadingNotice(playing, state.loadingStage ?: LoadingStage.Buffering, showControls, state.guide,
                if (stalled) ({ chooseVersion = true }) else null) { showSlowDetails = true }
        }
        if (state.holdingDoubleSpeed) Text("2× speed", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp).background(Color.Black.copy(alpha = .75f), RoundedCornerShape(20.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
        if (!panelOpen && !recentOpen && state.error.isNotBlank()) BoxWithConstraints(Modifier.matchParentSize()) {
            val height = maxHeight
            val top = if (state.guide) 0.dp else 42.dp
            val small = maxWidth < 320.dp || height < 174.dp || hasVersions && height - top < 144.dp
            val showCompatibility = !small && state.canRetryCompatibility && (!hasVersions || height >= 240.dp)
            Column(Modifier.align(Alignment.Center).widthIn(max = 480.dp).padding(top = top)
                .padding(horizontal = if (small) 3.dp else 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (height - top >= 64.dp) Text(if (small) "Couldn’t play" else state.error,
                    color = Color.White, fontSize = if (small) 11.sp else 14.sp, lineHeight = if (small) 14.sp else 20.sp,
                    textAlign = TextAlign.Center, maxLines = if (small) 1 else if (height < 240.dp) 2 else 4,
                    overflow = TextOverflow.Ellipsis)
                if (!small && state.compatibilityMode && height >= 240.dp) Text("Compatibility mode was tried", color = Muted, fontSize = 12.sp)
                if (small && hasVersions) {
                    Row(Modifier.widthIn(max = 205.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SmallIcon(Icons.Outlined.Refresh, "Retry", modifier = Modifier.size(38.dp).focusRequester(transportFocus), tint = Mint) { playback.retry() }
                        FilledTonalButton(onClick = { chooseVersion = true }, shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(0.dp), modifier = Modifier.weight(1f).fireTvFocus()) {
                            Text("Versions", fontSize = 12.sp, maxLines = 1)
                        }
                        SmallIcon(Icons.Outlined.Info, "Details", modifier = Modifier.size(38.dp), tint = Mint) { showErrorDetails = true }
                    }
                } else {
                    if (hasVersions) Button(onClick = { chooseVersion = true }, modifier = Modifier.fireTvFocus(),
                        shape = RoundedCornerShape(13.dp)) {
                        Text("Try another version · " + state.alternatives.size, fontWeight = FontWeight.SemiBold)
                    }
                    Row(horizontalArrangement = Arrangement.Center) {
                        TextButton(onClick = { playback.retry() }, modifier = Modifier.focusRequester(transportFocus).fireTvFocus()) { Text("Retry") }
                        if (showCompatibility) TextButton(onClick = playback::retryCompatibility, modifier = Modifier.fireTvFocus()) { Text("Try compatibility") }
                        TextButton(onClick = { showErrorDetails = true }, modifier = Modifier.fireTvFocus()) { Text("Details") }
                    }
                }
            }
        }
        if (state.next != null && !state.guide) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Panel).padding(15.dp)) {
            Text("Up next · ${state.next.name}", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row { TextButton(onClick = { playback.play(state.next) }) { Text(if (autoplay) "Play next in $countdown" else "Play next") }; TextButton(onClick = { playback.dismissNext() }) { Text("Cancel") } }
        }
        val liveId = playing.item.id.takeIf { playing.item.type == "live" && playing.programme == null }
        if (liveVideo) {
            val channel = playing.item
            val anchor = Modifier.align(Alignment.BottomCenter)
            when (playerRemote.panel) {
                FireTvPlayerPanel.Recent -> {
                    val now = remote.programmes.playingNow(channel)
                    val favourite = channel.id in remote.favouriteIds
                    val shortcuts = buildList {
                        add(FireTvShortcut(if (state.playWhenReady) "Pause" else "Play",
                            if (state.playWhenReady) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, playback::togglePlay))
                        add(FireTvShortcut(if (favourite) "Unfavourite" else "Favourite",
                            if (favourite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder) { remote.favourite(channel) })
                        add(FireTvShortcut("TV guide", Icons.Outlined.GridView, ::showGuide))
                        if (now != null && Catchup.available(channel, now)) add(FireTvShortcut("Restart", Icons.Outlined.Replay) {
                            hidePanel()
                            playback.play(channel, now, resume = false)
                        })
                        add(FireTvShortcut("Options", Icons.Outlined.Tune) { playerRemote.panel = FireTvPlayerPanel.Options })
                    }
                    FireTvRecentChannels(recentChannels, liveId, select = { next ->
                        hidePanel()
                        playback.recall(next)
                    }, dismiss = ::hidePanel, modifier = anchor, programmes = recentProgrammes, playing = channel,
                        actions = shortcuts, settings = remote.preferences)
                }
                FireTvPlayerPanel.Browser -> FireTvChannelBrowser(channel.id, remote, anchors, tune = ::changeChannel,
                    guide = { selected -> hidePanel(); remote.openGuideAt(selected) }, dismiss = ::hidePanel)
                FireTvPlayerPanel.Options, FireTvPlayerPanel.Versions -> FireTvQuickActions(channel, remote, playerRemote,
                    playback, Modifier.align(Alignment.CenterEnd), ::showGuide, { trackType = it }, { showErrorDetails = true }, ::hidePanel)
                FireTvPlayerPanel.Video -> {
                    val candidate = playerRemote.preview
                    if (candidate != null) FireTvSurfPreview(candidate, remote, anchor.padding(bottom = 32.dp))
                    else if (playerRemote.notice.isNotBlank()) Text(playerRemote.notice, color = Foreground, fontSize = 14.sp,
                        modifier = anchor.padding(bottom = 36.dp).background(Background.copy(alpha = .92f), RoundedCornerShape(13.dp))
                            .padding(horizontal = 18.dp, vertical = 12.dp))
                }
            }
        }
        if (recentOpen) FireTvRecentChannels(recentChannels, liveId, select = { channel ->
            recentOpen = false
            controls = false
            guideOnNextTap = false
            videoFocus.requestFocus()
            if (channel.id != liveId) playback.play(channel)
        }, dismiss = {
            recentOpen = false
            controls = true
            returnToRecentButton = true
        }, modifier = Modifier.align(Alignment.BottomCenter), programmes = recentProgrammes, settings = remote.preferences)
    }
    if (chooseVersion && state.alternatives.isNotEmpty()) {
        val options = state.alternatives
        var rememberChoice by remember { mutableStateOf(false) }
        val sources by produceState(emptyList<Source>(), options) {
            if (playing.item.type != "live") value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { playback.versionSources() }
        }
        ActionPanel({ chooseVersion = false }) {
            Text("Try another version", fontWeight = FontWeight.Bold, fontSize = 21.sp)
            if (playing.item.type == "live") Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Remember if playback works", modifier = Modifier.weight(1f), fontSize = 14.sp)
                Switch(checked = rememberChoice, onCheckedChange = { rememberChoice = it }, modifier = Modifier.fireTvFocus())
            }
            options.forEach { candidate ->
                FilledTonalButton(onClick = {
                    chooseVersion = false
                    playback.tryVersion(candidate, rememberChoice)
                }, modifier = Modifier.fillMaxWidth().fireTvFocus(), shape = RoundedCornerShape(14.dp)) {
                    if (candidate.type == "live") Column(Modifier.fillMaxWidth()) {
                        Text(candidate.name, fontWeight = FontWeight.SemiBold)
                        val detail = listOf(candidate.category.takeUnless { it == "Uncategorised" },
                            if (candidate.catchupDays > 0) "Catch-up" else null).filterNotNull().joinToString(" · ")
                        if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, color = Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else Text(sourceLabel(candidate, sources))
                }
            }
        }
    }
    if (showErrorDetails || showSlowDetails) AlertDialog(onDismissRequest = { showErrorDetails = false; showSlowDetails = false },
        title = { Text("Playback details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.error.isNotBlank()) Text(state.error)
                if (state.alternatives.isNotEmpty()) TextButton(onClick = { showErrorDetails = false; showSlowDetails = false; chooseVersion = true }, modifier = Modifier.fireTvFocus()) { Text("Try another version") }
                if (state.buffering) {
                    Text(state.loadingStage?.label ?: "Buffering", color = Mint)
                    Text(if (playing.offlineId != null) "Reading the saved video on this device."
                        else "Still waiting for playable media. If this keeps happening, check whether another channel works and whether your provider allows another stream.", fontSize = 13.sp)
                }
                if (liveVideo) {
                    playback.player.videoFormat?.let { format ->
                        val parameters = listOfNotNull(format.sampleMimeType,
                            if (format.width > 0 && format.height > 0) "${format.width} × ${format.height}" else null,
                            if (format.frameRate > 0f) "${format.frameRate.toInt()} fps" else null)
                        if (parameters.isNotEmpty()) Text(parameters.joinToString("  ·  "), color = Mint, fontSize = 14.sp)
                    }
                }
                if (state.recoveryDetails.isNotEmpty()) {
                    Text("Earlier attempts", fontWeight = FontWeight.Medium)
                    state.recoveryDetails.forEach { SelectionContainer { Text(it, fontSize = 12.sp) } }
                }
                if (state.errorDetails.isNotBlank()) {
                    if (state.recoveryDetails.isNotEmpty()) Text("Latest error", fontWeight = FontWeight.Medium)
                    SelectionContainer { Text(state.errorDetails, fontSize = 12.sp) }
                }
                Text("App ${BuildConfig.VERSION_NAME} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}", fontSize = 12.sp)
                Text("Playback mode · ${if (state.compatibilityMode) "Compatibility" else "Automatic"}", fontSize = 12.sp)
                Text("Software audio decoder · ${if (androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()) "Available" else "Unavailable"}", fontSize = 12.sp)
                SelectionContainer { Text(audioTrackSummary(state.tracks), fontSize = 12.sp) }
                if (state.canRetryCompatibility) Text("Try compatibility uses software audio decoding and alternative video decoders for the current video.", fontSize = 12.sp, color = Muted)
            }
        }, confirmButton = { TextButton(onClick = { showErrorDetails = false; showSlowDetails = false }, modifier = Modifier.fireTvFocus()) { Text("Close") } },
        dismissButton = { if (state.canRetryCompatibility) TextButton(onClick = { showErrorDetails = false; playback.retryCompatibility() },
            modifier = Modifier.fireTvFocus()) { Text("Try compatibility") } })
    if (trackType != 0) {
        val type = trackType
        val groups = state.tracks.groups.filter { it.type == type }
        AlertDialog(onDismissRequest = { trackType = 0 }, title = { Text(if (type == C.TRACK_TYPE_TEXT) "Subtitles" else "Audio tracks") }, text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item { TextButton(onClick = {
                    playback.player.trackSelectionParameters = playback.player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, type == C.TRACK_TYPE_TEXT).build()
                    trackType = 0
                }, modifier = Modifier.fireTvFocus()) { Text(if (type == C.TRACK_TYPE_TEXT) "Off" else "Automatic") } }
                if (type == C.TRACK_TYPE_AUDIO) {
                    val notice = audioTrackNotice(state.tracks)
                    if (notice.isNotBlank()) item { Text(notice, color = Muted, fontSize = 12.sp) }
                    items(audioTracks(state.tracks)) { track ->
                        TextButton(enabled = track.supported || track.selected, onClick = {
                            playback.player.trackSelectionParameters = playback.player.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(type, false)
                                .setOverrideForType(TrackSelectionOverride(track.group.mediaTrackGroup, listOf(track.index))).build()
                            trackType = 0
                        }, modifier = Modifier.fireTvFocus()) {
                            Text("${if (track.selected) "✓ " else ""}${track.label}${if (!track.supported && !track.selected) " · Unsupported on this device" else ""}", fontSize = 12.sp)
                        }
                    }
                    if (!state.compatibilityMode && !state.tracks.isEmpty) item {
                        TextButton(onClick = { trackType = 0; playback.retryCompatibility() }, modifier = Modifier.fireTvFocus()) { Text("Try compatibility") }
                    }
                    item { TextButton(onClick = { trackType = 0; showErrorDetails = true }, modifier = Modifier.fireTvFocus()) { Text("Playback details") } }
                } else groups.forEach { group -> items((0 until group.length).toList()) { index ->
                    val format = group.getTrackFormat(index)
                    val language = format.language?.takeIf { it != "und" }?.let { java.util.Locale.forLanguageTag(it).displayLanguage }.orEmpty()
                    val label = format.label ?: listOf(language, format.codecs.orEmpty(), if (format.channelCount > 0) "${format.channelCount} channels" else "").filter(String::isNotBlank).joinToString(" · ").ifBlank { "Track ${index + 1}" }
                    TextButton(enabled = group.isTrackSupported(index), onClick = {
                        playback.player.trackSelectionParameters = playback.player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))).build()
                        trackType = 0
                    }, modifier = Modifier.fireTvFocus()) { Text("${if (group.isTrackSelected(index)) "✓ " else ""}$label", fontSize = 12.sp) }
                } }
                if (groups.isEmpty() && type == C.TRACK_TYPE_TEXT) item { Text("This stream has no available subtitle tracks.", color = Muted, fontSize = 12.sp) }
            }
        }, confirmButton = { TextButton(onClick = { trackType = 0 }) { Text("Close") } })
    }
}
