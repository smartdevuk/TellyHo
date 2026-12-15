package app.tellyho.player

import android.app.Application
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Resetter
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [PlaybackAudioDecodersTest.FfmpegCapabilities::class],
    instrumentedPackages = ["androidx.media3.decoder.ffmpeg"])
class PlaybackAudioDecodersTest {
    @Before fun clearCodecCapabilities() {
        MediaCodecUtil.clearDecoderInfoCache()
        FfmpegCapabilities.reset()
    }

    @Test fun normalPlaybackKeepsPlatformFirstAndIncludesSoftwareForMissingAudioFormats() {
        addAacDecoder()
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val renderers = audioRenderers(decoders)

        assertTrue(renderers[0] is MediaCodecAudioRenderer)
        assertTrue(renderers[1] is FfmpegAudioRenderer)
        assertEquals(C.FORMAT_HANDLED, support(renderers[0], format(MimeTypes.AUDIO_AAC)))
        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE, support(renderers[0], format(MimeTypes.AUDIO_MPEG_L2)))
        assertEquals(C.FORMAT_HANDLED, support(renderers[1], format(MimeTypes.AUDIO_MPEG_L2)))
    }

    @Test fun compatibilityChangesTheAlreadyCreatedRenderersToSoftwareAndCanRestorePlatform() {
        addAacDecoder()
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val renderers = audioRenderers(decoders)
        val audio = format(MimeTypes.AUDIO_AAC)
        assertEquals(C.FORMAT_HANDLED, support(renderers[0], audio))

        decoders.compatibilityMode = true

        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE, support(renderers[0], audio))
        assertEquals(C.FORMAT_HANDLED, support(renderers[1], audio))
        decoders.compatibilityMode = false
        assertEquals(C.FORMAT_HANDLED, support(renderers[0], audio))
    }

    @Test fun compatibilityKeepsPlatformAudioWhenTheSoftwareLibraryIsUnavailable() {
        addAacDecoder()
        FfmpegCapabilities.available = false
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val renderers = audioRenderers(decoders)

        decoders.compatibilityMode = true

        assertEquals(C.FORMAT_HANDLED, support(renderers[0], format(MimeTypes.AUDIO_AAC)))
        assertEquals(C.FORMAT_UNSUPPORTED_TYPE, support(renderers[1], format(MimeTypes.AUDIO_AAC)))
    }

    @Test fun compatibilityDoesNotReplaceProtectedPlatformAudioWithAnUnsupportedSoftwareDecoder() {
        addAacDecoder()
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val renderers = audioRenderers(decoders)
        val encrypted = format(MimeTypes.AUDIO_AAC).buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()
        val platformSupport = support(renderers[0], encrypted)

        decoders.compatibilityMode = true

        assertEquals(platformSupport, support(renderers[0], encrypted))
        assertEquals(C.FORMAT_UNSUPPORTED_DRM, support(renderers[1], encrypted))
    }

    @Test fun compatibilityRejectsEncodedPassthroughAndOffloadButKeepsDecodedPcm() {
        var compatibility = false
        val output = object : ForwardingAudioSink(DefaultAudioSink.Builder(ApplicationProvider.getApplicationContext()).build()) {
            override fun supportsFormat(format: Format) = true
            override fun getFormatSupport(format: Format) = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            override fun getFormatOffloadSupport(format: Format) = AudioOffloadSupport.Builder().setIsFormatSupported(true).build()
        }
        val sink = PlaybackAudioSink(output) { compatibility }
        val encoded = format(MimeTypes.AUDIO_AC3)
        val decoded = format(MimeTypes.AUDIO_RAW).buildUpon().setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        assertTrue(sink.supportsFormat(encoded))
        assertTrue(sink.getFormatOffloadSupport(encoded).isFormatSupported)

        compatibility = true

        assertFalse(sink.supportsFormat(encoded))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(encoded))
        assertFalse(sink.getFormatOffloadSupport(encoded).isFormatSupported)
        assertTrue(sink.supportsFormat(decoded))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(decoded))
        compatibility = false
        assertTrue(sink.supportsFormat(encoded))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(encoded))
    }

    private fun audioRenderers(decoders: PlaybackDecoders) = decoders.createRenderers(Handler(Looper.getMainLooper()),
        object : VideoRendererEventListener {}, object : AudioRendererEventListener {},
        object : TextOutput { override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {} }, {})
        .filter { it.trackType == C.TRACK_TYPE_AUDIO }

    private fun support(renderer: Renderer, format: Format) = RendererCapabilities.getFormatSupport(renderer.capabilities.supportsFormat(format))
    private fun format(mime: String) = Format.Builder().setSampleMimeType(mime).setSampleRate(48000).setChannelCount(2).build()
    private fun addAacDecoder() {
        val capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 48000, 2)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("test.hardware.aac")
            .setIsHardwareAccelerated(true).setIsVendor(true).setCapabilities(capabilities).build())
    }

    @Implements(FfmpegLibrary::class, isInAndroidSdk = false)
    class FfmpegCapabilities {
        companion object {
            var available = true
            @JvmStatic @Implementation fun isAvailable() = available
            @JvmStatic @Implementation fun supportsFormat(mime: String) = available && mime in listOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_MPEG_L2)
            @JvmStatic @Resetter fun reset() { available = true }
        }
    }
}
