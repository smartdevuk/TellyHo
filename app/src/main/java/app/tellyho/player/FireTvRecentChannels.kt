package app.tellyho.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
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

@Composable internal fun FireTvRecentChannels(
    channels: List<Channel>,
    currentId: String?,
    select: (Channel) -> Unit,
    dismiss: () -> Unit,
    modifier: Modifier = Modifier,
    programmes: Map<String, List<Programme>> = emptyMap(),
) {
    val recent = channels.filter { it.available && it.type == "live" }.distinctBy { it.id }.take(6)
    val firstChoice = recent.firstOrNull { it.id != currentId } ?: recent.firstOrNull()
    val initialFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    BackHandler(onBack = dismiss)
    Column(modifier.fillMaxWidth().background(Color.Black.copy(alpha = .72f)).padding(horizontal = 24.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Recent channels", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            SmallIcon(Icons.Outlined.Close, "Close recent channels",
                modifier = if (firstChoice == null) Modifier.focusRequester(initialFocus) else Modifier,
                tint = Color.White, action = dismiss)
        }
        if (recent.isEmpty()) Text("Watch a live channel to find it here.", fontSize = 13.sp, color = Color.White)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (channel in recent) key(channel.id) {
                val current = channel.id == currentId
                val title = programmes["${channel.sourceId}:${channel.epg}"]?.firstOrNull { it.current() }?.title.orEmpty()
                val focus = if (channel.id == firstChoice?.id) Modifier.focusRequester(initialFocus) else Modifier
                Column(focus.width(124.dp).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = if (current) .16f else .08f))
                    .fireTvFocus().clickable { if (current) dismiss() else select(channel) }.semantics {
                        contentDescription = if (current) channel.name else "Watch ${channel.name}"
                        if (current) stateDescription = "Now playing"
                    }.padding(horizontal = 8.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    ChannelMark(channel)
                    Text(channel.name, color = if (current) Mint else Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (title.isNotBlank() || current) Text(title.ifBlank { "Now playing" }, color = Color.White.copy(alpha = .8f), fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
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

@Composable private fun ChannelMark(channel: Channel) {
    val hasLogo = channel.logo.startsWith("https://") || channel.logo.startsWith("http://")
    var failed by remember(channel.logo) { mutableStateOf(false) }
    Box(Modifier.size(70.dp, 38.dp), contentAlignment = Alignment.Center) {
        if (hasLogo && !failed) AsyncImage(
            model = channel.logo, contentDescription = null, contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(), onError = { failed = true },
        ) else {
            val words = ChannelMatcher.name(channel.name).split(' ').filter { it.isNotEmpty() }
            val initials = if (words.size > 1) words.take(3).joinToString("") { it.first().uppercase() } else words.firstOrNull().orEmpty().take(3).uppercase()
            Text(initials, color = Mint, fontWeight = FontWeight.Bold, fontSize = 17.sp)
        }
    }
}
