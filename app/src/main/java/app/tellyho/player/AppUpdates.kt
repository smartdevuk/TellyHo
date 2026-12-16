package app.tellyho.player

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

internal class AppUpdates(
    private val preferences: SharedPreferences,
    private val cached: suspend () -> AppUpdate?,
    private val checkPublished: suspend (forceRefresh: Boolean) -> AppUpdate?,
    private val now: () -> Long = System::currentTimeMillis,
    startupDelayMillis: Long = 0,
) {
    var available by mutableStateOf<AppUpdate?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var prompt by mutableStateOf<AppUpdate?>(null)
        private set
    private val operation = Mutex()
    private var restored = false
    private val checkAfterStartup = if (startupDelayMillis > 0L) now() + startupDelayMillis else 0L

    suspend fun restore() = operation.withLock {
        if (!restored) {
            try {
                available = cached()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Couldn't read the saved update. Check for updates again."
            }
            restored = true
        }
    }

    fun timeUntilCheck(): Long {
        val nextCheck = maxOf(checkAfterStartup, preferences.getLong("nextCheck", 0L))
        return (nextCheck - now()).coerceIn(0, DAY)
    }

    suspend fun check(manual: Boolean) = operation.withLock {
        if (!manual && timeUntilCheck() > 0) return@withLock
        checking = true
        message = ""
        try {
            available = checkPublished(manual)
            restored = true
            message = when {
                available != null -> ""
                manual && fireTvPreview -> "No newer Fire TV preview or stable release found."
                BuildConfig.IS_FIRE_TV -> "No newer stable Fire TV release found."
                else -> "You're up to date."
            }
            preferences.edit { putLong("nextCheck", now() + DAY) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            message = error.localizedMessage ?: "Couldn't check for updates. Try again later."
            preferences.edit { putLong("nextCheck", now() + HOUR) }
        } finally {
            checking = false
        }
    }

    fun offerIfNew() {
        val update = available ?: return
        if (update.preview) return
        if (update.versionCode > preferences.getLong("lastOfferedVersion", 0L)) {
            rememberOffered(update)
            prompt = update
        }
    }

    private fun rememberOffered(update: AppUpdate) {
        preferences.edit { putLong("lastOfferedVersion", maxOf(update.versionCode, preferences.getLong("lastOfferedVersion", 0L))) }
    }

    fun dismiss() { prompt = null }

    suspend fun install(update: AppUpdate, launchInstaller: (File) -> InstallUpdateResult) = operation.withLock {
        preparing = true
        try {
            val verified = cached()
            available = verified
            if (verified == null || update != verified) {
                message = "The update file changed. Check for updates again."
                return@withLock
            }
            rememberOffered(verified)
            when (val result = launchInstaller(verified.apk)) {
                InstallUpdateResult.InstallerOpened -> {
                    message = ""
                    dismiss()
                }
                InstallUpdateResult.PermissionSettingsOpened -> message = "Allow Telly Ho! to install apps, then return and choose Install update."
                is InstallUpdateResult.Failed -> message = result.message
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            message = error.localizedMessage ?: "Couldn't open the update. Check for updates again."
        } finally {
            preparing = false
        }
    }
}

internal fun appUpdateController(context: Context): AppUpdates {
    val app = context.applicationContext
    val source = AppUpdateSource(app)
    return AppUpdates(app.getSharedPreferences("app-update-prompts", Context.MODE_PRIVATE),
        // Leave the first connection and guide warm-up alone. Manual checks bypass the schedule.
        startupDelayMillis = if (BuildConfig.IS_FIRE_TV && !BuildConfig.DEBUG) 20_000L else 0L,
        cached = { withContext(Dispatchers.IO) { source.cachedUpdate() } },
        checkPublished = { forceRefresh ->
            withContext(Dispatchers.IO) {
                if (!forceRefresh && !BuildConfig.IS_FIRE_TV && app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) {
                    throw java.io.IOException("Waiting for unmetered Wi-Fi. Check manually to use mobile data.")
                }
                source.check(forceRefresh)
            }
        })
}

@Composable internal fun AppUpdateHost(updates: AppUpdates, canCheck: Boolean, canPrompt: Boolean,
                                           launchInstaller: (File) -> InstallUpdateResult) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(updates) { updates.restore() }
    LaunchedEffect(updates, canCheck) {
        if (canCheck) {
            updates.restore()
            while (true) {
                updates.check(manual = false)
                delay(updates.timeUntilCheck().coerceAtLeast(1000L))
            }
        }
    }
    LaunchedEffect(updates.available, canPrompt, updates.checking) {
        if (canPrompt && !updates.checking) updates.offerIfNew()
    }
    updates.prompt?.let { update ->
        val laterFocus = remember { FocusRequester() }
        val ready = updates.available?.versionCode == update.versionCode
        AlertDialog(onDismissRequest = updates::dismiss,
            title = { Text("Telly Ho! update") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (ready) Text("Version ${update.versionName} is ready to install.")
                    else Text("Open App updates in Settings to check for the latest version.")
                    if (updates.message.isNotBlank()) Text(updates.message, color = Muted)
                }
            },
            confirmButton = {
                if (ready) TextButton(onClick = { scope.launch { updates.install(update, launchInstaller) } },
                    enabled = !updates.preparing, modifier = Modifier.fireTvFocus()) { Text("Install update") }
            },
            dismissButton = {
                TextButton(onClick = updates::dismiss, modifier = Modifier.focusRequester(laterFocus).fireTvFocus()) { Text(if (ready) "Later" else "Close") }
                LaunchedEffect(update.versionCode) { laterFocus.requestFocus() }
            })
    }
}

@Composable internal fun AppUpdateSettings(updates: AppUpdates, launchInstaller: (File) -> InstallUpdateResult) {
    val scope = rememberCoroutineScope()
    val update = updates.available
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("App updates", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        val edition = when {
            fireTvPreview -> " · Fire TV preview"
            BuildConfig.IS_FIRE_TV -> " · Fire TV"
            else -> ""
        }
        Text("Installed version ${BuildConfig.VERSION_NAME}$edition · GitHub Releases", color = Muted, fontSize = 12.sp)
        if (fireTvPreview) Text("Automatic checks cover stable releases. Check manually to include Fire TV previews.", color = Muted, fontSize = 12.sp)
        else if (BuildConfig.IS_FIRE_TV) Text("Checks daily for stable Fire TV releases. You choose when to install.", color = Muted, fontSize = 12.sp)
        if (!BuildConfig.IS_FIRE_TV) Text("Automatic downloads use unmetered connections. Checking manually can use mobile data.", color = Muted, fontSize = 12.sp)
        if (update != null) {
            val label = if (update.preview) "Fire TV preview" else "Version"
            Text("$label ${update.versionName} is available.", color = Mint, fontSize = 13.sp)
        }
        if (updates.message.isNotBlank()) Text(updates.message, color = Muted, fontSize = 12.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { scope.launch { updates.check(manual = true) } },
                enabled = !updates.checking && !updates.preparing, modifier = Modifier.fireTvFocus()) {
                Text(if (updates.checking) "Checking…" else "Check for updates")
            }
            if (update != null) Button(onClick = { scope.launch { updates.install(update, launchInstaller) } },
                enabled = !updates.checking && !updates.preparing, modifier = Modifier.fireTvFocus()) {
                Text(if (updates.preparing) "Preparing…" else "Install update")
            }
        }
    }
}
