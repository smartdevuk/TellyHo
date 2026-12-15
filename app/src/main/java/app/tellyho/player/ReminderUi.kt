package app.tellyho.player

import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable fun ProgrammeReminderBanner(reminder: ProgrammeReminder, watch: () -> Unit, dismiss: () -> Unit, seen: () -> Unit, modifier: Modifier = Modifier) {
    val accessibility = LocalAccessibilityManager.current
    val latestSeen by rememberUpdatedState(seen)
    LaunchedEffect(reminder.id) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(15_000, containsIcons = true, containsText = true, containsControls = true) ?: 15_000)
        latestSeen()
    }
    Surface(modifier.widthIn(max = 420.dp).semantics { contentDescription = "Programme reminder" }, color = Panel, shape = RoundedCornerShape(12.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Mint), shadowElevation = 8.dp) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.NotificationsActive, null, tint = Mint, modifier = Modifier.size(18.dp))
                Text(if (System.currentTimeMillis() < reminder.start) "Starting soon" else "Now showing", color = Mint, fontSize = 11.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
                SmallIcon(Icons.Outlined.Close, "Dismiss programme reminder") { dismiss() }
            }
            Text(reminder.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${reminder.channelName} · ${clock(reminder.start)}", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = watch, modifier = Modifier.fireTvFocus()) { Text("Watch") }
                TextButton(onClick = dismiss, modifier = Modifier.fireTvFocus()) { Text("Dismiss") }
            }
        }
    }
}

@Composable fun ProgrammeReminderDialog(reminders: List<ProgrammeReminder>, notificationsAllowed: Boolean, preciseTimingAllowed: Boolean,
                                      close: () -> Unit, watch: (String) -> Unit, dismiss: (String) -> Unit,
                                      enableNotifications: () -> Unit, enableTiming: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Programme reminders") }, text = {
        Column {
            Text("A warning 2 minutes before. Playback only changes when you choose Watch.", color = Muted, fontSize = 12.sp)
            if (!notificationsAllowed) OutlinedButton(onClick = enableNotifications, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text("Enable notifications", fontSize = 12.sp) }
            if (!preciseTimingAllowed) {
                OutlinedButton(onClick = enableTiming, modifier = Modifier.fillMaxWidth().fireTvFocus()) { Text("Allow precise timing", fontSize = 12.sp) }
                Text("Android can delay background alerts until this is allowed.", color = Muted, fontSize = 11.sp)
            }
            LazyColumn(Modifier.heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(top = 12.dp)) {
                if (reminders.isEmpty()) item { Text("No reminders yet. Select a future programme in the guide to add one.", color = Muted, fontSize = 13.sp) }
                items(reminders, key = { it.id }) { reminder ->
                    Column {
                        Text(reminder.title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(reminder.channelName, color = Muted, fontSize = 11.sp)
                        Text(DateTimeFormatter.ofPattern("EEE d MMM · HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(reminder.start)), color = Mint, fontSize = 11.sp)
                        Row { TextButton(onClick = { close(); watch(reminder.id) }, modifier = Modifier.fireTvFocus()) { Text("Watch channel") }; TextButton(onClick = { dismiss(reminder.id) }, modifier = Modifier.fireTvFocus()) { Text(if (reminder.delivered) "Dismiss" else "Cancel reminder") } }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close, modifier = Modifier.fireTvFocus()) { Text("Close") } })
}

internal fun launchSystemScreen(launch: () -> Unit): Boolean = try {
    launch()
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

internal fun openReminderTimingSettings(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < 31) return true
    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri())
    return launchSystemScreen { context.startActivity(intent) } || launchSystemScreen {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
    }
}
