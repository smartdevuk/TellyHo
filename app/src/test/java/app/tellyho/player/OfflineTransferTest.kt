package app.tellyho.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineTransferTest {
    private lateinit var part: File
    @Before fun createPart() {
        part = File.createTempFile("offline-transfer-", ".part", ApplicationProvider.getApplicationContext<Application>().filesDir)
    }
    @After fun removePart() { part.delete() }

    private fun transfer(expected: Long = 60_000, space: Long = Long.MAX_VALUE) =
        OfflineTransfer(part, expected, availableBytes = { space })

    private fun withReplies(replies: List<(List<String>, OutputStream) -> Unit>, check: (String) -> Unit) {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val response = FutureTask<Unit> {
                replies.forEach { reply -> server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val headers = mutableListOf<String>()
                    while (true) { val line = reader.readLine(); if (line.isNullOrBlank()) break; headers.add(line) }
                    reply(headers, socket.getOutputStream())
                } }
            }
            val responder = thread(isDaemon = true) { response.run() }
            try { check("http://127.0.0.1:${server.localPort}/private-user/private-password/show.ts"); response.get(5, TimeUnit.SECONDS) }
            finally { server.close(); responder.join(1000) }
        }
    }

    private fun reply(output: OutputStream, body: ByteArray, status: Int = 200, headers: String = "", declared: Int = body.size) {
        output.write("HTTP/1.1 $status Reply\r\nContent-Type: video/mp2t\r\nContent-Length: $declared\r\n$headers\r\nConnection: close\r\n\r\n".replace("\r\n\r\nConnection", "\r\nConnection").toByteArray())
        output.write(body)
        output.flush()
    }

    @Test fun directMovieDownloadAcceptsVerifiedVideoButRejectsManifestBodiesAndBrokenFiles() {
        val video = programme()
        withReplies(listOf({ _, response -> reply(response, video) })) { address ->
            val ready = OfflineTransfer(part, 60_000L, vod = true).download(address)
            assertEquals(60_000L, ready.durationMs)
            assertArrayEquals(video, part.readBytes())
        }
        val playlist = "#EXTM3U".repeat(300).toByteArray()
        withReplies(listOf({ _, response -> reply(response, playlist) })) { address ->
            assertThrows(OfflineTransferException::class.java) { OfflineTransfer(part, 0L, vod = true).download(address) }
            assertEquals(0L, part.length())
        }
        withReplies(listOf({ _, response -> reply(response, video.copyOf(188 * 6)) })) { address ->
            assertThrows(OfflineTransferException::class.java) { OfflineTransfer(part, 60_000L, vod = true).download(address) }
            assertEquals(0L, part.length())
        }
    }

    private fun programme(durationMs: Long = 60_000, firstClock: Long = 0): ByteArray {
        val result = ByteArray(188 * 12) { 0xff.toByte() }
        for (packet in 0 until 12) {
            val at = packet * 188
            result[at] = 0x47
            result[at + 1] = 0
            result[at + 2] = if (packet == 0) 0 else 0x100.toByte()
            result[at + 1] = if (packet == 0) 0 else 1
            result[at + 3] = 0x10
            if (packet == 1 || packet == 11) {
                val clock = (firstClock + if (packet == 11) durationMs * 90 else 0) % (1L shl 33)
                result[at + 3] = 0x30
                result[at + 4] = 7
                result[at + 5] = 0x10
                result[at + 6] = (clock shr 25).toByte()
                result[at + 7] = (clock shr 17).toByte()
                result[at + 8] = (clock shr 9).toByte()
                result[at + 9] = (clock shr 1).toByte()
                result[at + 10] = (((clock and 1) shl 7) or 0x7e).toByte()
                result[at + 11] = 0
            }
        }
        result[1] = 0x40
        result[4] = 0
        byteArrayOf(0, 0xb0.toByte(), 13, 0, 1, 0xc1.toByte(), 0, 0, 0, 1, 0xe0.toByte(), 0x20, 0, 0, 0, 0)
            .copyInto(result, 5)
        val pmt = 2 * 188
        result[pmt + 1] = 0x40
        result[pmt + 2] = 0x20
        result[pmt + 4] = 0
        byteArrayOf(2, 0xb0.toByte(), 18, 0, 1, 0xc1.toByte(), 0, 0, 0xe1.toByte(), 0, 0xf0.toByte(), 0,
            0x1b, 0xe1.toByte(), 0, 0xf0.toByte(), 0, 0, 0, 0, 0).copyInto(result, pmt + 5)
        return result
    }

    @Test fun finishedProgrammeIsVerifiedAndReadyBytesAreReportedWithoutLeakingItsAddress() {
        val body = programme()
        val checkpoints = mutableListOf<OfflineTransferProgress>()
        withReplies(listOf({ _, output -> reply(output, body, headers = "ETag: \"archive-one\"\r\n") })) { url ->
            val result = transfer().download(url, onCheckpoint = checkpoints::add)

            assertEquals(60_000, result.durationMs)
            assertEquals(body.size.toLong(), result.bytes)
            assertArrayEquals(body, part.readBytes())
            assertEquals(0, checkpoints.first().bytes)
            assertEquals("\"archive-one\"", checkpoints.first().etag)
            assertEquals(body.size.toLong(), checkpoints.last().totalBytes)
            assertFalse(checkpoints.toString().contains("private-password"))
        }
    }

    @Test fun validatedRangeResumesThePartWithoutDuplicatingThePrefix() {
        val body = programme()
        val split = 188 * 5
        part.writeBytes(body.copyOfRange(0, split))
        withReplies(listOf({ headers, output ->
            assertTrue(headers.any { it.equals("Range: bytes=$split-", true) })
            assertTrue(headers.any { it.equals("If-Range: \"archive-one\"", true) })
            reply(output, body.copyOfRange(split, body.size), 206, "ETag: \"archive-one\"\r\nContent-Range: bytes $split-${body.lastIndex}/${body.size}\r\n")
        })) { url ->
            transfer().download(url, OfflineResume(body.size.toLong(), "\"archive-one\""))
            assertArrayEquals(body, part.readBytes())
        }
    }

    @Test fun ignoredRangeRestartsCleanlyAndPersistsNewValidatorsAfterTruncatingOldBytes() {
        val body = programme()
        part.writeBytes(ByteArray(188 * 5) { 42 })
        withReplies(listOf({ _, output -> reply(output, body, headers = "ETag: \"replacement\"\r\n") })) { url ->
            transfer().download(url, OfflineResume(body.size.toLong(), "\"old\""), onCheckpoint = {
                if (it.bytes == 0L) { assertEquals(0, part.length()); assertEquals("\"replacement\"", it.etag) }
            })
            assertArrayEquals(body, part.readBytes())
        }
    }

    @Test fun mismatchedPartialResponseIsDiscardedAndRetriedAsOneFreshFile() {
        val body = programme()
        val split = 188 * 5
        part.writeBytes(body.copyOfRange(0, split))
        withReplies(listOf(
            { _, output -> reply(output, byteArrayOf(), 206, "ETag: \"old\"\r\nContent-Range: bytes 1-2/${body.size}\r\n") },
            { headers, output -> assertFalse(headers.any { it.startsWith("Range:", true) }); reply(output, body, headers = "ETag: \"new\"\r\n") }
        )) { url ->
            transfer().download(url, OfflineResume(body.size.toLong(), "\"old\""))
            assertArrayEquals(body, part.readBytes())
        }
    }

    @Test fun prematureEofKeepsPartialBytesButCannotReturnReady() {
        val body = programme()
        val split = 188 * 5
        withReplies(listOf({ _, output -> reply(output, body.copyOfRange(0, split), headers = "ETag: \"archive\"\r\n", declared = body.size) })) { url ->
            val error = assertThrows(OfflineTransferException::class.java) { transfer().download(url) }
            assertFalse(error.message.orEmpty().contains("private-"))
            assertEquals(split.toLong(), part.length())
        }
    }

    @Test fun anUnsatisfiableRangeRestartsAndWeakValidatorsNeverAuthorizeAppending() {
        val body = programme()
        part.writeBytes(body.copyOfRange(0, 188 * 5))
        withReplies(listOf(
            { _, output -> reply(output, byteArrayOf(), 416) },
            { headers, output -> assertFalse(headers.any { it.startsWith("Range:", true) }); reply(output, body) }
        )) { url ->
            transfer().download(url, OfflineResume(body.size.toLong(), "\"stale\""))
            assertArrayEquals(body, part.readBytes())
        }
        part.writeBytes(ByteArray(188 * 5) { 1 })
        withReplies(listOf({ headers, output ->
            assertFalse(headers.any { it.startsWith("Range:", true) })
            reply(output, body)
        })) { url ->
            transfer().download(url, OfflineResume(body.size.toLong(), "W/\"weak\""))
            assertArrayEquals(body, part.readBytes())
        }
    }

    @Test fun finiteStreamsWithoutContentLengthGetAnExactSizeOnlyAfterVerifiedEof() {
        val body = programme()
        val progress = mutableListOf<OfflineTransferProgress>()
        withReplies(listOf({ _, output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(body)
        })) { url ->
            val result = transfer().download(url, onCheckpoint = progress::add)
            assertEquals(-1, progress.first().totalBytes)
            assertEquals(body.size.toLong(), result.totalBytes)
            assertEquals(body.size.toLong(), progress.last().totalBytes)
        }
    }

    @Test fun aCompletedSavedPartWithoutValidatorsCanBeVerifiedWithoutOpeningTheProvider() {
        val body = programme()
        part.writeBytes(body)

        val result = transfer(space = 0).download("https://must-not-open.invalid/private", OfflineResume(body.size.toLong()))

        assertEquals(60_000, result.durationMs)
        assertEquals(body.size.toLong(), result.bytes)
    }

    @Test fun htmlAndTruncatedProgrammeDurationsAreNeverMarkedReady() {
        withReplies(listOf({ _, output -> reply(output, "<html>provider login</html>".toByteArray()) })) { url ->
            assertThrows(OfflineTransferException::class.java) { transfer().download(url) }
            assertEquals(0, part.length())
        }
        withReplies(listOf({ _, output -> reply(output, programme(40_000)) })) { url ->
            assertThrows(OfflineTransferException::class.java) { transfer().download(url) }
            assertEquals(0, part.length())
        }
    }

    @Test fun pcrWrapAndMinutePaddingAreAcceptedButOverlongLiveContentIsNot() {
        part.writeBytes(programme(90_000, (1L shl 33) - 30_000 * 90))
        assertEquals(90_000, OfflineTransportStream.verify(part, 60_000))
        part.writeBytes(programme(180_000))
        assertThrows(OfflineTransferException::class.java) { OfflineTransportStream.verify(part, 60_000) }
    }

    @Test fun insufficientStorageIsRejectedBeforeAnyProviderConnection() {
        val error = assertThrows(OfflineTransferException::class.java) {
            transfer(space = 128L * 1024 * 1024).download("https://must-not-open.invalid/private")
        }
        assertTrue(error.message.orEmpty().contains("storage"))
        assertEquals(0, part.length())
    }

    @Test fun restartingAfterIgnoredRangeReclaimsTheOldPartialFilesSpace() {
        val body = programme()
        val reserve = 256L * 1024 * 1024
        part.writeBytes(body.copyOfRange(0, 188 * 5))
        val downloader = OfflineTransfer(part, 60_000, availableBytes = { reserve + body.size - part.length() })
        withReplies(listOf({ _, output -> reply(output, body) })) { url ->
            downloader.download(url, OfflineResume(body.size.toLong(), "\"archive\""))
            assertArrayEquals(body, part.readBytes())
        }
    }

    @Test fun aRealMpegTsSampleHasAProgrammeMapAndVerifiedPlaybackDuration() {
        javaClass.getResourceAsStream("/offline-sample.ts")!!.use { input -> part.outputStream().use { output -> input.copyTo(output) } }

        val duration = OfflineTransportStream.verify(part, 4_000)

        assertTrue(duration in 3_000..5_000)
    }

    @Test fun cancellationClosesTheActiveTransferAndPreservesItsPart() {
        val began = CountDownLatch(1)
        val finishServer = CountDownLatch(1)
        val body = programme()
        val transfer = transfer()
        withReplies(listOf({ _, output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nETag: \"archive\"\r\n\r\n".toByteArray())
            output.write(body.copyOfRange(0, 188 * 5)); output.flush()
            began.countDown()
            finishServer.await(5, TimeUnit.SECONDS)
        })) { url ->
            val downloaded = FutureTask<OfflineTransferResult> { transfer.download(url) }
            thread(isDaemon = true) { downloaded.run() }
            assertTrue(began.await(5, TimeUnit.SECONDS))

            transfer.cancel()
            finishServer.countDown()

            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { downloaded.get(5, TimeUnit.SECONDS) }
            assertTrue("Expected a paused transfer, got ${error.cause}", error.cause is OfflineTransferPaused)
            assertTrue(part.length() <= 188 * 5)
        }
    }
}
