package app.tellyho.player

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile

// A VOD response may be an MP4/QuickTime file, Matroska/WebM, or a transport stream.
// Reject provider error pages, live playlists and encrypted streaming manifests before filling storage.
internal object OfflineVideo {
    private const val invalid = "This provider did not return a supported video file. Try a different version."
    private const val incomplete = "The video appears incomplete or unreadable. Retry or choose another version."

    fun verifyPrefix(file: File): Boolean {
        if (file.length() < 940) throw OfflineTransferException(invalid, discardPartial = true)
        val head = ByteArray(940)
        RandomAccessFile(file, "r").use { it.readFully(head) }
        if ((0..4).all { head[it * 188] == 0x47.toByte() }) return true
        val atom = String(head, 4, 4, Charsets.US_ASCII)
        val ebml = head[0] == 0x1a.toByte() && head[1] == 0x45.toByte() && head[2] == 0xdf.toByte() && head[3] == 0xa3.toByte()
        if (!ebml && atom !in setOf("ftyp", "moov", "mdat", "wide", "free", "skip")) {
            throw OfflineTransferException(invalid, discardPartial = true)
        }
        return false
    }

    fun verify(file: File, expectedMs: Long): Long {
        if (verifyPrefix(file) && expectedMs > 0) return OfflineTransportStream.verify(file, expectedMs)
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw OfflineTransferException(invalid)
            val format = extractor.getTrackFormat(track)
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1_000 else 0L
            if (duration !in 1..86_400_000L || (expectedMs > 0 && duration < expectedMs - maxOf(30_000L, expectedMs / 20))) {
                throw OfflineTransferException(incomplete)
            }
            // Test the tail too. A truncated MP4 can report a full duration in its header.
            extractor.selectTrack(track)
            extractor.seekTo((duration - 1) * 1_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val tail = extractor.sampleTime
            if (tail < 0 || tail / 1_000 + 60_000 < duration) throw OfflineTransferException(incomplete)
            duration
        } catch (failure: OfflineTransferException) {
            throw failure
        } catch (_: Exception) {
            throw OfflineTransferException(incomplete)
        } finally { extractor.release() }
    }
}
