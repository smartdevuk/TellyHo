package app.tellyho.player

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal data class OfflineResume(val totalBytes: Long = -1, val etag: String = "", val lastModified: String = "")
internal data class OfflineTransferProgress(val bytes: Long, val totalBytes: Long, val etag: String, val lastModified: String)
internal data class OfflineTransferResult(val bytes: Long, val totalBytes: Long, val durationMs: Long, val etag: String, val lastModified: String)
internal class OfflineTransferException(message: String, val discardPartial: Boolean = false) : IOException(message)
internal class OfflineTransferPaused(val timedOut: Boolean = false) : IOException(if (timedOut) "Download paused after running for several hours. Resume when ready." else "Download paused.")

internal interface OfflineTransferTask {
    fun download(url: String, resume: OfflineResume = OfflineResume(), onCheckpoint: (OfflineTransferProgress) -> Unit = {},
                 shouldContinue: () -> Boolean = { true }): OfflineTransferResult
    fun cancel()
}

internal class OfflineTransfer(
    private val partFile: File,
    private val expectedDurationMs: Long,
    private val reserveBytes: Long = 256L * 1024 * 1024,
    private val availableBytes: () -> Long = { partFile.parentFile?.usableSpace ?: 0L },
    private val nanoTime: () -> Long = System::nanoTime,
    private val vod: Boolean = false,
    private val plex: PlexDownload? = null,
    private val userAgent: String = "",
) : OfflineTransferTask {
    private val started = AtomicBoolean(false)
    private val connectionLock = Any()
    @Volatile private var cancelled = false
    private var activeConnection: HttpURLConnection? = null
    private var activeInput: InputStream? = null
    private var startedAt = 0L

    override fun cancel() {
        val active = synchronized(connectionLock) {
            cancelled = true
            activeConnection to activeInput
        }
        runCatching { active.first?.disconnect() }
        runCatching { active.second?.close() }
    }

    override fun download(url: String, resume: OfflineResume,
                          onCheckpoint: (OfflineTransferProgress) -> Unit, shouldContinue: () -> Boolean): OfflineTransferResult {
        check(started.compareAndSet(false, true)) { "Create a new transfer when resuming a download." }
        if ((!vod && expectedDurationMs == 0L) || expectedDurationMs !in 0..86_400_000L) throw OfflineTransferException("Choose a programme lasting up to 24 hours.")
        startedAt = nanoTime()
        val maximumBytes = if (vod) 64L * 1024 * 1024 * 1024 else minOf(32L * 1024 * 1024 * 1024, (expectedDurationMs / 1000 + 90) * 12_500_000L)
        var metadata = resume.copy(etag = strongEtag(resume.etag), lastModified = modifiedDate(resume.lastModified))
        var freshAttempt = false
        try {
            ensureRunning(shouldContinue)
            var address = plex?.prepare { ensureRunning(shouldContinue) } ?: url
            while (true) {
                ensureRunning(shouldContinue)
                val existing = partFile.length()
                if (plex == null && !freshAttempt && existing > 0 && existing == metadata.totalBytes && existing <= maximumBytes) {
                    return completed(metadata, onCheckpoint, shouldContinue)
                }
                requireSpace(0)
                val resumable = !freshAttempt && existing > 0 && metadata.totalBytes > 0 && existing < metadata.totalBytes &&
                    (metadata.etag.isNotEmpty() || metadata.lastModified.isNotEmpty())
                val offset = if (resumable) existing else 0L
                val request = open(address, offset, metadata, shouldContinue)
                if (plex != null && plex.needsConversion(request.responseCode)) {
                    close(request)
                    plex.finish()
                    // A converted download cannot be appended to bytes from the original.
                    freshAttempt = true
                    address = plex.prepare(convert = true) { ensureRunning(shouldContinue) }
                    continue
                }
                try {
                    val status = request.responseCode
                    val range = if (status == HttpURLConnection.HTTP_PARTIAL) contentRange(request.getHeaderField("Content-Range")) else null
                    val badResume = offset > 0 && (status == 416 || (status == HttpURLConnection.HTTP_PARTIAL &&
                        (range == null || range.first != offset || range.third != metadata.totalBytes || !sameValidator(request, metadata))))
                    if (badResume) {
                        freshAttempt = true
                        continue
                    }
                    if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL) throw responseFailure(status)
                    if (status == HttpURLConnection.HTTP_PARTIAL && (offset == 0L || range == null)) {
                        throw OfflineTransferException("The provider returned an incomplete file. Retry the download.")
                    }
                    plex?.confirmOriginal()
                    val append = status == HttpURLConnection.HTTP_PARTIAL
                    val start = if (append) offset else 0L
                    val declaredLength = request.contentLengthLong
                    val bodyLength = if (append) range!!.second - range.first + 1 else declaredLength
                    if (append && declaredLength >= 0 && declaredLength != bodyLength) {
                        throw OfflineTransferException("The provider returned an inconsistent download. Retry it.")
                    }
                    val total = if (append) range!!.third else declaredLength
                    if (total > maximumBytes) throw OfflineTransferException("This download is unexpectedly large. Try another channel version.")
                    val reclaimed = if (append) 0L else existing
                    requireSpace(if (total >= 0) (total - start - reclaimed).coerceAtLeast(0) else 0)
                    val type = request.contentType.orEmpty().lowercase()
                    if (listOf("html", "json", "xml", "mpegurl").any(type::contains) ||
                        request.getHeaderField("Content-Encoding").orEmpty().let { it.isNotBlank() && !it.equals("identity", true) }) {
                        throw OfflineTransferException("The provider did not return a downloadable TV programme.")
                    }
                    metadata = OfflineResume(total, strongEtag(request.getHeaderField("ETag")), modifiedDate(request.getHeaderField("Last-Modified")))
                    if (append) metadata = metadata.copy(etag = metadata.etag.ifBlank { resume.etag }, lastModified = metadata.lastModified.ifBlank { resume.lastModified })
                    var bytes = start
                    var prefixChecked = false
                    var lastCheckpoint = nanoTime()
                    var nextDiskCheck = start + 1024 * 1024
                    val input = request.inputStream
                    synchronized(connectionLock) {
                        if (cancelled) { input.close(); throw OfflineTransferPaused() }
                        activeInput = input
                    }
                    input.use {
                        FileOutputStream(partFile, append).use { output ->
                            requireSpace(if (total >= 0) (total - start).coerceAtLeast(0) else 0)
                            // Truncate stale content before persisting new validators; never associate old bytes with a new entity.
                            onCheckpoint(OfflineTransferProgress(bytes, total, metadata.etag, metadata.lastModified))
                            val buffer = ByteArray(65_536)
                            while (true) {
                                ensureRunning(shouldContinue)
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                if (bytes + count > maximumBytes || (total >= 0 && bytes + count > total)) {
                                    throw OfflineTransferException("The provider sent more data than expected. Retry the download.")
                                }
                                output.write(buffer, 0, count)
                                bytes += count
                                if (!prefixChecked && bytes >= 188 * 5) {
                                    if (vod) OfflineVideo.verifyPrefix(partFile) else OfflineTransportStream.verifyPrefix(partFile)
                                    prefixChecked = true
                                }
                                if (bytes >= nextDiskCheck) { requireSpace(0); nextDiskCheck = bytes + 1024 * 1024 }
                                if (nanoTime() - lastCheckpoint >= 500_000_000L) {
                                    onCheckpoint(OfflineTransferProgress(bytes, total, metadata.etag, metadata.lastModified))
                                    lastCheckpoint = nanoTime()
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    ensureRunning(shouldContinue)
                    onCheckpoint(OfflineTransferProgress(bytes, total, metadata.etag, metadata.lastModified))
                    if (bodyLength >= 0 && bytes - start != bodyLength) throw OfflineTransferException("The connection ended before the download finished. Retry to continue.")
                    if (total >= 0 && bytes < total) {
                        if (metadata.etag.isBlank() && metadata.lastModified.isBlank()) throw OfflineTransferException("The provider could not safely continue this download. Retry it.")
                        continue
                    }
                    return completed(metadata.copy(totalBytes = bytes), onCheckpoint, shouldContinue)
                } finally {
                    close(request)
                }
            }
        } catch (error: OfflineTransferPaused) {
            throw error
        } catch (error: OfflineTransferException) {
            if (cancelled || !shouldContinue() || Thread.currentThread().isInterrupted) throw OfflineTransferPaused()
            if (error.discardPartial) {
                FileOutputStream(partFile, false).use { }
                onCheckpoint(OfflineTransferProgress(0, -1, "", ""))
            }
            throw error
        } catch (_: SocketTimeoutException) {
            if (cancelled || !shouldContinue() || Thread.currentThread().isInterrupted) throw OfflineTransferPaused()
            throw OfflineTransferException("The provider stopped responding. Retry to continue the download.")
        } catch (_: IOException) {
            if (cancelled || !shouldContinue() || Thread.currentThread().isInterrupted) throw OfflineTransferPaused()
            throw OfflineTransferException("The download was interrupted. Check the connection, then retry.")
        } catch (error: Exception) {
            // A concurrent disconnect can also invalidate a platform HTTP stream while its headers are being opened.
            if (cancelled || !shouldContinue() || Thread.currentThread().isInterrupted) throw OfflineTransferPaused()
            throw error
        } finally {
            synchronized(connectionLock) { activeConnection }?.let(::close)
            plex?.finish()
        }
    }

    private fun completed(metadata: OfflineResume, checkpoint: (OfflineTransferProgress) -> Unit, shouldContinue: () -> Boolean): OfflineTransferResult {
        ensureRunning(shouldContinue)
        val duration = try {
            if (vod) OfflineVideo.verify(partFile, expectedDurationMs) else OfflineTransportStream.verify(partFile, expectedDurationMs)
        } catch (error: OfflineTransferException) {
            FileOutputStream(partFile, false).use { }
            checkpoint(OfflineTransferProgress(0, -1, "", ""))
            throw error
        }
        ensureRunning(shouldContinue)
        val bytes = partFile.length()
        checkpoint(OfflineTransferProgress(bytes, bytes, metadata.etag, metadata.lastModified))
        return OfflineTransferResult(bytes, bytes, duration, metadata.etag, metadata.lastModified)
    }

    private fun open(address: String, offset: Long, metadata: OfflineResume, shouldContinue: () -> Boolean): HttpURLConnection {
        var url = address
        repeat(6) { redirects ->
            ensureRunning(shouldContinue)
            val parsed = runCatching { URL(httpUrl(url)) }.getOrElse { throw OfflineTransferException("This provider has an invalid download address.") }
            val request = plex?.request(url) ?: parsed.openConnection() as HttpURLConnection
            request.connectTimeout = 15_000
            request.readTimeout = 15_000
            request.instanceFollowRedirects = false
            request.setRequestProperty("User-Agent", userAgent.ifBlank { "TellyHo/${BuildConfig.VERSION_NAME} Android" })
            request.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) {
                request.setRequestProperty("Range", "bytes=$offset-")
                request.setRequestProperty("If-Range", metadata.etag.ifBlank { metadata.lastModified })
            }
            synchronized(connectionLock) {
                if (cancelled) throw OfflineTransferPaused()
                activeConnection = request
            }
            val status = request.responseCode
            if (status !in listOf(301, 302, 303, 307, 308)) return request
            val location = request.getHeaderField("Location")
            close(request)
            if (plex != null) throw OfflineTransferException("Plex redirected the download. Refresh Plex and try again.")
            if (redirects == 5 || location.isNullOrBlank()) throw OfflineTransferException("The provider redirected this download too many times.")
            url = runCatching { URL(parsed, location).toString() }.getOrElse { throw OfflineTransferException("The provider returned an invalid download address.") }
        }
        throw OfflineTransferException("The provider redirected this download too many times.")
    }

    private fun close(request: HttpURLConnection) {
        val input = synchronized(connectionLock) {
            if (activeConnection !== request) null else activeInput.also { activeInput = null; activeConnection = null }
        }
        runCatching { request.disconnect() }
        runCatching { input?.close() }
    }

    private fun ensureRunning(shouldContinue: () -> Boolean) {
        if (cancelled || !shouldContinue() || Thread.currentThread().isInterrupted) throw OfflineTransferPaused()
        if (nanoTime() - startedAt >= 21_000_000_000_000L) throw OfflineTransferPaused(timedOut = true)
    }

    private fun requireSpace(remaining: Long) {
        if (availableBytes() < reserveBytes + remaining) throw OfflineTransferException("Not enough free storage. Remove a saved programme or free some space, then retry.")
    }

    private fun responseFailure(status: Int) = OfflineTransferException(if (plex != null) when (status) {
        401, 498 -> "The Plex sign-in expired before the file arrived. Reconnect this profile and retry."
        403 -> "Plex refused the file. Check this profile’s download permissions and retry."
        404, 410 -> "The Plex file is no longer available. Refresh the library and try again."
        503 -> "Plex is still preparing this video. Wait a moment and retry."
        509 -> "Plex doesn’t have enough bandwidth to send the file. Retry when the server is less busy."
        else -> "Plex couldn’t send the prepared video. Check the server and retry."
    } else when (status) {
        401, 403, 498 -> "The provider refused this download. Check your provider account and allowed connections."
        404, 410 -> if (vod) "This title is no longer available from the provider." else "This catch-up programme is no longer available from the provider."
        429 -> "The provider is limiting downloads. Wait a moment before retrying."
        else -> "The provider could not supply this download. Try again later."
    })

    private fun sameValidator(request: HttpURLConnection, saved: OfflineResume): Boolean =
        if (saved.etag.isNotBlank()) strongEtag(request.getHeaderField("ETag")) == saved.etag
        else modifiedDate(request.getHeaderField("Last-Modified")) == saved.lastModified

    private fun strongEtag(value: String?): String = value?.trim()?.takeIf {
        it.length in 2..512 && it.startsWith('"') && it.endsWith('"') && '\r' !in it && '\n' !in it
    }.orEmpty()

    private fun modifiedDate(value: String?): String = value?.trim()?.takeIf {
        it.length <= 100 && runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME) }.isSuccess
    }.orEmpty()

    private fun contentRange(value: String?): Triple<Long, Long, Long>? {
        val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(value.orEmpty().trim()) ?: return null
        val (start, end, total) = match.destructured
        val first = start.toLongOrNull() ?: return null
        val last = end.toLongOrNull() ?: return null
        val length = total.toLongOrNull() ?: return null
        return Triple(first, last, length).takeIf { first >= 0 && last >= first && last < length }
    }
}

