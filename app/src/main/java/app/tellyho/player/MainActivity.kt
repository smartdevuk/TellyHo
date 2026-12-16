package app.tellyho.player

import android.Manifest
import android.content.Intent
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuOpen
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    internal val library: LibraryViewModel by viewModels()
    internal lateinit var playback: Playback
        private set
    private var pictureInPicture by mutableStateOf(false)
    private var videoBounds = IntRect.Zero
    private var pendingReminder: Pair<String, Boolean>? = null
    private var startLastChannel = false
    private var startup: kotlinx.coroutines.Job? = null
    private val pictureInPictureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != PictureInPictureControls.Action || !intent.hasExtra(PictureInPictureControls.Playing)) return
            if (!(pictureInPicture || isInPictureInPictureMode) || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            playback.setPlaying(intent.getBooleanExtra(PictureInPictureControls.Playing, false))
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        playback = Playback(this, library.repository)
        startLastChannel = BuildConfig.IS_FIRE_TV && intent?.action == Intent.ACTION_MAIN && savedInstanceState == null
        if (!BuildConfig.IS_FIRE_TV) {
            ContextCompat.registerReceiver(this, pictureInPictureReceiver, IntentFilter(PictureInPictureControls.Action), ContextCompat.RECEIVER_NOT_EXPORTED)
            lifecycleScope.launch { playback.state.map { Triple(it.canEnterPictureInPicture, it.playWhenReady, it.playing != null && it.error.isBlank()) }.distinctUntilChanged().collect { updatePictureInPicture() } }
        }
        captureReminderIntent(intent)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.IO) { library.reminders.restore() }
            while (true) { withContext(Dispatchers.IO) { library.reminders.deliverDue() }; delay(5000) }
        } }
        setContent { TellyHoTheme { TellyHoApp(library, playback, pictureInPicture, ::updateVideoBounds) } }
    }
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.O)
    private fun supportsPictureInPicture(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !BuildConfig.IS_FIRE_TV && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = handleMediaKey(keyCode, event) || super.onKeyDown(keyCode, event)
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean =
        returnToVideoOnHeldBack(keyCode) || super.onKeyLongPress(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // Some remotes only send a down/up pair, without a long-press repeat.
        if (event.isTracking && !event.isCanceled && event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout() &&
            returnToVideoOnHeldBack(keyCode)) return true
        return handleMediaKey(keyCode, event) || super.onKeyUp(keyCode, event)
    }
    private fun returnToVideoOnHeldBack(keyCode: Int): Boolean {
        if (!BuildConfig.IS_FIRE_TV || keyCode != KeyEvent.KEYCODE_BACK || !::playback.isInitialized) return false
        val state = playback.state.value
        if (state.playing == null || (state.fullscreen && !state.guide)) return false
        playback.fullscreenVideo()
        return true
    }
    private fun handleMediaKey(keyCode: Int, event: KeyEvent): Boolean {
        if (!BuildConfig.IS_FIRE_TV || !::playback.isInitialized) return false
        val state = playback.state.value
        val playing = state.playing ?: return false
        val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (pressed) playback.togglePlay()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (pressed) playback.setPlaying(true)
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (pressed) playback.setPlaying(false)
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (pressed && state.duration > 0 && (playing.programme != null || playing.item.type != "live")) {
                    playback.seek(state.position + if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -10_000 else 30_000)
                }
            }
            else -> return false
        }
        return true
    }
    private fun updatePictureInPicture() {
        if (supportsPictureInPicture()) runCatching { configurePlayerPictureInPicture(playback.state.value, videoBounds) }
    }
    private fun updateVideoBounds(bounds: IntRect) { if (!pictureInPicture && bounds != videoBounds) { videoBounds = bounds; updatePictureInPicture() } }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && supportsPictureInPicture() && playback.state.value.canEnterPictureInPicture) {
            runCatching { configurePlayerPictureInPicture(playback.state.value, videoBounds, enter = true) }
        }
    }
    @RequiresApi(Build.VERSION_CODES.O)
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pictureInPicture = isInPictureInPictureMode
        if (isInPictureInPictureMode) playback.endDoubleSpeed()
    }
    private fun captureReminderIntent(incoming: Intent?) {
        if (incoming?.action == OfflineDownloadService.Show) {
            if (::playback.isInitialized) playback.fullscreen(false)
            library.navigate(Section.Offline)
            incoming.action = Intent.ACTION_MAIN
            return
        }
        if (incoming?.action !in listOf(ReminderActions.Show, ReminderActions.Watch)) return
        val id = incoming?.getStringExtra(ReminderActions.Id)?.takeIf { it.length <= 100 } ?: return
        pendingReminder = id to (incoming.action == ReminderActions.Watch)
        incoming.action = Intent.ACTION_MAIN; incoming.removeExtra(ReminderActions.Id)
    }
    private fun openPendingReminder() {
        val pending = pendingReminder ?: return
        pendingReminder = null
        if (pending.second) library.watchReminder(pending.first) { playback.play(it) }
        else lifecycleScope.launch {
            if (!withContext(Dispatchers.IO) { library.reminders.showAgain(pending.first) }) library.message("This programme reminder has expired or was dismissed.")
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startup?.cancel()
        startLastChannel = BuildConfig.IS_FIRE_TV && intent.action == Intent.ACTION_MAIN
        captureReminderIntent(intent)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) openPendingReminder()
    }
    override fun onStart() { super.onStart(); playback.onVisible(); openPendingReminder() }
    override fun onResume() {
        super.onResume()
        if (startLastChannel && playback.state.value.playing == null) {
            startup = lifecycleScope.launch {
                val channel = withContext(Dispatchers.IO) { library.repository.tvStartupChannel() } ?: return@launch
                if (playback.state.value.playing == null && library.state.value.detail == null) playback.recall(channel)
            }
        }
        startLastChannel = false
    }
    override fun onUserInteraction() {
        super.onUserInteraction()
        // A slow catalogue read must never take over once the viewer starts navigating.
        if (startup?.isActive == true) startup?.cancel()
    }
    override fun onPause() { playback.endDoubleSpeed(); super.onPause() }
    override fun onStop() {
        startup?.cancel()
        // A visible PiP window is paused, not stopped. Stop always means hidden.
        playback.onHidden()
        super.onStop()
    }
    override fun onDestroy() {
        if (!BuildConfig.IS_FIRE_TV) unregisterReceiver(pictureInPictureReceiver)
        playback.release()
        super.onDestroy()
    }
}

