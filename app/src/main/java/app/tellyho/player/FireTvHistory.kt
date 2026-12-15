package app.tellyho.player

import android.os.SystemClock
import android.database.sqlite.SQLiteException
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal fun LibraryRepository.rememberTvChannel(id: String) {
    preferences.edit { putString("tv.lastPlayed", id) }
}

internal fun LibraryRepository.tvStartupChannel(): Channel? {
    if (!FireTvRemoteSettings.load(preferences).openLastChannel) return null
    return try {
        val id = preferences.getString("tv.lastPlayed", null)
        if (id == null) store.recent().firstOrNull()
        else store.item(id)?.takeIf { it.available && it.type == "live" }
    } catch (_: SQLiteException) {
        null
    }
}

/** Only confirmed live tunes enter the two-channel switcher. Longer history counts actual playback time. */
internal class FireTvHistory(
    private val scope: CoroutineScope,
    private val delaySeconds: () -> Int,
    private val record: (String) -> Unit,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val onConfirmed: (String) -> Unit = {},
) {
    private val confirmed = MutableStateFlow<List<String>>(emptyList())
    val lastTwo = confirmed.asStateFlow()
    private var candidate: String? = null
    private var started: Long? = null
    private var remaining = 0L
    private var timer: Job? = null

    fun reset() {
        timer?.cancel()
        candidate = null
        started = null
    }

    fun playing(id: String?) {
        if (id == null) {
            timer?.cancel()
            started?.let { remaining = (remaining - (elapsed() - it)).coerceAtLeast(0) }
            started = null
            return
        }
        if (id != candidate) {
            reset()
            onConfirmed(id)
            confirmed.value = (listOf(id) + confirmed.value).distinct().take(2)
            candidate = id
            remaining = delaySeconds() * 1000L
        }
        if (started != null || remaining < 0) return
        started = elapsed()
        timer = scope.launch {
            delay(remaining)
            if (candidate == id && started != null) {
                started = null
                remaining = -1
                record(id)
            }
        }
    }
}
