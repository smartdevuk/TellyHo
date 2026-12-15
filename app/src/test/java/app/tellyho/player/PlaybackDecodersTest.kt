package app.tellyho.player

import android.app.Application
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PlaybackDecodersTest {
    @Test fun compatibilityCanChangeCodecPriorityAfterTheSelectorWasPassedToThePlayer() {
        val mime = MimeTypes.AUDIO_AAC
        val capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(mime, 48000, 2)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("test.hardware.aac")
            .setIsHardwareAccelerated(true).setIsVendor(true).setCapabilities(capabilities).build())
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("test.software.aac")
            .setIsSoftwareOnly(true).setCapabilities(capabilities).build())
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val selector = ReflectionHelpers.getField<MediaCodecSelector>(decoders, "mediaCodecSelector")
        fun names() = selector.getDecoderInfos(mime, false, false).map { it.name }

        assertEquals(listOf("test.hardware.aac", "test.software.aac"), names())
        decoders.compatibilityMode = true
        assertEquals(listOf("test.software.aac", "test.hardware.aac"), names())
        decoders.compatibilityMode = false
        assertEquals(listOf("test.hardware.aac", "test.software.aac"), names())
    }

    @Test fun anExistingAdapterFactoryUsesSynchronousCodecsForTheCompatibilityRetry() {
        val decoders = PlaybackDecoders(ApplicationProvider.getApplicationContext())
        val factory = ReflectionHelpers.callInstanceMethod<MediaCodecAdapter.Factory>(decoders, "getCodecAdapterFactory")
        val mime = MimeTypes.AUDIO_AAC
        val codec = MediaCodecInfo.newInstance("c2.android.aac.decoder", mime, mime, null, false, true, false, false, false)
        val format = Format.Builder().setSampleMimeType(mime).setChannelCount(2).setSampleRate(48000).build()
        val configuration = MediaCodecAdapter.Configuration.createForAudioDecoding(
            codec, MediaFormat.createAudioFormat(mime, 48000, 2), format, null, null
        )
        fun adapterName(): String {
            val adapter = factory.createAdapter(configuration)
            return try { adapter.javaClass.simpleName } finally { adapter.release() }
        }

        assertEquals("AsynchronousMediaCodecAdapter", adapterName())
        decoders.compatibilityMode = true
        assertEquals("SynchronousMediaCodecAdapter", adapterName())
        decoders.compatibilityMode = false
        assertEquals("AsynchronousMediaCodecAdapter", adapterName())
    }
}
