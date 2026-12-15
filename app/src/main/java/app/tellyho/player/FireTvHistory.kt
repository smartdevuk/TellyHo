package app.tellyho.player

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Only confirmed live tunes enter the two-channel switcher. Longer history counts actual playback time. */
internal class FireTvHistory(
    private val scope: CoroutineScope,
    private val delaySeconds: () -> Int,
    private val record: (String) -> Unit,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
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
