package app.tellyho.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage

internal fun Map<String, List<Programme>>.playingNow(channel: Channel): Programme? =
    get("${channel.sourceId}:${channel.epg}")?.firstOrNull { it.current() }

internal data class FireTvShortcut(val label: String, val icon: ImageVector, val select: () -> Unit)

@Composable private fun ProgrammeProgress(programme: Programme, modifier: Modifier = Modifier) {
    val percent = ((System.currentTimeMillis() - programme.start).toFloat() / programme.duration.coerceAtLeast(1)).coerceIn(0f, 1f)
    Box(modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = .18f), RoundedCornerShape(2.dp))) {
        Box(Modifier.fillMaxWidth(percent).fillMaxHeight().background(Mint, RoundedCornerShape(2.dp)))
    }
}

@Composable internal fun FireTvRecentChannels(
    channels: List<Channel>,
    currentId: String?,
    select: (Channel) -> Unit,
    dismiss: () -> Unit,
    modifier: Modifier = Modifier,
    programmes: Map<String, List<Programme>> = emptyMap(),
    playing: Channel? = null,
    actions: List<FireTvShortcut> = emptyList(),
    settings: FireTvRemoteSettings = FireTvRemoteSettings(),
) {
    // Accept the first non-empty history, then keep the cards under the same buttons until the panel closes.
    var snapshot by remember(currentId) { mutableStateOf<List<Channel>?>(null) }
    val recent = snapshot ?: remember(currentId, channels, settings.recentCount) {
        channels.filter { it.available && it.type == "live" && it.id != currentId }.distinctBy { it.id }.take(settings.recentCount)
    }
    if (snapshot == null && recent.isNotEmpty()) SideEffect { snapshot = recent }
    val initialFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val current = playing?.let { programmes.playingNow(it) }
    val previousKey = settings.buttonLabel(FireTvAction.Previous)
    BackHandler(onBack = dismiss)
    val shade = Brush.verticalGradient(0f to Color.Transparent, .15f to Background.copy(alpha = .82f),
        .52f to Background.copy(alpha = .93f), 1f to Background.copy(alpha = .98f))
    Column(modifier.fillMaxWidth().background(shade).padding(start = 28.dp, end = 28.dp, bottom = 12.dp, top = 36.dp)) {
        if (playing != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("LIVE    ${playing.name}", color = Mint, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (current != null) Text(current.title, color = Foreground, fontWeight = FontWeight.SemiBold, fontSize = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(clock(System.currentTimeMillis()), color = Foreground, fontSize = 19.sp, fontWeight = FontWeight.Medium)
            }
            if (current != null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(clock(current.start), color = Foreground, fontSize = 12.sp)
                ProgrammeProgress(current, Modifier.weight(1f))
                Text(clock(current.end), color = Foreground, fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        Row(Modifier.fillMaxWidth().height(35.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Recent channels", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (actions.isEmpty()) SmallIcon(Icons.Outlined.Close, "Close recent channels",
                modifier = if (recent.isEmpty()) Modifier.focusRequester(initialFocus) else Modifier,
                tint = Color.White, action = dismiss)
            else if (settings.showHints) Text(if (previousKey != null && recent.isNotEmpty()) "On live TV   $previousKey Previous channel     ·     Back  Close" else "Back  Close",
                color = Muted, fontSize = 12.sp)
        }
        if (recent.isEmpty()) Text("Watch a live channel to find it here.", fontSize = 13.sp, color = Muted)
        else BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = ((maxWidth - 40.dp) / 6).coerceIn(113.dp, 175.dp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                recent.forEachIndexed { index, channel -> key(channel.id) {
                    val programme = programmes.playingNow(channel)
                    val focus = if (index == 0) Modifier.focusRequester(initialFocus) else Modifier
                    Column(focus.width(width).height(106.dp).clip(RoundedCornerShape(9.dp))
                        .background(Tile.copy(alpha = .9f)).fireTvFocus().onPreviewKeyEvent {
                            val code = it.nativeKeyEvent.keyCode
                            code == KeyEvent.KEYCODE_DPAD_LEFT && index == 0 || code == KeyEvent.KEYCODE_DPAD_RIGHT && index == recent.lastIndex ||
                                code == KeyEvent.KEYCODE_DPAD_UP && actions.isNotEmpty()
                        }.clickable { select(channel) }.semantics {
                            contentDescription = "Watch ${channel.name}"
                            if (index == 0) stateDescription = "Previous channel"
                        }.padding(horizontal = 9.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        ChannelMark(channel)
                        Text(channel.name, color = Foreground, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(programme?.title ?: "Live TV", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.weight(1f))
                        if (programme != null) ProgrammeProgress(programme)
                    }
                } }
            }
        }
        if (actions.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            actions.forEachIndexed { index, shortcut ->
                val focus = if (index == 0 && recent.isEmpty()) Modifier.focusRequester(initialFocus) else Modifier
                Row(focus.weight(1f).height(42.dp).clip(RoundedCornerShape(8.dp)).background(Panel).fireTvFocus().onPreviewKeyEvent {
                    val code = it.nativeKeyEvent.keyCode
                    code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP && recent.isEmpty() ||
                        code == KeyEvent.KEYCODE_DPAD_LEFT && index == 0 || code == KeyEvent.KEYCODE_DPAD_RIGHT && index == actions.lastIndex
                }.clickable(onClick = shortcut.select).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    Icon(shortcut.icon, null, Modifier.size(18.dp), tint = Mint)
                    Text(shortcut.label, fontSize = 12.sp, color = Foreground, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        inputMode.requestInputMode(InputMode.Keyboard)
        withFrameNanos { }
        initialFocus.requestFocus()
    }
}

@Composable internal fun ChannelMark(channel: Channel, modifier: Modifier = Modifier) {
    val hasLogo = channel.logo.startsWith("https://") || channel.logo.startsWith("http://")
    var failed by remember(channel.logo) { mutableStateOf(false) }
    Box(modifier.size(70.dp, 38.dp), contentAlignment = Alignment.Center) {
        if (hasLogo && !failed) AsyncImage(
            model = channel.logo, contentDescription = null, contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(), onError = { failed = true },
        ) else {
            val words = remember(channel.name) { ChannelMatcher.name(channel.name).split(' ').filter { it.isNotEmpty() } }
            val initials = if (words.size > 1) words.take(3).joinToString("") { it.first().uppercase() } else words.firstOrNull().orEmpty().take(3).uppercase()
            Text(initials, color = Mint, fontWeight = FontWeight.Bold, fontSize = 17.sp)
        }
    }
}
