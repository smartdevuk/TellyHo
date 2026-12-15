package app.tellyho.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object OfflineArtwork {
    private const val MAX_POSTER_BYTES = 2 * 1024 * 1024
    private const val MAX_WIDTH = 480
    private const val MAX_HEIGHT = 270
    private const val TIMEOUT_MS = 5_000L
    private val posterWorker = worker("TellyHo-offline-poster")
    private val frameWorker = worker("TellyHo-offline-frame")

    fun generate(videoFile: File, imageFile: File, posterUrl: String): Boolean {
        val temporary = File(imageFile.parentFile, imageFile.nameWithoutExtension + ".tmp")
        var bitmap: Bitmap? = null
        try {
            if (Thread.currentThread().isInterrupted) return false
            if (posterUrl.isNotBlank()) {
                val active = AtomicReference<HttpURLConnection?>()
                bitmap = bounded(posterWorker, { active.get()?.disconnect() }) { fetchPoster(posterUrl, active) }
            }
            if (bitmap == null && videoFile.isFile && !Thread.currentThread().isInterrupted) {
                bitmap = bounded(frameWorker) { readFrame(videoFile) }
            }
            val image = bitmap ?: return false
            if (Thread.currentThread().isInterrupted || imageFile.parentFile?.isDirectory != true) return false
            FileOutputStream(temporary).use { output ->
                if (!image.compress(Bitmap.CompressFormat.JPEG, 82, output)) return false
                output.fd.sync()
            }
            if (Thread.currentThread().isInterrupted) return false
            return temporary.renameTo(imageFile)
        } catch (_: Exception) {
            return false
        } catch (_: OutOfMemoryError) {
            return false
        } finally {
            bitmap?.recycle()
            temporary.delete()
        }
    }

    private fun worker(name: String) = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(1),
        { action -> Thread(action, name).apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())

    private fun bounded(executor: ThreadPoolExecutor, cancel: () -> Unit = {}, action: () -> Bitmap?): Bitmap? {
        val abandoned = AtomicBoolean(false)
        val result = AtomicReference<Bitmap?>()
        val future = try { executor.submit {
            val bitmap = try { action() } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            result.set(bitmap)
            if (abandoned.get()) result.getAndSet(null)?.recycle()
        } } catch (_: RejectedExecutionException) { return null }
        return try {
            future.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            result.getAndSet(null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            abandoned.set(true)
            future.cancel(true)
            if (future is Runnable) executor.remove(future)
            runCatching(cancel)
            result.getAndSet(null)?.recycle()
        }
    }

    private fun fetchPoster(address: String, active: AtomicReference<HttpURLConnection?>): Bitmap? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        var location = address
        repeat(4) { redirects ->
            if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) return null
            val url = URL(httpUrl(location))
            val request = url.openConnection() as HttpURLConnection
            request.connectTimeout = 2_000
            request.readTimeout = 2_000
            request.instanceFollowRedirects = false
            request.setRequestProperty("User-Agent", "TellyHo/${BuildConfig.VERSION_NAME} Android")
            request.setRequestProperty("Accept", "image/*")
            request.setRequestProperty("Accept-Encoding", "identity")
            active.set(request)
            try {
                val status = request.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val target = request.getHeaderField("Location")
                    if (redirects == 3 || target.isNullOrBlank()) return null
                    location = URL(url, target).toString()
                } else {
                    if (status != HttpURLConnection.HTTP_OK || request.contentLengthLong > MAX_POSTER_BYTES) return null
                    val content = request.inputStream.use { input ->
                        val bytes = ByteArrayOutputStream()
                        val buffer = ByteArray(16_384)
                        while (true) {
                            if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) return null
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (bytes.size() + count > MAX_POSTER_BYTES) return null
                            bytes.write(buffer, 0, count)
                        }
                        bytes.toByteArray()
                    }
                    return decodePoster(content)
                }
            } finally {
                active.compareAndSet(request, null)
                request.disconnect()
            }
        }
        return null
    }

    private fun decodePoster(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..12_000 || bounds.outHeight !in 1..12_000 || bounds.outWidth.toLong() * bounds.outHeight > 40_000_000) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_WIDTH * 2 || bounds.outHeight / sample > MAX_HEIGHT * 2) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: return null
        return scaled(decoded)
    }

    private fun readFrame(video: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            FileInputStream(video).use { input ->
                retriever.setDataSource(input.fd)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0) ?: 0
                if (Build.VERSION.SDK_INT < 27 && (width <= 0 || height <= 0 || width.toLong() * height > 8_294_400)) return null
                val time = min(30_000L, duration / 10) * 1000
                val bitmap = if (Build.VERSION.SDK_INT >= 27) {
                    val target = dimensions(width, height)
                    retriever.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, target.first, target.second)
                } else retriever.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                return bitmap?.let(::scaled)
            }
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun dimensions(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return MAX_WIDTH to MAX_HEIGHT
        val scale = min(1.0, min(MAX_WIDTH.toDouble() / width, MAX_HEIGHT.toDouble() / height))
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    private fun scaled(original: Bitmap): Bitmap {
        val size = dimensions(original.width, original.height)
        if (size.first == original.width && size.second == original.height) return original
        return try { Bitmap.createScaledBitmap(original, size.first, size.second, true) } finally { original.recycle() }
    }
}
