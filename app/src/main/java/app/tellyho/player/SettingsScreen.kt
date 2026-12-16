package app.tellyho.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun SettingsScreen(state: LibraryState, repository: LibraryRepository, edit: (Source?) -> Unit, refresh: (Source) -> Unit,
                              delete: (Source) -> Unit, reorder: (List<String>) -> Unit, removeFavourite: (String) -> Unit,
                              exportFavourites: () -> Unit, importFavourites: () -> Unit, appUpdates: AppUpdates? = null,
                              viewModel: LibraryViewModel? = null, playbackTab: Boolean = false, setupFavourites: (() -> Unit)? = null) {
    var tab by remember { mutableStateOf(if (BuildConfig.IS_FIRE_TV && playbackTab) "Playback & app" else "Providers") }
    var removing by remember { mutableStateOf<Source?>(null) }
    var showAudioLicences by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var wifi by remember { mutableStateOf(repository.preferences.getBoolean("wifiRefresh", true)) }
    var autoplay by remember { mutableStateOf(repository.preferences.getBoolean("autoplay", false)) }
    var autoCompatibility by remember { mutableStateOf(repository.preferences.getBoolean("autoCompatibility", true)) }
    var preferPlex by remember { mutableStateOf(repository.preferences.getBoolean("preferPlex", true)) }
    var syncPlex by remember(state.sources.firstOrNull { it.type == "plex" }?.id) { mutableStateOf(repository.preferences.getBoolean("syncPlex", false)) }
    var autoAlternative by remember { mutableStateOf(repository.preferences.getBoolean("autoAlternative", false)) }
    Column {
        PageHeading("Settings")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
            val sections = listOf("Providers", "Favourites", "Playback & app", "Collections")
            items(if (BuildConfig.IS_FIRE_TV) sections + "Remote control" else sections) { item -> Choice(item, item == tab) { tab = item } }
        }
        when (tab) {
            "Providers" -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
                item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("Your connections", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); FilledTonalIconButton(onClick = { edit(null) }, modifier = Modifier.fireTvFocus()) { Icon(Icons.Outlined.Add, "Add provider") } } }
                items(state.sources, key = { it.id }) { source ->
                    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(9.dp)).border(1.dp, Line, RoundedCornerShape(9.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Dns, null, tint = Mint, modifier = Modifier.size(22.dp))
                            val profile by produceState("", source.id, source.syncedAt, source.status) {
                                if (source.type == "plex") value = withContext(Dispatchers.IO) {
                                    runCatching { PlexLink.read(repository.store.connection(source.id)).account.name }.getOrDefault("")
                                }
                            }
                            Column(Modifier.weight(1f).padding(start = 10.dp)) { Text(source.name, fontWeight = FontWeight.SemiBold); Text(when (source.type) { "plex" -> "Plex · " + profile.ifBlank { "Personal media" }; "xtream" -> "Xtream Codes"; else -> "M3U playlist" }, color = Muted, fontSize = 11.sp) }
                            Text(when (source.status) { "syncing" -> "Updating…"; "error" -> "Needs attention"; else -> "Ready" }, color = if (source.status == "error") MaterialTheme.colorScheme.error else Mint, fontSize = 10.sp)
                        }
                        if (source.syncedAt > 0) Text("Updated ${DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(source.syncedAt))}", fontSize = 10.sp, color = Muted)
                        val lastEnd by produceState(0L, source.id, source.syncedAt, source.status) {
                            value = withContext(Dispatchers.IO) { repository.store.latestGuideEnd(source.id) }
                        }
                        if (lastEnd > 0) Text("Latest saved listing ends ${DateTimeFormatter.ofPattern("EEE d MMM, HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(lastEnd))}", fontSize = 11.sp, color = Muted)
                        if (source.error.isNotBlank()) Text(source.error, color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            SmallIcon(Icons.Outlined.Refresh, "Refresh ${source.name}", enabled = source.status != "syncing") { refresh(source) }
                            if (source.type != "plex") SmallIcon(Icons.Outlined.Edit, "Edit ${source.name}", enabled = source.status != "syncing") { edit(source) }
                            else TextButton(onClick = { edit(source) }, enabled = source.status != "syncing", modifier = Modifier.fireTvFocus()) { Text("Switch user") }
                            if (source.type == "plex") TextButton(onClick = { removing = source }, enabled = source.status != "syncing", modifier = Modifier.fireTvFocus()) { Text("Sign out") }
                            else SmallIcon(Icons.Outlined.DeleteOutline, "Remove ${source.name}", enabled = source.status != "syncing") { removing = source }
                        }
                    }
                }
                if (state.sources.isEmpty()) item { QuietEmpty("A place for your channels.", "Connect your provider. No account needed.", actionLabel = "Add a provider", action = { edit(null) }) }
                item { Text("Connections are encrypted on this device. Watch history stays here unless you enable Plex sync.", fontSize = 11.sp, color = Muted, lineHeight = 17.sp) }
            }
            "Remote control" -> FireTvRemotePanel(repository.preferences)
            "Collections" -> if (viewModel != null) CollectionSettings(state.collections, viewModel)
            "Favourites" -> FavouriteSettings(state.favourites, state.sources, reorder, removeFavourite, exportFavourites, importFavourites,
                setupFavourites.takeIf { BuildConfig.IS_FIRE_TV }, viewModel.takeIf { BuildConfig.IS_FIRE_TV })
            else -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                if (appUpdates != null) {
                    AppUpdateSettings(appUpdates) { apk -> launchAppUpdate(context, apk) }
                    HorizontalDivider(color = Line)
                }
                if (state.sources.any { it.type == "plex" }) {
                    Text("Plex", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    SettingSwitch("Prefer Plex", "Start new films and episodes on Plex when available. Resume uses your last version.", preferPlex) {
                        preferPlex = it
                        repository.preferences.edit { putBoolean("preferPlex", it) }
                        repository.changed()
                    }
                    SettingSwitch("Sync Plex watch history", "Send playback progress to your Plex account. Refresh Plex to import progress. IPTV viewing stays private.", syncPlex) {
                        syncPlex = it
                        repository.preferences.edit { putBoolean("syncPlex", it) }
                    }
                    HorizontalDivider(color = Line)
                }
                Text("Playback preferences", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                SettingSwitch("Wait for an unmetered connection", "Applies to automatic daily refreshes. You can refresh manually on any connection.", wifi) {
                    wifi = it; repository.preferences.edit { putBoolean("wifiRefresh", it) }; scheduleRefresh(context, it)
                }
                SettingSwitch("Play the next episode", "Continue to the next episode after a cancellable ten-second countdown.", autoplay) {
                    autoplay = it; repository.preferences.edit { putBoolean("autoplay", it) }
                }
                SettingSwitch("Try another channel version", "After a playback failure, try one matching live stream. Your favourites keep their order.", autoAlternative) {
                    autoAlternative = it; repository.preferences.edit { putBoolean("autoAlternative", it) }
                }
                var choices by remember { mutableStateOf(repository.preferences.all.keys.filter { it.startsWith("channelVersion:") }) }
                if (choices.isNotEmpty()) TextButton(onClick = {
                    repository.preferences.edit { choices.forEach { remove(it) } }
                    choices = emptyList()
                }, modifier = Modifier.fireTvFocus()) { Text("Reset remembered channel versions") }
                SettingSwitch("Try compatibility automatically", "If the video decoder or audio output fails, retry once with alternative decoders.", autoCompatibility) {
                    autoCompatibility = it; repository.preferences.edit { putBoolean("autoCompatibility", it) }
                }
                HorizontalDivider(color = Line)
                if (viewModel != null) {
                    val updating by repository.ratings.updating.collectAsState()
                    val result by repository.ratings.status.collectAsState()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("IMDb ratings", fontWeight = FontWeight.SemiBold)
                        Text("Fill in missing ratings using IMDb’s public ratings file. Matching runs on this device. Use Wi-Fi to save mobile data.",
                            fontSize = 13.sp, color = Muted, lineHeight = 19.sp)
                        OutlinedButton(onClick = viewModel::refreshRatings, enabled = !updating, modifier = Modifier.fireTvFocus()) {
                            Text(if (updating) "Checking ratings…" else "Update IMDb ratings")
                        }
                        if (result.isNotBlank()) Text(result, color = Foreground, fontSize = 13.sp)
                        Text("For personal, non-commercial use. Information courtesy of IMDb (https://www.imdb.com). Used with permission.",
                            fontSize = 11.sp, color = Muted, lineHeight = 16.sp)
                    }
                    HorizontalDivider(color = Line)
                }
                Text("Keep a copy of your favourites", fontWeight = FontWeight.Medium)
                Text("Save your channel list and order to a file, or restore one on this device. Provider passwords and stream addresses are excluded.", color = Muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedButton(onClick = exportFavourites, modifier = Modifier.fireTvFocus()) { Text("Export list") }; OutlinedButton(onClick = importFavourites, modifier = Modifier.fireTvFocus()) { Text("Restore list") } }
                if (appUpdates == null) Text("Telly Ho! · ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 11.sp)
                TextButton(onClick = { showAudioLicences = true }, modifier = Modifier.fireTvFocus()) { Text("Software audio licences") }
            }
        }
    }
    removing?.let { source -> AlertDialog(onDismissRequest = { removing = null }, title = { Text(if (source.type == "plex") "Sign out of Plex?" else "Remove ${source.name}?") }, text = { Text(if (source.type == "plex") "Remove this account’s Plex library, downloads and progress from Telly Ho! on this device. IPTV and your Plex server stay unchanged." else "This removes the provider, its favourites and watch history from this device.") }, confirmButton = { TextButton(onClick = { removing = null; delete(source) }, modifier = Modifier.fireTvFocus()) { Text(if (source.type == "plex") "Sign out" else "Remove provider", color = MaterialTheme.colorScheme.error) } }, dismissButton = { TextButton(onClick = { removing = null }, modifier = Modifier.fireTvFocus()) { Text("Keep provider") } }) }
    if (showAudioLicences) {
        val licences by produceState("Loading…") {
            value = withContext(Dispatchers.IO) {
                listOf("software-audio.txt", "FFmpeg-LGPL-2.1.txt", "FFmpeg-LICENSE.txt", "Media3-Apache-2.0.txt")
                    .joinToString("\n\n") { name -> context.assets.open("licenses/$name").bufferedReader().use { it.readText() } }
            }
        }
        AlertDialog(onDismissRequest = { showAudioLicences = false }, title = { Text("Software audio licences") },
            text = { Text(licences, fontSize = 12.sp, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { showAudioLicences = false }, modifier = Modifier.fireTvFocus()) { Text("Close") } })
    }
}
@Composable private fun SettingSwitch(title: String, description: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) { Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium); Text(description, color = Muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 5.dp)) }
        Switch(checked, change, modifier = Modifier.fireTvFocus())
    }
}
@Composable private fun FavouriteSettings(saved: List<Favourite>, sources: List<Source>, reorder: (List<String>) -> Unit,
                                         remove: (String) -> Unit, export: () -> Unit, restore: () -> Unit,
                                         setup: (() -> Unit)?, tvLibrary: LibraryViewModel?) {
    var items by remember(saved) { mutableStateOf(saved) }
    var reorderTarget by remember { mutableStateOf<String?>(null) }
    val firstMovable = remember(tvLibrary, saved) {
        if (tvLibrary == null) null
        else saved.asSequence().mapNotNull { it.channel }.take(2).toList().takeIf { it.size == 2 }?.first()
    }
    if (tvLibrary != null && reorderTarget != null) {
        FireTvFavouriteReorder(tvLibrary, reorderTarget) { reorderTarget = null }
    }
    val rowPixels = with(LocalDensity.current) { 66.dp.toPx() }
    fun move(id: String, by: Int) {
        val from = items.indexOfFirst { it.id == id }
        val target = from + by
        if (from < 0 || target !in items.indices) return
        items = items.toMutableList().apply { add(target, removeAt(from)) }
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (setup == null) Text("Your channels, your order", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            else {
                FilledTonalButton(onClick = setup, modifier = Modifier.fireTvFocus()) {
                    Icon(Icons.Outlined.FavoriteBorder, null, Modifier.size(17.dp))
                    Text("Set up favourites", modifier = Modifier.padding(start = 7.dp), fontSize = 13.sp)
                }
                if (firstMovable != null) FilledTonalButton(onClick = { reorderTarget = firstMovable.id },
                    modifier = Modifier.fireTvFocus()) {
                    Icon(Icons.Outlined.SwapVert, null, Modifier.size(17.dp))
                    Text("Reorder favourites", modifier = Modifier.padding(start = 7.dp), fontSize = 13.sp)
                }
            }
        }
        val orderHint = when {
            !BuildConfig.IS_FIRE_TV -> "Hold a handle to drag, or use the arrows."
            firstMovable != null -> "Select the move icon beside a channel to start reordering there."
            else -> "Save at least two available channels to reorder them."
        }
        Text("$orderHint Your order saves automatically. Missing channels stay in this list and reconnect when available.", color = Muted, fontSize = 11.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 7.dp, bottom = 14.dp))
        if (items.isEmpty()) QuietEmpty("Keep your channels close.", if (setup == null) "Use the hearts in Live TV to add favourites."
            else "Choose Set up favourites here or hold Select on a channel name in the guide.", icon = Icons.Outlined.FavoriteBorder)
        LazyColumn(Modifier.weight(1f, fill = false).border(1.dp, Line, RoundedCornerShape(8.dp)), contentPadding = PaddingValues(vertical = 3.dp)) {
            items(items, key = { it.id }) { favourite ->
                val position = items.indexOfFirst { it.id == favourite.id }
                var dragOffset by remember(favourite.id) { mutableFloatStateOf(0f) }
                Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).background(Panel).padding(horizontal = 3.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!BuildConfig.IS_FIRE_TV) Icon(Icons.Outlined.DragIndicator, "Drag ${favourite.name}", tint = Muted, modifier = Modifier.size(30.dp).pointerInput(favourite.id) {
                        detectDragGesturesAfterLongPress(onDragStart = { dragOffset = 0f }, onDragEnd = { reorder(items.map { it.id }); dragOffset = 0f }, onDragCancel = { items = saved }) { change, amount ->
                            change.consume(); dragOffset += amount.y
                            if (dragOffset > rowPixels) { move(favourite.id, 1); dragOffset = 0f } else if (dragOffset < -rowPixels) { move(favourite.id, -1); dragOffset = 0f }
                        }
                    })
                    Text("${position + 1}", fontSize = 10.sp, color = Muted, modifier = Modifier.width(24.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(favourite.channel?.name ?: favourite.name, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (favourite.channel == null) "Unavailable · kept in your list" else sources.find { it.id == favourite.sourceId }?.name.orEmpty(), fontSize = 9.sp, color = if (favourite.channel == null) MaterialTheme.colorScheme.error else Muted)
                    }
                    if (!BuildConfig.IS_FIRE_TV) {
                        SmallIcon(Icons.Outlined.ArrowUpward, "Move ${favourite.name} up", enabled = position > 0, modifier = Modifier.width(36.dp)) { move(favourite.id, -1); reorder(items.map { it.id }) }
                        SmallIcon(Icons.Outlined.ArrowDownward, "Move ${favourite.name} down", enabled = position < items.lastIndex, modifier = Modifier.width(36.dp)) { move(favourite.id, 1); reorder(items.map { it.id }) }
                    } else if (firstMovable != null && favourite.channel != null) {
                        SmallIcon(Icons.Outlined.SwapVert, "Reorder ${favourite.channel.name}", modifier = Modifier.width(42.dp)) {
                            reorderTarget = favourite.channel.id
                        }
                    }
                    SmallIcon(Icons.Outlined.DeleteOutline, "Remove ${favourite.name} from favourites", modifier = Modifier.width(36.dp)) { remove(favourite.id) }
                }
                HorizontalDivider(color = Line)
            }
        }
        Text("${items.size} favourite channels", color = Mint, fontSize = 11.sp, modifier = Modifier.padding(vertical = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) { OutlinedButton(onClick = export, modifier = Modifier.fireTvFocus()) { Text("Export list", fontSize = 11.sp) }; OutlinedButton(onClick = restore, modifier = Modifier.fireTvFocus()) { Text("Restore list", fontSize = 11.sp) } }
    }
}

