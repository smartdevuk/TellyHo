package app.tellyho.player

import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.edit

internal enum class FireTvPreset { Recommended, Classic, Custom }
internal enum class FireTvScrollSpeed(val repeatMillis: Long) { Slow(180), Normal(110), Fast(70) }

internal enum class FireTvAction(val label: String) {
    Recent("Recent channels"), Options("Quick actions"), ChannelUp("Channel up"), ChannelDown("Channel down"),
    Browser("Channel browser"), Previous("Previous channel"), Guide("TV guide"), Controls("Playback controls"),
    ClassicSelect("Controls, then guide")
}

internal enum class FireTvButton(val label: String, val hint: String, val recommended: FireTvAction,
                                val classic: FireTvAction = FireTvAction.Controls) {
    Select("Select", "Select", FireTvAction.Recent, FireTvAction.ClassicSelect),
    HoldSelect("Hold Select", "Hold Select", FireTvAction.Options, FireTvAction.Options),
    Up("Up", "↑", FireTvAction.ChannelUp),
    Down("Down", "↓", FireTvAction.ChannelDown, FireTvAction.Recent),
    Left("Left", "←", FireTvAction.Browser),
    Right("Right", "→", FireTvAction.Previous);

    val actions get() = FireTvAction.entries.filter {
        when (it) {
            FireTvAction.ClassicSelect -> this == Select
            FireTvAction.ChannelUp, FireTvAction.ChannelDown -> this != Select && this != HoldSelect
            else -> true
        }
    }
}

private const val remoteKey = "fireTvRemote."
private val channelCounts = listOf(6, 8, 12, 16, 20)
private val historyDelays = listOf(0, 5, 10, 20, 30, 60)

internal data class FireTvRemoteSettings(
    val preset: FireTvPreset = FireTvPreset.Recommended,
    val recentCount: Int = 12,
    val historyDelaySeconds: Int = 10,
    val showHints: Boolean = true,
    val scrollSpeed: FireTvScrollSpeed = FireTvScrollSpeed.Normal,
    val openLastChannel: Boolean = true,
    val guideSounds: Boolean = true,
    private val custom: Map<FireTvButton, FireTvAction> = emptyMap(),
) {
    fun action(button: FireTvButton): FireTvAction = when (preset) {
        FireTvPreset.Recommended -> button.recommended
        FireTvPreset.Classic -> button.classic
        FireTvPreset.Custom -> custom[button] ?: button.recommended
    }

    fun action(keyCode: Int, held: Boolean = false): FireTvAction = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
            action(if (held) FireTvButton.HoldSelect else FireTvButton.Select)
        KeyEvent.KEYCODE_DPAD_UP -> action(FireTvButton.Up)
        KeyEvent.KEYCODE_DPAD_DOWN -> action(FireTvButton.Down)
        KeyEvent.KEYCODE_DPAD_LEFT -> action(FireTvButton.Left)
        KeyEvent.KEYCODE_DPAD_RIGHT -> action(FireTvButton.Right)
        KeyEvent.KEYCODE_MENU -> if (preset == FireTvPreset.Classic) FireTvAction.Guide else FireTvAction.Options
        else -> FireTvAction.Controls
    }

    fun buttonLabel(action: FireTvAction): String? = FireTvButton.entries.firstOrNull { this.action(it) == action }?.hint

    fun selectPreset(choice: FireTvPreset): FireTvRemoteSettings {
        if (choice == FireTvPreset.Custom && custom.isEmpty()) {
            return copy(preset = choice, custom = FireTvButton.entries.associateWith { action(it) })
        }
        return copy(preset = choice)
    }

    fun assign(button: FireTvButton, choice: FireTvAction): FireTvRemoteSettings {
        if (choice !in button.actions || choice == action(button)) return this
        val assignments = FireTvButton.entries.associateWith { if (it == button) choice else action(it) }
        return copy(preset = FireTvPreset.Custom, custom = assignments)
    }

    fun save(preferences: SharedPreferences) {
        preferences.edit {
            putString(remoteKey + "preset", preset.name)
            putString(remoteKey + "speed", scrollSpeed.name)
            putInt(remoteKey + "count", recentCount)
            putInt(remoteKey + "delay", historyDelaySeconds)
            putBoolean(remoteKey + "hints", showHints)
            putBoolean(remoteKey + "openLast", openLastChannel)
            putBoolean(remoteKey + "guideSounds", guideSounds)
            FireTvButton.entries.forEach { putString(remoteKey + it.name, custom[it]?.name) }
        }
    }

    companion object {
        fun load(preferences: SharedPreferences): FireTvRemoteSettings {
            val defaults = FireTvRemoteSettings()
            val preset = preferences.getString(remoteKey + "preset", null) ?: return defaults
            val speed = preferences.getString(remoteKey + "speed", null)
            val assignments = buildMap {
                for (button in FireTvButton.entries) {
                    val saved = preferences.getString(remoteKey + button.name, null) ?: continue
                    button.actions.firstOrNull { it.name == saved }?.let { put(button, it) }
                }
            }
            return FireTvRemoteSettings(
                preset = FireTvPreset.entries.firstOrNull { it.name == preset } ?: defaults.preset,
                guideSounds = preferences.getBoolean(remoteKey + "guideSounds", defaults.guideSounds),
                scrollSpeed = FireTvScrollSpeed.entries.firstOrNull { it.name == speed } ?: defaults.scrollSpeed,
                recentCount = preferences.getInt(remoteKey + "count", 0).takeIf { it in channelCounts } ?: defaults.recentCount,
                historyDelaySeconds = preferences.getInt(remoteKey + "delay", -1).takeIf { it in historyDelays } ?: defaults.historyDelaySeconds,
                showHints = preferences.getBoolean(remoteKey + "hints", defaults.showHints),
                openLastChannel = preferences.getBoolean(remoteKey + "openLast", defaults.openLastChannel),
                custom = assignments,
            )
        }
    }
}

