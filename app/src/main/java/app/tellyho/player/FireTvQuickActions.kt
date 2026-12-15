package app.tellyho.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C

@Composable internal fun FireTvQuickActions(
    channel: Channel, data: FireTvPlayerData, remote: FireTvPlayerRemote, playback: Playback, modifier: Modifier,
    guide: () -> Unit, tracks: (Int) -> Unit, details: () -> Unit, dismiss: () -> Unit,
) {
    val versions = remote.panel == FireTvPlayerPanel.Versions
    var variants by remember(channel.id) { mutableStateOf<List<Channel>?>(null) }
    LaunchedEffect(channel.id) { variants = data.variants(channel).filter { it.available && it.id != channel.id }.take(12) }
    val now = data.programmes.playingNow(channel)
    val favourite = channel.id in data.favouriteIds
    val actions = buildList {
        add(FireTvShortcut(if (favourite) "Remove favourite" else "Add favourite",
            if (favourite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder) { data.favourite(channel) })
        if (now != null && Catchup.available(channel, now)) add(FireTvShortcut("Watch from start", Icons.Outlined.Replay) {
            dismiss()
            playback.play(channel, now, resume = false)
        })
        if (!variants.isNullOrEmpty()) add(FireTvShortcut("Other channel versions", Icons.Outlined.SwapHoriz) {
            remote.panel = FireTvPlayerPanel.Versions
        })
        add(FireTvShortcut("TV guide", Icons.Outlined.GridView, guide))
        add(FireTvShortcut("Channel browser", Icons.AutoMirrored.Outlined.ViewList) { remote.panel = FireTvPlayerPanel.Browser })
        add(FireTvShortcut("Subtitles", Icons.Outlined.Subtitles) { tracks(C.TRACK_TYPE_TEXT) })
        add(FireTvShortcut("Audio tracks", Icons.Outlined.Audiotrack) { tracks(C.TRACK_TYPE_AUDIO) })
        add(FireTvShortcut("Picture size   ·   ${data.pictureSize}", Icons.Outlined.AspectRatio, data.changePictureSize))
        add(FireTvShortcut("Stream information", Icons.Outlined.Info, details))
        add(FireTvShortcut("Playback settings", Icons.Outlined.Settings) { dismiss(); data.settings() })
    }
    val visible = if (versions) variants.orEmpty().map { option ->
        FireTvShortcut(option.name, Icons.Outlined.Tv) { dismiss(); playback.recall(option) }
    } else actions
    val focus = remember { FocusRequester() }
    var restoreVersion by remember { mutableStateOf(false) }
    fun close() {
        if (versions) {
            restoreVersion = true
            remote.panel = FireTvPlayerPanel.Options
        } else dismiss()
    }
    BackHandler { close() }
    Row(modifier.fillMaxHeight()) {
        Spacer(Modifier.fillMaxHeight().width(96.dp).background(Brush.horizontalGradient(listOf(Color.Transparent, Background.copy(alpha = .7f)))))
        Column(Modifier.fillMaxHeight().width(310.dp).background(Background.copy(alpha = .96f)).padding(horizontal = 15.dp, vertical = 16.dp)) {
            Text(channel.name, color = Mint, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 10.dp))
            Text(if (versions) "Other channel versions" else "Quick actions", color = Foreground,
                fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.padding(start = 10.dp, bottom = 10.dp))
            key(versions) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    visible.forEachIndexed { index, action -> key(if (versions) index else if (index == 0) "favourite" else action.icon) {
                        val target = if (!versions && restoreVersion) action.icon == Icons.Outlined.SwapHoriz else index == 0
                        val focusTarget = if (target) Modifier.focusRequester(focus) else Modifier
                        Row(focusTarget.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(8.dp))
                            .fireTvFocus().onPreviewKeyEvent {
                                when (it.nativeKeyEvent.keyCode) {
                                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                                    KeyEvent.KEYCODE_DPAD_UP -> index == 0
                                    KeyEvent.KEYCODE_DPAD_DOWN -> index == visible.lastIndex
                                    else -> false
                                }
                            }.clickable(onClick = action.select).padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(action.icon, null, Modifier.size(19.dp), tint = Mint)
                            Column(Modifier.weight(1f)) {
                                Text(action.label, color = Foreground, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (versions) Text(variants?.getOrNull(index)?.category.orEmpty(), fontSize = 11.sp,
                                    color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    } }
                }
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
            if (data.preferences.showHints) Text(if (versions) "Back  Quick actions" else "Back  Return to video",
                fontSize = 12.sp, color = Muted, modifier = Modifier.padding(start = 10.dp, top = 8.dp))
        }
    }
}