@Composable fun SourceDialog(source: Source?, connection: Connection?, dismiss: () -> Unit, save: (String, String, String, Connection, () -> Unit) -> Unit, allowPlex: Boolean = true, hidden: Boolean = false) {
    val id = remember { source?.id ?: newId() }
    var name by remember { mutableStateOf(source?.name.orEmpty()) }
    var type by remember { mutableStateOf(source?.type ?: "xtream") }
    var address by remember { mutableStateOf(connection?.address.orEmpty()) }
    var username by remember { mutableStateOf(connection?.username.orEmpty()) }
    var password by remember { mutableStateOf(connection?.password.orEmpty()) }
    var epg by remember { mutableStateOf(connection?.epg.orEmpty()) }
    var userAgent by remember { mutableStateOf(connection?.userAgent.orEmpty()) }
    var advanced by remember { mutableStateOf(connection?.userAgent?.isNotBlank() == true) }
    var showPassword by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    if (type == "plex") {
        PlexSignIn(dismiss, save, hidden = hidden, existingId = source?.id, existingConnection = connection)
        return
    }
    if (hidden) return
    val userAgentValid = runCatching { validatedProviderUserAgent(userAgent) }.isSuccess
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(14.dp), color = Panel) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) { Text(if (source == null) "Bring your TV with you." else "Edit provider", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); SmallIcon(Icons.Outlined.Close, "Close provider form") { dismiss() } }
                Text("These details stay encrypted on this device.", color = Muted, fontSize = 11.sp)
                LibraryTextField(name, { name = it.take(100) }, label = { Text("Provider name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (source == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Choice("Xtream Codes", type == "xtream") { type = "xtream" }
                        Choice("M3U playlist", type == "m3u") { type = "m3u" }
                    }
                    if (allowPlex) OutlinedButton(onClick = { type = "plex" }, modifier = Modifier.fillMaxWidth().fireTvFocus()) {
                        Icon(Icons.Outlined.ChevronRight, null, tint = PlexGold)
                        Text("Connect Plex")
                    }
                }
                LibraryTextField(address, { address = it.trim() }, label = { Text(if (type == "xtream") "Server address" else "Playlist URL") }, placeholder = { Text("https://provider.example:8080", fontSize = 11.sp) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true, modifier = Modifier.fillMaxWidth())
                if (type == "xtream") {
                    LibraryTextField(username, { username = it }, label = { Text("Provider username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    LibraryTextField(password, { password = it }, label = { Text("Provider password") }, singleLine = true, visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), trailingIcon = { SmallIcon(if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, "Show or hide password") { showPassword = !showPassword } }, modifier = Modifier.fillMaxWidth())
                }
                LibraryTextField(epg, { epg = it.trim() }, label = { Text("Guide URL · optional") }, supportingText = { Text(if (type == "xtream") "Detected automatically unless you enter a different URL." else "Enter your provider’s XMLTV guide URL.", fontSize = 10.sp) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fireTvFocus()) {
                    Icon(if (advanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Advanced connection settings", fontSize = 12.sp)
                }
                if (advanced) LibraryTextField(userAgent, { userAgent = it }, label = { Text("User agent · optional") },
                    placeholder = { Text("Automatic", fontSize = 11.sp) }, singleLine = true, supportingText = {
                        Text(if (userAgentValid) "Leave blank for automatic compatibility. Use a custom value only if your provider requires it for playlist and guide requests."
                            else "Use up to 256 letters, numbers and punctuation on one line.", fontSize = 10.sp,
                            color = if (userAgentValid) Muted else MaterialTheme.colorScheme.error)
                    }, modifier = Modifier.fillMaxWidth())
                Button(onClick = { saving = true; save(id, name, type, Connection(address, username, password, epg, validatedProviderUserAgent(userAgent))) { dismiss() }; saving = false }, enabled = !saving && userAgentValid && name.isNotBlank() && runCatching { httpUrl(address) }.isSuccess && (type == "m3u" || username.isNotBlank() && password.isNotBlank()), modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text(if (source == null) "Connect & import" else "Save & refresh") }
            }
        }
    }
}