internal object OfflineTransportStream {
    private const val PACKET_BYTES = 188
    private const val WINDOW_BYTES = PACKET_BYTES * 22_310
    private const val PCR_WRAP = 1L shl 33

    fun verifyPrefix(file: File) {
        RandomAccessFile(file, "r").use { input ->
            val prefix = ByteArray(PACKET_BYTES * 5).also(input::readFully)
            if ((0 until 5).any { prefix[it * PACKET_BYTES] != 0x47.toByte() }) {
                throw OfflineTransferException("The provider did not return a downloadable TV programme.", discardPartial = true)
            }
        }
    }

    fun verify(file: File, expectedDurationMs: Long): Long {
        val failure = "The provider did not supply a complete, verifiable programme. It has not been marked ready offline; retry later."
        if (file.length() < PACKET_BYTES * 5 || file.length() % PACKET_BYTES != 0L) throw OfflineTransferException(failure)
        RandomAccessFile(file, "r").use { input ->
            val first = ByteArray(minOf(file.length(), WINDOW_BYTES.toLong()).toInt()).also(input::readFully)
            val lastStart = (file.length() - WINDOW_BYTES).coerceAtLeast(0) / PACKET_BYTES * PACKET_BYTES
            input.seek(lastStart)
            val last = ByteArray((file.length() - lastStart).toInt()).also(input::readFully)
            val firstClocks = linkedMapOf<Int, Long>()
            val lastClocks = linkedMapOf<Int, Long>()
            val programmeMapPids = mutableSetOf<Int>()
            val programmeClockPids = mutableMapOf<Int, Int>()
            fun scan(bytes: ByteArray, firstOnly: Boolean, clocks: MutableMap<Int, Long>) {
                for (position in bytes.indices step PACKET_BYTES) {
                    fun byte(offset: Int) = bytes[position + offset].toInt() and 255
                    if (byte(0) != 0x47 || byte(1) and 0x80 != 0) throw OfflineTransferException(failure)
                    val pid = ((byte(1) and 31) shl 8) or byte(2)
                    val adaptation = (byte(3) shr 4) and 3
                    if (adaptation == 0) throw OfflineTransferException(failure)
                    if (firstOnly && adaptation in listOf(1, 3) && byte(1) and 0x40 != 0) {
                        val payload = if (adaptation == 3) 5 + byte(4) else 4
                        if (payload < PACKET_BYTES) {
                            val table = payload + 1 + byte(payload)
                            if (table + 12 < PACKET_BYTES) {
                                val sectionEnd = table + 3 + (((byte(table + 1) and 15) shl 8) or byte(table + 2)) - 4
                                if (sectionEnd in (table + 8)..PACKET_BYTES) {
                                    if (pid == 0 && byte(table) == 0) {
                                        for (entry in (table + 8) until sectionEnd step 4) {
                                            if (entry + 3 < sectionEnd && (byte(entry) != 0 || byte(entry + 1) != 0)) {
                                                programmeMapPids.add(((byte(entry + 2) and 31) shl 8) or byte(entry + 3))
                                            }
                                        }
                                    } else if (byte(table) == 2) {
                                        val streams = table + 12 + (((byte(table + 10) and 15) shl 8) or byte(table + 11))
                                        if (streams + 5 <= sectionEnd) programmeClockPids[pid] = ((byte(table + 8) and 31) shl 8) or byte(table + 9)
                                    }
                                }
                            }
                        }
                    }
                    if (adaptation !in 2..3 || byte(4) < 7 || byte(4) > 183 || byte(5) and 0x10 == 0) continue
                    val clock = (byte(6).toLong() shl 25) or (byte(7).toLong() shl 17) or (byte(8).toLong() shl 9) or
                        (byte(9).toLong() shl 1) or (byte(10).toLong() shr 7)
                    if (!firstOnly || pid !in clocks) clocks[pid] = clock
                }
            }
            scan(first, true, firstClocks)
            scan(last, false, lastClocks)
            val clockPids = programmeMapPids.mapNotNull(programmeClockPids::get)
            val duration = firstClocks.filterKeys { it in clockPids }.mapNotNull { (pid, clock) -> lastClocks[pid]?.let { ((it - clock + PCR_WRAP) % PCR_WRAP) * 1000 / 90_000 } }
                .minByOrNull { abs(it - expectedDurationMs) } ?: throw OfflineTransferException(failure)
            val shortfall = minOf(15_000, maxOf(1_000, expectedDurationMs / 100))
            if (duration < expectedDurationMs - shortfall || duration > expectedDurationMs + 90_000) throw OfflineTransferException(failure)
            return duration
        }
    }
}
