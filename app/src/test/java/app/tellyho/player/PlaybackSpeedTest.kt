package app.tellyho.player

import androidx.media3.common.PlaybackParameters
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackSpeedTest {
    private val movie = Channel(id = "offline-film", sourceId = "absent", key = "0", type = "movie", name = "Offline film")
    private fun start(playback: Playback, item: Channel = movie, programme: Programme? = null) {
        // The absent provider and unprepared player never open an IPTV stream.
        playback.play(item, programme)
        playback.player.playWhenReady = true
    }

    @Test fun holdingFilmsEpisodesAndCatchupUsesDoubleSpeedWithoutChangingAudioPitch() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val playback = controller.get().playback
            val live = movie.copy(type = "live")
            val show = Programme("absent", "", "Earlier show", 1_000, 3_601_000)
            listOf(movie to null, movie.copy(type = "episode") to null, live to show).forEach { (item, programme) ->
                start(playback, item, programme)

                assertTrue(playback.beginDoubleSpeed())
                assertEquals(2f, playback.player.playbackParameters.speed)
                assertEquals(1f, playback.player.playbackParameters.pitch)
                assertTrue(playback.state.value.holdingDoubleSpeed)
                assertTrue(playback.player.playWhenReady)

                playback.endDoubleSpeed()

                assertEquals(1f, playback.player.playbackParameters.speed)
                assertFalse(playback.state.value.holdingDoubleSpeed)
            }
        }
    }
    @Test fun repeatedHoldEventsStillRestoreTheOriginalSpeed() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val playback = controller.get().playback
            start(playback)
            playback.player.playbackParameters = PlaybackParameters(1.25f)
            assertTrue(playback.beginDoubleSpeed())
            assertFalse(playback.beginDoubleSpeed())

            playback.endDoubleSpeed(); playback.endDoubleSpeed()

            assertEquals(1.25f, playback.player.playbackParameters.speed)
            assertFalse(playback.state.value.holdingDoubleSpeed)
        }
    }
    @Test fun liveTvAndPausedVideoCannotStartTheSpeedGesture() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val playback = controller.get().playback
            start(playback, movie.copy(type = "live"))
            assertFalse(playback.beginDoubleSpeed())
            start(playback)
            playback.player.pause()
            assertFalse(playback.beginDoubleSpeed())
            assertFalse(playback.player.playWhenReady)
            assertEquals(1f, playback.player.playbackParameters.speed)
        }
    }
    @Test fun pausingABufferingVideoActuallyPausesAndEndsItsTemporarySpeed() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val playback = controller.get().playback
            start(playback)
            assertFalse(playback.player.isPlaying)
            assertTrue(playback.beginDoubleSpeed())

            playback.togglePlay()

            assertFalse(playback.player.playWhenReady)
            assertEquals(1f, playback.player.playbackParameters.speed)
            assertFalse(playback.state.value.holdingDoubleSpeed)
        }
    }
    @Test fun switchingVideosOrHidingTheAppCannotLeaveTheNextVideoAtDoubleSpeed() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val playback = controller.get().playback
            start(playback); assertTrue(playback.beginDoubleSpeed())

            start(playback, movie.copy(id = "next-film"))

            assertEquals(1f, playback.player.playbackParameters.speed)
            assertFalse(playback.state.value.holdingDoubleSpeed)
            assertTrue(playback.beginDoubleSpeed())

            controller.pause().stop()

            assertNull(playback.state.value.playing)
            assertEquals(1f, playback.player.playbackParameters.speed)
            assertFalse(playback.beginDoubleSpeed())
        }
    }
    @Test fun enteringTheFloatingWindowRestoresNormalSpeedWithoutPausingPlayback() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            start(activity.playback)
            assertTrue(activity.playback.beginDoubleSpeed())

            controller.pause()

            assertEquals(1f, activity.playback.player.playbackParameters.speed)
            assertTrue(activity.playback.player.playWhenReady)
            assertFalse(activity.playback.state.value.holdingDoubleSpeed)
        }
    }
}
