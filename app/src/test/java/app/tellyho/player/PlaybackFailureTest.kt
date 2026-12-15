package app.tellyho.player

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackException.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaybackFailureTest {
    private val privateUrl = "https://provider.example/live/private-user/private-password/1.ts"

    @Test fun connectionFailuresAreDistinctFromUnsupportedMediaAndDoNotOfferDecoderRecovery() {
        val network = playbackFailure(PlaybackException(privateUrl, IOException(privateUrl), ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        val timeout = playbackFailure(PlaybackException(privateUrl, null, ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        val format = Format.Builder().setSampleMimeType("audio/ac3").build()
        val audio = playbackFailure(ExoPlaybackException.createForRenderer(IllegalStateException(privateUrl),
            "AudioRenderer", 1, format, C.FORMAT_UNSUPPORTED_TYPE, false, ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))

        assertTrue(network.message.contains("internet connection"))
        assertTrue(timeout.message.contains("too long"))
        assertTrue(audio.message.contains("audio format"))
        assertTrue(audio.details.contains("audio/ac3"))
        for (failure in listOf(network, timeout, audio)) {
            assertFalse(failure.canTryCompatibility)
            assertFalse((failure.message + failure.details).contains(privateUrl))
        }
    }

    @Test fun providerHttpFailuresIdentifyTheResponseWithoutExposingCredentialsOrResponseText() {
        for ((status, phrase) in mapOf(403 to "refused", 404 to "unavailable", 429 to "limiting", 503 to "could not serve")) {
            val response = HttpDataSource.InvalidResponseCodeException(status, privateUrl, IOException(privateUrl),
                mapOf("Authorization" to listOf(privateUrl)), DataSpec.Builder().setUri(privateUrl).build(), privateUrl.toByteArray())
            val failure = playbackFailure(PlaybackException(privateUrl, response, ERROR_CODE_IO_BAD_HTTP_STATUS))

            assertTrue(failure.message.contains(phrase))
            assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS (2004) · HTTP $status", failure.details)
            assertFalse(failure.canTryCompatibility)
            assertFalse(failure.message.contains("private-"))
        }
    }

    @Test fun decoderFailuresExposeOnlyFormatAndCodecAndOfferCompatibilityPlayback() {
        val format = Format.Builder().setId(privateUrl).setLabel(privateUrl).setSampleMimeType("video/avc").build()
        val codec = MediaCodecInfo.newInstance("OMX.vendor.h264.decoder", "video/avc", "video/avc", null,
            true, false, true, false, false)
        val cause = DecoderInitializationException(format, IllegalStateException(privateUrl), false, codec)
        val error = ExoPlaybackException.createForRenderer(cause, "VideoRenderer", 0, format,
            C.FORMAT_HANDLED, false, ERROR_CODE_DECODER_INIT_FAILED)

        val failure = playbackFailure(error)

        assertTrue(failure.canTryCompatibility)
        assertTrue(failure.message.contains("video"))
        assertEquals("ERROR_CODE_DECODER_INIT_FAILED (4001) · video/avc · OMX.vendor.h264.decoder", failure.details)
        assertFalse((failure.message + failure.details).contains("private-"))

        val runtimeFailure = playbackFailure(PlaybackException(privateUrl,
            MediaCodecDecoderException(IllegalStateException(privateUrl), codec), ERROR_CODE_DECODING_FAILED))
        assertEquals("ERROR_CODE_DECODING_FAILED (4003) · video/avc · OMX.vendor.h264.decoder", runtimeFailure.details)
    }

    @Test fun onlyDecoderAndAudioOutputFailuresOfferCompatibility() {
        for (code in listOf(ERROR_CODE_DECODER_INIT_FAILED, ERROR_CODE_DECODING_FAILED,
            ERROR_CODE_AUDIO_TRACK_INIT_FAILED, ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)) {
            assertTrue(playbackFailure(PlaybackException(null, null, code)).canTryCompatibility)
        }
        for (code in listOf(ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES, ERROR_CODE_DECODER_QUERY_FAILED,
            ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, ERROR_CODE_DRM_LICENSE_EXPIRED, ERROR_CODE_UNSPECIFIED)) {
            assertFalse(playbackFailure(PlaybackException(null, null, code)).canTryCompatibility)
        }
    }

    @Test fun unknownFailuresAndMalformedFormatFieldsNeverEchoRawMessages() {
        val format = Format.Builder().setSampleMimeType(privateUrl).setLabel(privateUrl).build()
        val error = ExoPlaybackException.createForRenderer(IllegalStateException(privateUrl), "VideoRenderer", 0,
            format, C.FORMAT_UNSUPPORTED_TYPE, false, ERROR_CODE_UNSPECIFIED)

        val failure = playbackFailure(error)

        assertEquals("ERROR_CODE_UNSPECIFIED (1000)", failure.details)
        assertFalse(failure.message.contains("private-"))
        assertFalse(failure.canTryCompatibility)
    }

    @Test fun dnsAndTlsProblemsExplainWhatToCheckWithoutRetryingTheSameServerInAnotherFormat() {
        for ((cause, phrase) in listOf(java.net.UnknownHostException(privateUrl) to "server name",
            javax.net.ssl.SSLHandshakeException(privateUrl) to "secure connection")) {
            val failure = playbackFailure(PlaybackException(privateUrl, IOException(cause), ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))

            assertTrue(failure.message.contains(phrase))
            assertFalse(failure.canTryLiveTransport)
            assertFalse(failure.canTryCompatibility)
            assertFalse((failure.message + failure.details).contains("private-"))
        }
    }
}