@Composable internal fun FireTvRemotePanel(preferences: SharedPreferences) {
    var settings by remember(preferences) { mutableStateOf(FireTvRemoteSettings.load(preferences)) }
    var confirmReset by remember { mutableStateOf(false) }
    fun applySettings(updated: FireTvRemoteSettings) {
        settings = updated
        updated.save(preferences)
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FireTvPreset.entries.forEach { preset ->
                Choice(preset.name, settings.preset == preset) { applySettings(settings.selectPreset(preset)) }
            }
        }
        Text("Choose any button to customise full-screen live TV. Your custom layout is saved when you switch presets.",
            fontSize = 12.sp, lineHeight = 17.sp, color = Muted)

        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Player shortcuts", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                FireTvButton.entries.forEach { button ->
                    RemoteChoice(button.label, settings.action(button), button.actions, { it.label }) { choice ->
                        applySettings(settings.assign(button, choice))
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Behaviour", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                RemoteChoice("On launch", settings.openLastChannel, listOf(true, false), { if (it) "Last channel" else "Home" }) {
                    applySettings(settings.copy(openLastChannel = it))
                }
                RemoteChoice("Scrolling speed", settings.scrollSpeed, FireTvScrollSpeed.entries, { it.name }) {
                    applySettings(settings.copy(scrollSpeed = it))
                }
                RemoteChoice("Guide clicks", settings.guideSounds, listOf(true, false), { if (it) "On" else "Off" }) {
                    applySettings(settings.copy(guideSounds = it))
                }
                RemoteChoice("Recent channels", settings.recentCount, channelCounts, { it.toString() }) {
                    applySettings(settings.copy(recentCount = it))
                }
                RemoteChoice("History delay", settings.historyDelaySeconds, historyDelays, {
                    if (it == 0) "Instant" else "$it seconds"
                }) { applySettings(settings.copy(historyDelaySeconds = it)) }
                RemoteChoice("Remote hints", settings.showHints, listOf(true, false), { if (it) "On" else "Off" }) {
                    applySettings(settings.copy(showHints = it))
                }
                Text("History delay keeps brief visits out of Recent channels. Previous channel works straight away.",
                    color = Muted, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(vertical = 5.dp))
                OutlinedButton(onClick = { confirmReset = true }, modifier = Modifier.fireTvFocus()) { Text("Restore defaults") }
            }
        }

        HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 5.dp))
        Text("TV guide", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Text("Back returns to now, then opens groups, then the main menu. Hold Back for full screen. From now, press Left for channels or hold Left for past shows. From the future, hold Left to scroll to now. Hold Select on a show or channel to toggle a favourite. In groups, Select shows channels and Right enters the guide. Hold Select to pin a group.",
            fontSize = 12.sp, lineHeight = 17.sp, color = Muted)
    }

    if (confirmReset) {
        val cancelFocus = remember { FocusRequester() }
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Restore remote defaults?") },
            text = { Text("This removes your custom button assignments and restores the recommended remote settings.") },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }, modifier = Modifier.focusRequester(cancelFocus).fireTvFocus()) { Text("Cancel") }
                LaunchedEffect(Unit) { cancelFocus.requestFocus() }
            },
            confirmButton = {
                TextButton(onClick = { applySettings(FireTvRemoteSettings()); confirmReset = false },
                    modifier = Modifier.fireTvFocus()) { Text("Restore") }
            },
        )
    }
}

@Composable private fun <T> RemoteChoice(title: String, current: T, choices: List<T>, label: (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(Panel).fireTvFocus()
        .clickable(role = Role.Button) { open = true }.heightIn(min = 42.dp).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).padding(end = 4.dp), fontSize = 13.sp, lineHeight = 16.sp)
        Text(label(current), color = Mint, fontSize = 13.sp, lineHeight = 16.sp)
        Icon(Icons.Outlined.ExpandMore, null, Modifier.padding(start = 4.dp).size(16.dp), tint = Muted)
    }
    if (open) Dialog(onDismissRequest = { open = false }) {
        val initial = remember { FocusRequester() }
        Surface(shape = RoundedCornerShape(14.dp), color = Panel) {
            Column(Modifier.width(360.dp).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 4.dp))
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    choices.forEach { option ->
                        val selected = current == option
                        val focus = if (selected) Modifier.focusRequester(initial) else Modifier
                        Row(focus.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                            .background(if (selected) Selection else Panel).fireTvFocus()
                            .clickable(role = Role.Button) { choose(option); open = false }
                            .heightIn(min = 42.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label(option), modifier = Modifier.weight(1f), color = if (selected) Mint else Foreground, fontSize = 14.sp)
                            if (selected) Icon(Icons.Outlined.Check, "Current", Modifier.size(18.dp), tint = Mint)
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { initial.requestFocus() }
    }
}
