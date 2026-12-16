package app.tellyho.player

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp

// The grid has fixed-height rows. Track one moving destination, even when the next key
// arrives before the previous frame. Never queue animations behind a held D-pad.
internal class FireTvGuideScroll(private val rows: LazyListState, private val scope: CoroutineScope) {
    private var motion: Job? = null
    private var destination = 0

    fun reveal(index: Int): Boolean {
        val layout = rows.layoutInfo
        val visible = layout.visibleItemsInfo
        val first = visible.firstOrNull() ?: return false
        if (index !in 0 until layout.totalItemsCount || first.size <= 0) return false
        val item = visible.getOrNull(index - first.index)
        val full = item != null && item.offset >= layout.viewportStartOffset &&
            item.offset + item.size <= layout.viewportEndOffset
        val height = first.size
        val viewport = layout.viewportEndOffset - layout.viewportStartOffset
        val count = (viewport / height).coerceAtLeast(1)
        val start = if (motion?.isActive == true) destination else first.index
        // Leave one channel ahead so the next key normally focuses an already laid out row.
        val margin = if (count >= 4) 1 else 0
        val target = start.coerceIn(index + 1 - count + margin, index - margin)
            .coerceIn(0, (layout.totalItemsCount - count).coerceAtLeast(0))
        if (target == start && (motion?.isActive == true || full)) return full
        destination = target
        if (abs(target - first.index) > 3) {
            // Page keys and restoring a distant channel must not fly through intermediate pages.
            motion?.cancel()
            rows.requestScrollToItem(target)
        } else if (motion?.isActive != true) {
            motion = scope.launch { follow(height) }
        }
        return full
    }

    private suspend fun follow(height: Int) {
        rows.scroll {
            var previous = 0L
            var velocity = 0f
            while (true) {
                val frame = withFrameNanos { it }
                val dt = if (previous == 0L) 0.016f else ((frame - previous) / 1e9f).coerceIn(0.001f, 0.06f)
                previous = frame
                val distance = (destination - rows.firstVisibleItemIndex) * height - rows.firstVisibleItemScrollOffset
                if (distance == 0) break
                // Critically damped motion. Use frame time so a missed frame doesn't prolong
                // the scroll, and keep velocity between repeats unless direction reverses.
                if (velocity * distance < 0) velocity = 0f
                val rate = 42f
                val decay = exp(-rate * dt)
                val step = (rate * distance - velocity) * dt
                val delta = distance - (distance + step) * decay
                velocity = (velocity + rate * step) * decay
                val pixels = if (abs(distance) <= 2) distance.toFloat()
                    else if (distance > 0) delta.coerceIn(1f, distance.toFloat())
                    else delta.coerceIn(distance.toFloat(), -1f)
                if (abs(scrollBy(pixels)) < 0.5f) break
            }
        }
    }

    fun stop() { motion?.cancel() }
}
