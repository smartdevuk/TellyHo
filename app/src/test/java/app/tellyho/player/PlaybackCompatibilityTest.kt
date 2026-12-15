package app.tellyho.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.ListenerSet
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = TellyHoApplication::class)
class PlaybackCompatibilityTest {
    private lateinit var playback: Playback
    private val channel = Channel(id = "local-archive", sourceId = "absent", key = "0", name = "Local archive")

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        playback = Playback(context, (context as TellyHoApplication).repository)
    }
    @After fun tearDown() { playback.release() }

    private fun failedArchive(): Playing {
        val programme = Programme("absent", "", "Earlier show", 1_000, 3_601_000)
        val playing = Playing(channel, programme, archiveOffset = 60_000)
        // A local, unprepared item exercises retry without opening a provider connection.
        playback.player.setMediaItem(MediaItem.Builder().setMediaId(channel.id).setUri("file:///missing-tablet-test.ts").build())
        playback.player.seekTo(90_000)
        ReflectionHelpers.getField<MutableStateFlow<PlaybackState>>(playback, "mutable").value = PlaybackState(
            playing = playing, fullscreen = true, guide = true, position = 150_000, duration = 3_600_000,
            error = "The video decoder failed.", errorDetails = "ERROR_CODE_DECODING_FAILED", canRetryCompatibility = true
        )
        return playing
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun failPlayback(code: Int) {
        val failure = PlaybackException("private-provider-details", null, code)
        ReflectionHelpers.getField<ListenerSet<Player.Listener>>(playback.player, "listeners")
            .sendEvent(Player.EVENT_PLAYER_ERROR) { it.onPlayerError(failure) }
    }

    @Test fun decoderFailureAutomaticallyRetriesTheSameArchiveOnceWithoutLosingPauseOrPosition() {
        val playing = failedArchive()
        val current = ReflectionHelpers.getField<MutableStateFlow<PlaybackState>>(playback, "mutable")
        current.value = current.value.copy(error = "", errorDetails = "", canRetryCompatibility = false)
        failPlayback(PlaybackException.ERROR_CODE_DECODING_FAILED)

        assertEquals(LoadingStage.Compatibility, playback.state.value.loadingStage)
        assertFalse(playback.state.value.canRetryCompatibility)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(playback.state.value.compatibilityMode)
        assertFalse(playback.player.playWhenReady)
        assertTrue(playback.state.value.guide)
        assertEquals(playing, playback.state.value.playing)
        assertEquals(90_000L, playback.player.currentPosition)
        failPlayback(PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        assertTrue(playback.state.value.error.isNotBlank())
        assertFalse(playback.state.value.canRetryCompatibility)
        assertFalse(playback.state.value.buffering)
        assertTrue(playback.state.value.recoveryDetails.single().contains("ERROR_CODE_DECODING_FAILED"))
        assertTrue(playback.state.value.errorDetails.contains("ERROR_CODE_AUDIO_TRACK_WRITE_FAILED"))
        assertFalse(playback.state.value.recoveryDetails.single().contains("private-provider"))
    }

    @Test fun hidingDuringAutomaticRecoveryDiscardsTheQueuedAttempt() {
        failedArchive()
        failPlayback(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        assertEquals(LoadingStage.Compatibility, playback.state.value.loadingStage)

        playback.onHidden()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNull(playback.state.value.playing)
        assertFalse(playback.state.value.compatibilityMode)
        assertEquals(0, playback.player.mediaItemCount)
    }

    @Test fun aConnectionFailureDoesNotSwitchDecoders() {
        failedArchive()
        failPlayback(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertFalse(playback.state.value.compatibilityMode)
        assertFalse(playback.state.value.buffering)
        assertTrue(playback.state.value.error.contains("too long"))
        assertTrue(playback.state.value.recoveryDetails.isEmpty())
    }

    @Test fun compatibilityRetryKeepsTheCurrentPlayerArchivePositionAndGuideAndRunsOnlyOnce() {
        val playing = failedArchive()
        val player = playback.player
        val transitions = mutableListOf<Int>()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { transitions.add(playbackState) }
        })

        playback.retryCompatibility()

        assertSame(player, playback.player)
        assertEquals(1, player.mediaItemCount)
        assertEquals("local-archive", player.currentMediaItem?.mediaId)
        assertEquals(90_000, player.currentPosition)
        assertEquals(playing, playback.state.value.playing)
        assertTrue(playback.state.value.fullscreen)
        assertTrue(playback.state.value.guide)
        assertTrue(playback.state.value.error.isEmpty())
        assertFalse(playback.state.value.canRetryCompatibility)
        val afterFirstRetry = transitions.toList()

        playback.retryCompatibility()

        assertEquals(afterFirstRetry, transitions)
    }

    @Test fun hidingTheAppPreventsAQueuedCompatibilityRetryFromRestartingTheVideo() {
        failedArchive()
        playback.onHidden()

        playback.retryCompatibility()

        assertNull(playback.state.value.playing)
        assertEquals(0, playback.player.mediaItemCount)
        assertFalse(playback.player.playWhenReady)
    }

    @Test fun silentVideoCanRetryCompatibilityWithoutAFatalPlayerError() {
        val playing = failedArchive()
        val mutable = ReflectionHelpers.getField<MutableStateFlow<PlaybackState>>(playback, "mutable")
        mutable.value = mutable.value.copy(error = "", errorDetails = "", canRetryCompatibility = false)

        playback.retryCompatibility()

        assertTrue(playback.state.value.compatibilityMode)
        assertEquals(playing, playback.state.value.playing)
        assertEquals(90_000, playback.player.currentPosition)
        assertTrue(playback.state.value.guide)
        assertFalse(playback.player.playWhenReady)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun trackDiscoveryReachesTheAudioMenuAndIsClearedWhenChoosingAnotherChannel() {
        failedArchive()
        val audio = Tracks(listOf(Tracks.Group(TrackGroup(Format.Builder().setSampleMimeType("audio/mpeg-L2").setChannelCount(2).build()),
            false, intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE), booleanArrayOf(false))))

        ReflectionHelpers.getField<ListenerSet<Player.Listener>>(playback.player, "listeners")
            .sendEvent(Player.EVENT_TRACKS_CHANGED) { it.onTracksChanged(audio) }

        assertSame(audio, playback.state.value.tracks)
        playback.play(channel.copy(id = "different-channel"))
        assertTrue(playback.state.value.tracks.isEmpty)
    }

    @Test fun choosingAnotherChannelRestoresNormalDecodersAndClearsTheOldDiagnostic() {
        failedArchive()
        playback.retryCompatibility()
        val decoders = ReflectionHelpers.getField<PlaybackDecoders>(playback, "decoders")
        assertTrue(decoders.compatibilityMode)

        playback.play(channel.copy(id = "next-channel"))

        assertFalse(decoders.compatibilityMode)
        assertEquals("next-channel", playback.state.value.playing?.item?.id)
        assertTrue(playback.state.value.errorDetails.isEmpty())
        assertFalse(playback.state.value.canRetryCompatibility)
    }
}