private data class PlayerLayout(val playing: Playing?, val fullscreen: Boolean, val guide: Boolean, val isPlaying: Boolean, val failed: Boolean)

@Composable private fun PlayerControls(playback: Playback, state: State<PlaybackState>, bounds: Modifier,
                                       recent: List<Channel>, programmes: Map<String, List<Programme>>,
                                       remote: FireTvPlayerData?, openGuide: () -> Unit) {
    val defaults = remember { FireTvPlayerData() }
    PlayerOverlay(playback, state.value, bounds, recent, programmes, remote = remote ?: defaults, openGuide = openGuide)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable fun TellyHoApp(viewModel: LibraryViewModel, playback: Playback, pictureInPicture: Boolean = false, videoBounds: (IntRect) -> Unit = {}) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val playbackState = playback.state.collectAsStateWithLifecycle()
    // Position ticks belong to the transport controls, not the guide, library or video surface.
    val player by remember(playbackState) { derivedStateOf(structuralEqualityPolicy()) {
        with(playbackState.value) { PlayerLayout(playing, fullscreen, guide, isPlaying, error.isNotBlank()) }
    } }
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val offline = remember(context) { (context.applicationContext as TellyHoApplication).offline }
    val downloadedIds by remember(offline) { offline.state.map { it.items.map { item -> item.id }.toSet() }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = emptySet())
    val appUpdates = if (BuildConfig.UPDATE_REPOSITORY_ID.isNotBlank()) remember(context) { appUpdateController(context) } else null
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun openOffline() { playback.fullscreen(false); viewModel.navigate(Section.Offline) }
    val downloadNotificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed) viewModel.message("You can follow download progress in Offline.")
    }
    var downloadError by remember(state.detail?.id) { mutableStateOf("") }
    fun requestDownloadNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !viewModel.repository.preferences.getBoolean("askedDownloadNotifications", false)) {
            viewModel.repository.preferences.edit { putBoolean("askedDownloadNotifications", true) }
            downloadNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    fun downloadTitle(item: Channel) {
        downloadError = ""
        val parent = state.detail?.id
        scope.launch {
            try {
                offline.enqueue(item)
                requestDownloadNotifications()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val notice = if (error is OfflineTransferException) error.message.orEmpty() else "Couldn’t queue this download. Check storage and source availability."
                if (parent == viewModel.state.value.detail?.id) downloadError = notice else viewModel.message(notice)
            }
        }
    }
    fun downloadProgramme(channel: Channel, programme: Programme) {
        scope.launch {
            try {
                val progress = withContext(Dispatchers.IO) { viewModel.repository.store.archivePosition(channel.id, programme, includeCompleted = true) }
                offline.enqueue(channel, programme, progress)
                requestDownloadNotifications()
                if (snackbar.showSnackbar("Added to your offline downloads", actionLabel = "View") == SnackbarResult.ActionPerformed) openOffline()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                viewModel.message("This programme could not be queued. Check that it has finished, catch-up is available and there is enough storage.")
            }
        }
    }
    var playerBounds by remember { mutableStateOf(IntRect.Zero) }
    var showSource by remember { mutableStateOf(false) }
    var editingSource by remember { mutableStateOf<Source?>(null) }
    var editingConnection by remember { mutableStateOf<Connection?>(null) }
    var returnToPhone by remember { mutableStateOf(false) }
    var showReminders by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val accessibility = LocalAccessibilityManager.current
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        viewModel.message(if (allowed) {
            if (viewModel.reminders.preciseTimingAllowed()) "Notifications enabled." else "Notifications enabled. Open the bell to allow precise timing."
        } else "Reminders will still appear in Telly Ho!")
    }
    fun enableNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            val asked = viewModel.repository.preferences.getBoolean("askedReminderNotifications", false)
            if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED && (!asked || activity.shouldShowRequestPermissionRationale(permission))) {
                viewModel.repository.preferences.edit { putBoolean("askedReminderNotifications", true) }
                notificationPermission.launch(permission)
                return
            }
        }
        val settings = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
        if (!launchSystemScreen { context.startActivity(settings) }) {
            showReminders = false
            viewModel.message("This device has no notification settings screen for Telly Ho!. Reminders are available in the app.")
        }
    }
    fun followProgramme(title: String) {
        val adding = state.followed.none { it.equals(title, ignoreCase = true) }
        viewModel.follow(title)
        if (adding && Build.VERSION.SDK_INT >= 33 && !viewModel.reminders.notificationsAllowed() &&
            !viewModel.repository.preferences.getBoolean("askedReminderNotifications", false)) enableNotifications()
    }
    fun bookReminder(channel: Channel, programme: Programme) {
        viewModel.toggleReminder(channel, programme) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !viewModel.repository.preferences.getBoolean("askedReminderNotifications", false)) enableNotifications()
            else if (!viewModel.reminders.notificationsAllowed()) viewModel.message("Reminder saved. Enable notifications under Programme reminders for alerts outside the app.")
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch { try {
            withContext(Dispatchers.IO) { val text = FavouriteBackup.export(viewModel.repository.store); context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(text) } ?: error("Could not open this file.") }
            viewModel.message("Favourite list saved. Provider passwords were excluded.")
        } catch (_: Exception) { viewModel.message("The favourite list could not be saved. Try another location.") } }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { try {
            val count = withContext(Dispatchers.IO) {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    val result = StringBuilder(); val buffer = CharArray(8192)
                    while (true) { val size = reader.read(buffer); if (size < 0) break; result.append(buffer, 0, size); require(result.length <= 2_000_000) { "The favourite list is too large." } }
                    result.toString()
                } ?: error("Could not open this file.")
                FavouriteBackup.restore(viewModel.repository.store, text)
            }
            viewModel.repository.changed(); viewModel.message("Restored $count favourites. Your existing list was kept.")
        } catch (_: Exception) { viewModel.message("The favourite list could not be restored. Add the matching provider first and choose a Telly Ho! export file.") } }
    }
    fun openFavouriteFilePicker(launch: () -> Unit) {
        if (!launchSystemScreen(launch)) viewModel.message("This device needs a system file picker to save or restore favourites.")
    }
    fun edit(source: Source?) {
        scope.launch {
            try { editingConnection = if (source != null) withContext(Dispatchers.IO) { viewModel.repository.store.connection(source.id) } else null; editingSource = source; showSource = true }
            catch (_: Exception) { viewModel.message("The provider details could not be unlocked on this phone.") }
        }
    }
    val tvSession = if (BuildConfig.IS_FIRE_TV) remember { FireTvGuideSession() } else null
    var setupFavourites by remember { mutableStateOf(false) }
    var reorderFavourites by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    val openFavouriteSetup: (() -> Unit)? = if (tvSession == null) null else { { setupFavourites = true } }
    var railRequest by remember { mutableIntStateOf(0) }
    var railFocused by remember { mutableStateOf(false) }
    var enterSection by remember { mutableStateOf<Section?>(null) }
    val tvPosters = if (tvSession != null && (state.section == Section.Movies || state.section == Section.Series)) {
        remember(state.section) { FireTvPosterReturn() }
    } else null
    var playbackSettings by remember { mutableStateOf(false) }
    var pictureSize by remember { mutableStateOf(if (BuildConfig.IS_FIRE_TV)
        viewModel.repository.preferences.getString("tvPicture", "Fit") ?: "Fit" else "Fit") }
    val remote = if (tvSession != null && player.fullscreen && !player.guide && player.playing != null) {
        fireTvPlayerData(viewModel, state, playback, requireNotNull(player.playing), pictureSize, {
            pictureSize = when (pictureSize) { "Fit" -> "Zoom"; "Zoom" -> "Stretch"; else -> "Fit" }
            viewModel.repository.preferences.edit { putString("tvPicture", pictureSize) }
        }, settings = {
            playbackSettings = true
            playback.fullscreen(false)
            viewModel.navigate(Section.Settings)
        }) { filters, channel, index ->
            tvSession.focusNow(channel?.id)
            viewModel.openTvGuide(filters, index, channel?.id)
            playback.guide(true)
        }
    } else null
    fun openGuide() {
        if (remote != null) {
            remote.showGuide()
            return
        }
        viewModel.openGuide()
        playback.guide(true)
    }
    fun showGuideMenus() {
        tvSession?.focusRail()
        railRequest++
        playback.fullscreen(false)
        returnToPhone = true
    }
    fun watchFromGuide(channel: Channel, programme: Programme?, restart: Boolean = false) {
        playback.play(channel, programme, resume = !restart && programme?.current() != true)
        if (BuildConfig.IS_FIRE_TV) playback.guide(true)
    }
    fun jumpChannel(channel: Channel, programme: Programme) {
        tvSession?.focusChannel(channel.id, programme.start)
        viewModel.jumpChannel(channel, programme)
    }
    // Keep a single video surface between guide layouts. Other TV sections release the stream entirely.
    val showVideo = player.playing != null && (!BuildConfig.IS_FIRE_TV || state.section == Section.Guide ||
        player.fullscreen && !player.guide)
    if (player.playing != null && !showVideo) LaunchedEffect(player.playing) {
        val current = playback.state.value
        if ((!current.fullscreen || current.guide) && viewModel.state.value.section != Section.Guide) playback.stop()
    }
    val playingId = player.playing?.item?.id?.takeUnless { BuildConfig.IS_FIRE_TV && player.failed }
    val returnToVideo: (() -> Unit)? = if (player.playing != null) playback::fullscreenVideo else null
    LaunchedEffect(state.section, player.fullscreen) { if (state.section != Section.Guide || player.fullscreen) returnToPhone = false }
    LaunchedEffect(state.message) { if (state.message.isNotBlank()) { snackbar.showSnackbar(state.message); viewModel.clearMessage() } }
    LaunchedEffect(viewModel) { viewModel.favouriteFeedback.collectLatest { message ->
        snackbar.currentSnackbarData?.dismiss()
        val duration = accessibility?.calculateRecommendedTimeoutMillis(1800, containsIcons = false, containsText = true, containsControls = false) ?: 1800
        withTimeoutOrNull(duration) { snackbar.showSnackbar(message, duration = SnackbarDuration.Indefinite) }
    } }
    LaunchedEffect(player.fullscreen, pictureInPicture) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (player.fullscreen || pictureInPicture) { controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; controller.hide(WindowInsetsCompat.Type.systemBars()) }
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }
    LaunchedEffect(player.isPlaying) { if (player.isPlaying) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    LaunchedEffect(playerBounds) { videoBounds(playerBounds) }
    val contentToRail = BuildConfig.IS_FIRE_TV && !railFocused
    BackHandler(enabled = showSource || showReminders || state.detail != null || player.fullscreen || tvSession != null ||
        (!BuildConfig.IS_FIRE_TV && !returnToPhone && state.section != Section.Home)) {
        when {
            showReminders -> showReminders = false
            showSource -> { showSource = false; editingSource = null; editingConnection = null }
            state.detail != null -> viewModel.closeDetails()
            player.fullscreen && player.guide -> showGuideMenus()
            player.fullscreen && player.playing?.item?.type == "live" -> openGuide()
            player.fullscreen && BuildConfig.IS_FIRE_TV && state.section != Section.Guide -> playback.stop()
            player.fullscreen -> playback.fullscreen(false)
            contentToRail && state.section == Section.Guide -> showGuideMenus()
            contentToRail -> { enterSection = null; railRequest++ }
            tvSession != null -> confirmExit = true
            else -> viewModel.back()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Background)) {
        val expanded = if (BuildConfig.IS_FIRE_TV) railFocused else maxWidth >= 900.dp
        val containerWidth = maxWidth
        val containerHeight = maxHeight
        val isLandscape = maxWidth > maxHeight
        val phone = !BuildConfig.IS_FIRE_TV && maxWidth < 600.dp && !isLandscape
        val showPhoneTabs = phone && !player.fullscreen && !pictureInPicture && WindowInsets.ime.getBottom(density) == 0
        val bannerInset = if (showPhoneTabs) 78.dp else 12.dp
        fun navigate(section: Section) {
            returnToPhone = false
            playbackSettings = false
            if (tvSession != null) {
                enterSection = section.takeUnless { it == Section.Guide }
                if (section == Section.Guide) {
                    tvSession.focusNow(playingId?.takeIf { id -> state.items.any { it.id == id } })
                    if (state.section != Section.Guide) {
                        viewModel.openGuide()
                        return
                    }
                    viewModel.guideTime(System.currentTimeMillis())
                }
            }
            viewModel.navigate(section)
        }
        fun selectOnRail(section: Section) {
            returnToPhone = false
            playbackSettings = false
            enterSection = null
            tvSession?.focusRail()
            viewModel.navigate(section)
        }
        val previewWidth = if (isLandscape) (containerHeight * .28f * (16f / 9)).coerceAtMost(containerWidth * .4f) else containerWidth * .52f
        if (!player.fullscreen && !pictureInPicture) {
            LibraryBackdrop(state.section)
        }
        if (pictureInPicture && player.playing != null) {
            PlayerAnchor(Modifier.fillMaxSize()) { playerBounds = it }
        } else if (player.fullscreen && showVideo) {
            if (player.guide) Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(if (tvSession != null) 6.dp else 10.dp)) {
                if (tvSession?.groups == true) FireTvGroupDrawer(viewModel, state, tvSession, ::showGuideMenus) { setupFavourites = true }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    GuidePreview(player, playback, previewWidth, { playerBounds = it }, ::showGuideMenus, tvSession)
                    GuideScreen(state, true, viewModel::filter, { channel, programme -> watchFromGuide(channel, programme) }, viewModel::favourite, viewModel::guideTime, viewModel::more, modifier = Modifier.weight(1f), playingId = playingId, viewportTime = viewModel::guideViewport, remind = ::bookReminder, extendGuide = viewModel::extendVisibleGuide,
                        download = ::downloadProgramme, downloadedIds = downloadedIds, openOffline = ::openOffline, prefetchGuide = viewModel::prefetchGuide, refresh = viewModel::refresh, follow = ::followProgramme,
                        fromStart = { channel, programme -> watchFromGuide(channel, programme, true) },
                        tvSession = tvSession, returnToVideo = returnToVideo, playingProgramme = player.playing?.programme, openMainMenu = ::showGuideMenus,
                        setupFavourites = openFavouriteSetup, externalGroups = true, reorderFavourites = { reorderFavourites = true })
                }
            } else PlayerAnchor(Modifier.fillMaxSize()) { playerBounds = it }
        } else Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val showRail = !phone && (tvSession == null || state.section != Section.Guide || tvSession.inRail)
            if (showRail) NavigationRail(state.section, expanded, railRequest, { railFocused = it }, {
                enterSection = null
                if (state.section == Section.Guide && tvSession?.inRail == false) tvSession.focusRail()
            },
                openFilters = if (tvSession != null && state.section == Section.Guide && !state.loading) {
                    { tvSession.focusGrid(); tvSession.openTools() }
                } else null, restoringPoster = tvPosters?.pending?.let { position ->
                    !state.loading && state.items.any(position::matches)
                } == true, select = if (tvSession == null) null else ::selectOnRail, navigate = ::navigate)
            if (tvSession?.groups == true && state.section == Section.Guide) {
                FireTvGroupDrawer(viewModel, state, tvSession, ::showGuideMenus) { setupFavourites = true }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (expanded) 26.dp else if (phone && state.section == Section.Guide) 10.dp else 16.dp)) {
                if (!(isLandscape && (state.section == Section.Guide || containerHeight < 500.dp))) {
                    LibraryHeader(state, phone, expanded, ::navigate) { showReminders = true }
                }
                if (showVideo) {
                    if (state.section == Section.Guide) GuidePreview(player, playback, previewWidth, { playerBounds = it }, ::showGuideMenus, tvSession)
                    else {
                        PlayerAnchor(Modifier.fillMaxWidth().heightIn(max = if (isLandscape) 140.dp else 230.dp).aspectRatio(16f / 9).clip(RoundedCornerShape(9.dp))) { playerBounds = it }
                        Spacer(Modifier.height(10.dp))
                    }
                }
                val sectionFocus = remember(state.section) { FocusRequester() }
                val sectionTarget = if (tvSession != null && state.section != Section.Guide) Modifier
                    .focusRequester(sectionFocus).focusProperties {
                        onExit = { sectionFocus.saveFocusedChild() }
                        onEnter = { if (sectionFocus.restoreFocusedChild()) cancelFocusChange() }
                    }.focusGroup() else Modifier
                Box(Modifier.weight(1f).fillMaxWidth().then(sectionTarget)) {
                    if (!state.loading && enterSection == state.section) LaunchedEffect(sectionFocus) {
                        enterSection = null
                        sectionFocus.requestFocus()
                    }
                    if (state.loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    else when (state.section) {
                        Section.Home -> {
                            val ready by remember(offline) { offline.state.map { it.items.filter { item -> item.status == OfflineStatus.Ready } }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = emptyList())
                            HomeScreen(state, { channel, programme -> playback.play(channel, programme) }, viewModel::details, { navigate(Section.Settings); edit(null) }, ::navigate,
                                ready, { playback.playOffline(it) })
                        }
                        Section.Discover, Section.MyList -> DiscoverScreen(state, viewModel::details, ::navigate, playback::playGuide,
                            ::bookReminder, ::followProgramme, ::downloadProgramme, downloadedIds, ::openOffline, ::jumpChannel)
                        Section.Guide -> GuideScreen(state, false, viewModel::filter, { channel, programme -> watchFromGuide(channel, programme) }, viewModel::favourite, viewModel::guideTime, viewModel::more, playingId = playingId, viewportTime = viewModel::guideViewport, remind = ::bookReminder, extendGuide = viewModel::extendVisibleGuide,
                            download = ::downloadProgramme, downloadedIds = downloadedIds, openOffline = ::openOffline, prefetchGuide = viewModel::prefetchGuide, refresh = viewModel::refresh, follow = ::followProgramme,
                            fromStart = { channel, programme -> watchFromGuide(channel, programme, true) },
                            tvSession = tvSession, returnToVideo = returnToVideo, playingProgramme = player.playing?.programme, openMainMenu = ::showGuideMenus,
                            setupFavourites = openFavouriteSetup, externalGroups = true, reorderFavourites = { reorderFavourites = true })
                        Section.Live -> LiveScreen(state, viewModel::filter, playback::playGuide, viewModel::favourite, viewModel::more)
                        Section.Movies, Section.Series -> MediaLibraryScreen(state, viewModel::filter, viewModel::details, viewModel::more, tvPosters)
                        Section.Search -> {
                            val ready by remember(offline) { offline.state.map { it.items.filter { item -> item.status == OfflineStatus.Ready } }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = emptyList())
                            SearchScreen(state, viewModel::filter, viewModel::searchMode, viewModel::details, playback::playGuide, ::jumpChannel, viewModel::more,
                                download = ::downloadProgramme, downloadedIds = downloadedIds, openOffline = ::openOffline, remind = ::bookReminder,
                                follow = ::followProgramme, ready = ready, localPlay = { playback.playOffline(it) })
                        }
                        Section.Offline -> {
                            val saved by offline.state.collectAsStateWithLifecycle()
                            OfflineScreen(saved, { playback.playOffline(it) }, offline::pause, offline::resume,
                                { id -> if (player.playing?.offlineId == id) playback.stop(); offline.remove(id) }, offline::setWifiOnly,
                                {
                                    if (playback.state.value.playing?.let { it.offlineId == null } == true) playback.stop()
                                    offline.startDownloads()
                                }, prioritise = offline::prioritise, setPosition = offline::saveProgress,
                                restart = { playback.playOffline(it, resume = false) }, checkFiles = offline::checkFiles)
                        }
                        Section.Settings -> SettingsScreen(state, viewModel.repository, ::edit, viewModel::refresh, { source -> if ((source.type == "plex" || player.playing?.offlineId == null) && player.playing?.item?.sourceId == source.id) playback.stop(); viewModel.deleteSource(source) }, viewModel::orderFavourites, viewModel::removeFavourite,
                            { openFavouriteFilePicker { export.launch("Telly-Ho-favourites.json") } },
                            { openFavouriteFilePicker { restore.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) } },
                            appUpdates = appUpdates, viewModel = viewModel, playbackTab = playbackSettings, setupFavourites = openFavouriteSetup)
                    }
                }
            }
            if (showPhoneTabs) PhoneNavigation(state.section, ::navigate)
            }
        }
        if (showVideo && playerBounds.width > 0 && playerBounds.height > 0) {
            val bounds = with(density) { Modifier.offset { androidx.compose.ui.unit.IntOffset(playerBounds.left, playerBounds.top) }.size(playerBounds.width.toDp(), playerBounds.height.toDp()) }
            AndroidView(factory = { viewContext -> PlayerView(viewContext).apply {
                this.player = playback.player; useController = false; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setEnableComposeSurfaceSyncWorkaround(true); setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER); setBackgroundColor(android.graphics.Color.BLACK)
                if (BuildConfig.IS_FIRE_TV) { isFocusable = false; descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS }
            } }, modifier = bounds, update = {
                it.player = playback.player
                if (BuildConfig.IS_FIRE_TV) it.resizeMode = when {
                    !player.fullscreen || player.guide -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    pictureSize == "Zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    pictureSize == "Stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            })
            if (!pictureInPicture) PlayerControls(playback, playbackState, bounds, remote?.recent ?: state.recent,
                remote?.programmes ?: state.homeProgrammes, remote, ::openGuide)
        }
        if (!pictureInPicture) SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(start = 12.dp, end = 12.dp, bottom = bannerInset))
        val reminder = state.reminders.firstOrNull { it.delivered && !it.shown && it.end > System.currentTimeMillis() }
        val blocked = tvSession != null && (confirmExit || setupFavourites || reorderFavourites || showSource ||
            showReminders || state.detail != null || appUpdates?.prompt != null)
        if (reminder != null && !blocked && !pictureInPicture && lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
            val watch: () -> Unit = { viewModel.watchReminder(reminder.id) { playback.play(it) } }
            val dismiss: () -> Unit = { viewModel.dismissReminder(reminder.id) }
            val seen: () -> Unit = { viewModel.seenReminder(reminder.id) }
            if (tvSession != null) FireTvReminderBanner(reminder, watch, dismiss, seen)
            else ProgrammeReminderBanner(reminder, watch, dismiss, seen,
                Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 12.dp, end = 12.dp, bottom = if (player.fullscreen && !player.guide) 72.dp else bannerInset))
        }
    }
    if (appUpdates != null) {
        val active = lifecycleState == Lifecycle.State.RESUMED && !pictureInPicture
        val idle = active && player.playing == null
        val tvMenu = active && tvSession != null && railFocused && !player.fullscreen
        val canPrompt = (idle || tvMenu) && !confirmExit && LocalWindowInfo.current.isWindowFocused && !state.loading && !showSource && !showReminders && !setupFavourites && !reorderFavourites && state.detail == null &&
            state.section != Section.Settings && WindowInsets.ime.getBottom(density) == 0 &&
            state.reminders.none { it.delivered && !it.shown && it.end > System.currentTimeMillis() }
        AppUpdateHost(appUpdates, canCheck = (idle || active && tvSession != null) && !BuildConfig.DEBUG, canPrompt = canPrompt) { apk -> launchAppUpdate(activity, apk) }
    }
    if (confirmExit && tvSession != null) {
        val stay = remember { FocusRequester() }
        AlertDialog(onDismissRequest = { confirmExit = false },
            title = { Text("Leave Telly Ho!") },
            text = { Text(if (player.playing == null) "Return to Fire TV?" else "Leaving will stop playback.") },
            dismissButton = {
                TextButton(onClick = { confirmExit = false }, modifier = Modifier.focusRequester(stay).fireTvFocus()) { Text("Stay") }
                LaunchedEffect(Unit) { stay.requestFocus() }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmExit = false
                    playback.stop()
                    activity.finish()
                }, modifier = Modifier.fireTvFocus()) { Text("Exit") }
            })
    }
    if (reorderFavourites && tvSession != null) FireTvFavouriteReorder(viewModel, tvSession.position?.channelId) {
        reorderFavourites = false
        tvSession.focusGrid()
    }
    if (setupFavourites && tvSession != null) FireTvFavouriteSetup(viewModel,
        initialChannelId = tvSession.position?.channelId?.takeIf { state.section == Section.Guide },
        onViewFavourites = { tvSession.focusChannel(it) }) {
        setupFavourites = false
        tvSession.focusGrid()
    }
    if (showSource) SourceDialog(editingSource, editingConnection, {
        showSource = false
        editingSource = null
        editingConnection = null
    }, { id, name, type, connection, done ->
        val previous = editingSource
        if (previous?.type == "plex" && type == "plex") {
            viewModel.changePlexProfile(previous.id, connection) {
                if (playback.state.value.playing?.item?.sourceId == previous.id) playback.stop()
                done()
            }
        } else viewModel.saveSource(id, name, type, connection, done)
    }, allowPlex = state.sources.none { it.type == "plex" }, hidden = pictureInPicture)
    if (state.detail != null && !pictureInPicture) {
        val mediaStatus by remember(offline) {
            offline.state.map { downloads -> downloads.items.filter { it.isVod }.associate { it.mediaId to it.status } }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = emptyMap())
        DetailsDialog(state, viewModel::closeDetails, viewModel::toggleSaved, viewModel::separate,
            mediaStatus, ::downloadTitle, ::openOffline, downloadError) { item, resume ->
            tvPosters?.startPlayback()
            playback.play(item, resume = resume)
        }
    }
    if (showReminders && !pictureInPicture) ProgrammeReminderDialog(state.reminders, viewModel.reminders.notificationsAllowed(), viewModel.reminders.preciseTimingAllowed(),
        close = { showReminders = false }, watch = { id -> viewModel.watchReminder(id) { playback.play(it) } }, dismiss = viewModel::dismissReminder,
        enableNotifications = ::enableNotifications, enableTiming = {
            if (!openReminderTimingSettings(context)) {
                showReminders = false
                viewModel.message("This device manages reminder timing automatically.")
            }
        })
}

