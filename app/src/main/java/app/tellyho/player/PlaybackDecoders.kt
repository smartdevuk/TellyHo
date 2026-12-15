package app.tellyho.player

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

@OptIn(UnstableApi::class)
internal class PlaybackDecoders(context: Context) : DefaultRenderersFactory(context) {
    @Volatile var compatibilityMode = false

    private val normalAdapter = DefaultMediaCodecAdapterFactory(context)
    private val compatibleAdapter = DefaultMediaCodecAdapterFactory(context).forceDisableAsynchronous()
    private val adapterFactory = MediaCodecAdapter.Factory { configuration ->
        val factory = if (compatibilityMode) compatibleAdapter else normalAdapter
        factory.createAdapter(configuration)
    }

    init {
        setEnableDecoderFallback(true)
        setMediaCodecSelector { mimeType, secure, tunnelling ->
            val selector = if (compatibilityMode) MediaCodecSelector.PREFER_SOFTWARE else MediaCodecSelector.DEFAULT
            selector.getDecoderInfos(mimeType, secure, tunnelling)
        }
    }

    // Renderers retain this factory, so a retry can switch adapters without replacing the player.
    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = adapterFactory

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
        val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
        return PlaybackAudioSink(sink) { compatibilityMode }
    }

    override fun buildAudioRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                                    enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
                                    eventListener: AudioRendererEventListener, out: ArrayList<Renderer>) {
        lateinit var software: FfmpegAudioRenderer
        val platform = object : MediaCodecAudioRenderer(context, adapterFactory, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, audioSink) {
            override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
                // Renderer order is fixed at player creation. Re-evaluate this preference when a retry prepares its tracks.
                if (compatibilityMode && MimeTypes.isAudio(format.sampleMimeType) &&
                    RendererCapabilities.getFormatSupport(software.supportsFormat(format)) == C.FORMAT_HANDLED) {
                    return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                }
                return super.supportsFormat(selector, format)
            }
        }
        software = FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
        out.add(platform)
        out.add(software)
    }
}

@OptIn(UnstableApi::class)
internal class PlaybackAudioSink(sink: AudioSink, private val compatibilityMode: () -> Boolean) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean =
        (!compatibilityMode() || format.sampleMimeType == MimeTypes.AUDIO_RAW) && super.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (compatibilityMode() && format.sampleMimeType != MimeTypes.AUDIO_RAW) AudioSink.SINK_FORMAT_UNSUPPORTED
        else super.getFormatSupport(format)

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        if (compatibilityMode()) AudioOffloadSupport.DEFAULT_UNSUPPORTED else super.getFormatOffloadSupport(format)
}
