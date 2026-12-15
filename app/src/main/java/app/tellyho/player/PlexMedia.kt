package app.tellyho.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection

internal fun plexByteRange(position: Long, length: Long): String? {
    require(position >= 0)
    return when {
        length > 0 -> "bytes=" + position + "-" + Math.addExact(position, length - 1)
        position > 0 -> "bytes=" + position + "-"
        else -> null
    }
}

internal fun plexResponseLength(position: Long, length: Long, code: Int, range: String?, size: Long): Long {
    if (code == 206) {
        val start = range?.substringBefore('-')?.removePrefix("bytes ")?.toLongOrNull()
        if (start != position) throw IOException("Plex returned a different playback position.")
    } else if (position > 0 || code != 200) throw IOException("Plex does not support seeking within this file.")
    return if (length >= 0) length else size
}

// The player, logs and media session only ever see an opaque local URI. Open the file on a dedicated
// transport so credentials cannot be forwarded to redirects, third-party media, artwork or playlists.
@OptIn(UnstableApi::class)
private class PlexFileSource(private val library: PlexLibraryClient) : BaseDataSource(true) {
    private var request: HttpURLConnection? = null
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var remaining = -1L
    override fun getUri() = uri

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val target = dataSpec.uri
        val id = target.host ?: throw IOException("Missing Plex server.")
        val path = target.encodedPath ?: throw IOException("Missing Plex file.")
        if (target.scheme != "plex-media" || !plexPartPath.matches(path)) throw IOException("Invalid Plex file.")
        try {
            val session = library.session(id)
            val connection = plexRequest(session.base + path, session.server.access)
            request = connection
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Encoding", "identity")
            plexByteRange(dataSpec.position, dataSpec.length)?.let { connection.setRequestProperty("Range", it) }
            connection.plexSuccess()
            remaining = plexResponseLength(dataSpec.position, dataSpec.length, connection.responseCode,
                connection.getHeaderField("Content-Range"), connection.contentLengthLong)
            input = connection.inputStream
            uri = target
            transferStarted(dataSpec)
            return remaining
        } catch (failure: Exception) {
            library.discardSession(id)
            if (failure is PlexFailure && failure.status in listOf(401, 403, 498)) library.restrict(id, itemRequest = true)
            close()
            if (failure is IOException) throw failure
            throw IOException("Unable to open the Plex file.")
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val read = input?.read(buffer, offset, if (remaining < 0L) length else minOf(length.toLong(), remaining).toInt())
            ?: throw IOException("The Plex connection is closed.")
        if (read < 0) {
            if (remaining > 0) throw EOFException("Plex closed the stream early.")
            return C.RESULT_END_OF_INPUT
        }
        if (remaining > 0) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun close() {
        try { input?.close() } finally {
            input = null
            request?.disconnect()
            request = null
            if (uri != null) {
                uri = null
                transferEnded()
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal fun plexMediaSource(repository: LibraryRepository, item: MediaItem): MediaSource {
    val transport = DataSource.Factory { PlexFileSource(repository.plex) }
    return ProgressiveMediaSource.Factory(transport, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
        .createMediaSource(item)
}