fun Playback.playGuide(channel: Channel, programme: Programme?) = play(channel, programme, resume = programme?.current() != true)

@Composable private fun PlayerAnchor(modifier: Modifier, bounds: (IntRect) -> Unit) {
    Box(modifier.onGloballyPositioned { coordinates ->
        val position = coordinates.positionInRoot()
        bounds(IntRect(position.x.roundToInt(), position.y.roundToInt(), position.x.roundToInt() + coordinates.size.width, position.y.roundToInt() + coordinates.size.height))
    }.background(Color.Black))
}
@Composable private fun GuidePreview(player: PlayerLayout, playback: Playback, width: androidx.compose.ui.unit.Dp, bounds: (IntRect) -> Unit,
                                     showMenus: () -> Unit, session: FireTvGuideSession?) {
    if (session != null) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp).onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        if (event.keyCode == KeyEvent.KEYCODE_MENU) session.openTools() else session.focusGrid()
                    }
                    true
                }
                else -> false
            }
        }, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PlayerAnchor(Modifier.width(width).aspectRatio(16f / 9).clip(RoundedCornerShape(8.dp)), bounds)
            val highlighted = session.highlighted
            val channel = highlighted?.first ?: player.playing?.item
            val programme = highlighted?.second ?: player.playing?.programme?.takeIf { channel?.id == player.playing?.item?.id }
            Column(Modifier.weight(1f).heightIn(max = width * (9f / 16)).padding(top = 4.dp).clearAndSetSemantics {
                contentDescription = listOfNotNull(channel?.name, programme?.title, programme?.let(::programmeTime),
                    programme?.description).joinToString(" · ")
            }) {
                Text(programme?.title ?: channel?.name.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 23.sp)
                if (programme != null) {
                    val time = remember(programme.start, programme.end) { programmeTime(programme) }
                    Text("${channel?.name.orEmpty()}   ·   $time", modifier = Modifier.padding(vertical = 4.dp),
                        color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Text("No programme information", color = Muted, fontSize = 13.sp)
                }
                if (!programme?.description.isNullOrBlank()) Text(programme?.description.orEmpty(), color = Muted, fontSize = 13.sp,
                    lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (channel?.id != player.playing?.item?.id) Text("Playing  ·  ${player.playing?.item?.name.orEmpty()}",
                    color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
            }
            if (!session.groups) Column(horizontalAlignment = Alignment.End) {
                Button(onClick = playback::fullscreenVideo, contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.fireTvFocus()) {
                    Icon(Icons.Outlined.Fullscreen, null, Modifier.size(20.dp))
                    Text(" Full screen", fontSize = 13.sp)
                }
                val prefs = (LocalContext.current.applicationContext as TellyHoApplication).repository.preferences
                if (remember(prefs) { FireTvRemoteSettings.load(prefs).showHints }) {
                    Text("Hold Back for full screen", color = Muted, fontSize = 11.sp)
                    Text("Back  ·  Now, groups, menu", color = Mint, fontSize = 11.sp)
                }
            }
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        val wide = maxWidth >= 600.dp
        val previewWidth = width.coerceAtMost(maxWidth * .52f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PlayerAnchor(Modifier.width(previewWidth).aspectRatio(16f / 9).clip(RoundedCornerShape(6.dp)), bounds)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                val title = player.playing?.programme?.title ?: player.playing?.item?.name.orEmpty()
                if (!wide) Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                    if (wide) Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(end = 12.dp))
                    Button(onClick = playback::fullscreenVideo, contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.height(48.dp).fireTvFocus()) {
                        Icon(Icons.Outlined.Fullscreen, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Full screen", fontSize = 12.sp, maxLines = 1)
                    }
                }
                if (player.fullscreen) TextButton(onClick = showMenus, contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.height(48.dp).fireTvFocus()) {
                    Icon(Icons.AutoMirrored.Outlined.MenuOpen, null, Modifier.size(17.dp)); Spacer(Modifier.width(5.dp)); Text("Show menu", fontSize = 11.sp)
                }
                if (wide && !BuildConfig.IS_FIRE_TV) Text("Or double-tap the video", fontSize = 10.sp, color = Muted)
                if (wide && BuildConfig.IS_FIRE_TV) Text("Hold Back for full screen", fontSize = 10.sp, color = Muted)
            }
        }
    }
}
@Composable internal fun NavigationRail(selected: Section, expanded: Boolean, request: Int = 0, focus: (Boolean) -> Unit = {},
                                        cancelEntry: () -> Unit = {}, openFilters: (() -> Unit)? = null,
                                        restoringPoster: Boolean = false, select: ((Section) -> Unit)? = null, navigate: (Section) -> Unit) {
    val targets = remember { Section.entries.associateWith { FocusRequester() } }
    val initialFocus = targets.getValue(selected)
    val inputMode = LocalInputModeManager.current
    val remoteNavigation = if (BuildConfig.IS_FIRE_TV) Modifier.onFocusChanged { focus(it.hasFocus) }.onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) cancelEntry()
        false
    }.focusProperties {
        onEnter = {
            if (requestedFocusDirection == FocusDirection.Left) initialFocus.requestFocus()
        }
        onExit = {
            if (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down) cancelFocusChange()
        }
    }.focusGroup() else Modifier
    val icons = sectionIcons
    Column(Modifier.width(if (expanded) 208.dp else 58.dp).fillMaxHeight().then(remoteNavigation).semantics { contentDescription = "Main navigation" }.background(Panel).padding(horizontal = if (expanded) 12.dp else 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().height(78.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center) {
            if (expanded) Wordmark() else Icon(painterResource(R.drawable.ic_telly_ho_foreground), stringResource(R.string.app_name), tint = Color.Unspecified, modifier = Modifier.size(42.dp))
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            railDestinations.forEach { section ->
                NavigationItem(section, icons.getValue(section), selected == section, expanded, targets.getValue(section),
                    if (section == Section.Guide) openFilters else null, select, navigate)
            }
        }
        NavigationItem(Section.Settings, icons.getValue(Section.Settings), selected == Section.Settings, expanded,
            targets.getValue(Section.Settings), null, select, navigate)

    }
    LaunchedEffect(request) {
        if (BuildConfig.IS_FIRE_TV) {
            inputMode.requestInputMode(InputMode.Keyboard)
            // Expanding the rail here would reflow the grid before it could restore its exact row.
            if (!restoringPoster) initialFocus.requestFocus()
        }
    }
    if (BuildConfig.IS_FIRE_TV) DisposableEffect(Unit) { onDispose { focus(false) } }
}
@Composable private fun NavigationItem(section: Section, icon: ImageVector, selected: Boolean, expanded: Boolean, target: FocusRequester,
                                        openFilters: (() -> Unit)?, select: ((Section) -> Unit)?, navigate: (Section) -> Unit) {
    val label = section.title
    var focused by remember { mutableStateOf(false) }
    val click: () -> Unit = {
        if (select == null) navigate(section)
        else {
            target.requestFocus()
            select(section)
        }
    }
    val entry = if (!BuildConfig.IS_FIRE_TV) Modifier else {
        val remote = Modifier.onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            val action: () -> Unit = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { -> navigate(section) }
                KeyEvent.KEYCODE_MENU -> openFilters ?: return@onPreviewKeyEvent false
                else -> return@onPreviewKeyEvent false
            }
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) action()
            true
        }
        remote.focusRequester(target).onFocusChanged { focused = it.isFocused }
    }
    Row(Modifier.fillMaxWidth().height(48.dp).padding(vertical = 3.dp).clip(RoundedCornerShape(7.dp)).background(if (selected) Selection else Color.Transparent).then(entry).fireTvFocus().clickable(onClick = click).padding(horizontal = if (expanded) 12.dp else 0.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center) {
        Icon(icon, label, tint = if (selected) Mint else Muted, modifier = Modifier.size(21.dp))
        if (expanded) Text(label, fontSize = 12.sp, color = if (selected) Mint else Foreground, modifier = Modifier.padding(start = 12.dp))
        if (expanded && BuildConfig.IS_FIRE_TV) Spacer(Modifier.weight(1f))
        if (expanded && focused) Icon(Icons.Outlined.ChevronRight, null, tint = Mint, modifier = Modifier.size(17.dp))
    }
}
