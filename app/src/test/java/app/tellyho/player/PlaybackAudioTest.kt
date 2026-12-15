package app.tellyho.player

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaybackAudioTest {
    private fun group(format: Format, support: Int = C.FORMAT_HANDLED, selected: Boolean = false) =
        Tracks.Group(TrackGroup(format), false, intArrayOf(support), booleanArrayOf(selected))

    @Test fun unsupportedAudioListsItsFormatAndExplainsTheSilentVideoWithoutIncludingVideoTracks() {
        val audio = group(Format.Builder().setSampleMimeType("audio/ac3").setLanguage("en")
            .setChannelCount(2).setSampleRate(48000).build(), C.FORMAT_UNSUPPORTED_TYPE)
        val video = group(Format.Builder().setSampleMimeType("video/avc").build(), selected = true)
        val tracks = Tracks(listOf(video, audio))

        val result = audioTracks(tracks)

        assertEquals(1, result.size)
        assertSame(audio, result.single().group)
        assertEquals(0, result.single().index)
        assertTrue(result.single().label.contains("Dolby Digital (AC-3)"))
        assertTrue(result.single().label.contains("2 channels"))
        assertFalse(result.single().supported)
        assertFalse(result.single().selected)
        assertTrue(audioTrackNotice(tracks).contains("cannot play"))
        assertEquals("Audio 1 · audio/ac3 · 2 channels · 48000 Hz · Unsupported · Not selected", audioTrackSummary(tracks))
    }

    @Test fun selectedSupportedAlternativeClearsTheUnsupportedWarningAndRetainsTrackIndices() {
        val format = Format.Builder().setSampleMimeType("audio/mp4a-latm").setChannelCount(2).build()
        val audio = Tracks.Group(TrackGroup(format, format.buildUpon().setAverageBitrate(128000).build()),
            true, intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_HANDLED), booleanArrayOf(false, true))
        val tracks = Tracks(listOf(audio))

        val result = audioTracks(tracks)

        assertEquals(listOf(0, 1), result.map { it.index })
        assertEquals(listOf(false, true), result.map { it.supported })
        assertEquals(listOf(false, true), result.map { it.selected })
        assertTrue(result.last().label.contains("AAC"))
        assertEquals("", audioTrackNotice(tracks))
        assertTrue(audioTrackSummary(tracks).endsWith("Supported · Selected"))
    }

    @Test fun unavailableUnselectedAndAbsentAudioHaveDifferentExplanations() {
        val pending = Tracks.EMPTY
        val videoOnly = Tracks(listOf(group(Format.Builder().setSampleMimeType("video/avc").build())))
        val unselected = Tracks(listOf(group(Format.Builder().setSampleMimeType("audio/mpeg-L2").build())))

        assertEquals("Audio tracks have not loaded yet.", audioTrackNotice(pending))
        assertEquals("Audio tracks · Not loaded", audioTrackSummary(pending))
        assertEquals("This stream has no audio tracks.", audioTrackNotice(videoOnly))
        assertEquals("Audio tracks · None", audioTrackSummary(videoOnly))
        assertTrue(audioTrackNotice(unselected).contains("Choose Automatic"))
        assertEquals("MP2", audioTracks(unselected).single().label)
    }

    @Test fun aSelectedTrackIsNotReportedAsSilentEvenWhenItExceedsAdvertisedCapabilities() {
        val tracks = Tracks(listOf(group(Format.Builder().setSampleMimeType("audio/eac3").setChannelCount(6).build(),
            C.FORMAT_EXCEEDS_CAPABILITIES, selected = true)))

        assertEquals("", audioTrackNotice(tracks))
        assertTrue(audioTracks(tracks).single().selected)
    }

    @Test fun shareableAudioDetailsNeverCopyProviderMetadataOrUnknownMimeValues() {
        val privateUrl = "https://provider.example/private-user/private-password"
        val format = Format.Builder().setSampleMimeType("audio/private-user-password").setId(privateUrl)
            .setLabel(privateUrl).setCodecs(privateUrl).setLanguage(privateUrl).setChannelCount(2).build()
        val tracks = Tracks(listOf(group(format, C.FORMAT_UNSUPPORTED_TYPE)))

        val summary = audioTrackSummary(tracks)
        val label = audioTracks(tracks).single().label

        assertEquals("Audio 1 · Unknown format · 2 channels · Unsupported · Not selected", summary)
        assertEquals("Unknown audio format · 2 channels", label)
        assertFalse((summary + label).contains("private-"))
    }
}
