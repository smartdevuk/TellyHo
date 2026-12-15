package app.tellyho.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackException.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal data class PlaybackFailure(val message: String, val details: String, val canTryCompatibility: Boolean,
                                    val canTryLiveTransport: Boolean = false)

@OptIn(UnstableApi::class)
internal fun playbackFailure(error: PlaybackException): PlaybackFailure {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
    val response = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    val initialisation = causes.filterIsInstance<DecoderInitializationException>().firstOrNull()
    val decoding = causes.filterIsInstance<MediaCodecDecoderException>().firstOrNull()
    val format = (error as? ExoPlaybackException)?.rendererFormat
    val mime = (format?.sampleMimeType ?: initialisation?.mimeType ?: decoding?.codecInfo?.mimeType)
        ?.takeIf { it.matches(Regex("(?:audio|video|application)/[A-Za-z0-9.+_-]{1,70}")) }
    val decoder = (initialisation?.codecInfo?.name ?: decoding?.codecInfo?.name)
        ?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,100}")) }
    val media = when {
        mime?.startsWith("audio/") == true -> "audio"
        mime?.startsWith("video/") == true -> "video"
        else -> "audio or video"
    }
    val compatible = format?.drmInitData == null && error.errorCode in setOf(ERROR_CODE_DECODER_INIT_FAILED, ERROR_CODE_DECODING_FAILED,
        ERROR_CODE_AUDIO_TRACK_INIT_FAILED, ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED, ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED)
    val networkIssue = when {
        causes.any { it is SSLException } -> "A secure connection could not be verified. Check the device date and the provider’s HTTPS address."
        causes.any { it is UnknownHostException } -> "The provider’s server name could not be found. Check its address or try another network."
        causes.any { it is SocketTimeoutException } -> "The provider took too long to respond. Retry or choose another channel."
        causes.any { it is ConnectException } -> "The provider’s server could not be reached. Try another network or check the server address."
        else -> null
    }
    val message = when (error.errorCode) {
        ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, ERROR_CODE_IO_UNSPECIFIED -> networkIssue ?: "Could not connect to the provider. Check this device’s internet connection and try again."
        ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "Android blocked an insecure stream. Check whether your provider offers an HTTPS address."
        ERROR_CODE_IO_FILE_NOT_FOUND -> "The media file could not be found. Check that it is still available."
        ERROR_CODE_IO_NO_PERMISSION -> "The player does not have permission to open this media."
        ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "This position is unavailable. Try an earlier point in the programme."
        ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, ERROR_CODE_TIMEOUT -> "The provider took too long to respond. Try again or choose another channel."
        ERROR_CODE_IO_BAD_HTTP_STATUS -> when (response?.responseCode) {
            401, 403 -> "The provider refused this stream. Check your provider login and allowed connections."
            404, 410 -> "This stream is unavailable. Refresh your provider or try another channel version."
            429 -> "The provider is limiting requests. Wait a moment, then try again."
            in 500..599 -> "The provider could not serve this stream. Try again shortly or choose another channel."
            else -> "The provider returned an error for this stream. Try again or choose another channel."
        }
        ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> "The provider returned something other than a playable stream. Refresh your provider and try again."
        ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "This device does not support this stream’s $media format. Try another version of the channel."
        ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "This stream exceeds this device’s playback capabilities. Try an HD or SD version of the channel."
        ERROR_CODE_DECODER_INIT_FAILED, ERROR_CODE_DECODING_FAILED -> "This device could not decode the $media. Try another channel version if retrying fails."
        ERROR_CODE_DECODER_QUERY_FAILED -> "This device could not report its playback support. Restart the app and try again."
        ERROR_CODE_AUDIO_TRACK_INIT_FAILED, ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "This device could not play the audio. Try another audio track if retrying fails."
        ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED, ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED -> "This device’s audio output failed. Try again or choose another audio track."
        ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> "Another app interrupted the decoder. Close other video apps and try again."
        ERROR_CODE_BEHIND_LIVE_WINDOW -> "Playback fell behind the live broadcast. Retry to return to live TV."
        ERROR_CODE_PARSING_CONTAINER_MALFORMED, ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            "This stream’s format could not be read. Try another channel version or refresh your provider."
        in ERROR_CODE_DRM_UNSPECIFIED..ERROR_CODE_DRM_LICENSE_EXPIRED -> "This protected stream could not be played. Check access with your provider."
        ERROR_CODE_CONCURRENT_STREAM_LIMIT -> "The provider’s connection limit has been reached. Stop playback on another device and try again."
        ERROR_CODE_AUTHENTICATION_EXPIRED -> "Your provider login has expired. Check the provider details in Settings."
        else -> "Playback could not continue. Retry or try another channel version."
    }
    // Only structured playback fields are exposed. Exception text and media metadata can contain provider credentials.
    val details = buildList {
        add("${error.errorCodeName} (${error.errorCode})")
        response?.let { add("HTTP ${it.responseCode}") }
        mime?.let { add(it) }
        decoder?.let { add(it) }
    }.joinToString(" · ")
    val alternateStream = error.errorCode in ERROR_CODE_IO_UNSPECIFIED..ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED &&
        response?.responseCode !in setOf(401, 429) && causes.none { it is SSLException || it is UnknownHostException }
    return PlaybackFailure(message, details, compatible, alternateStream)
}
