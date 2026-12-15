package app.tellyho.player

import android.app.Application
import android.graphics.Rect
import android.util.Rational
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PictureInPictureTest {
    private val playing = Playing(Channel(id = "tv", sourceId = "local", key = "1", name = "Channel"))

    @Test fun homeAutomaticallyEntersPictureInPictureForPlayingOrRebufferingVideo() {
        val state = PlaybackState(playing = playing, isPlaying = true, playWhenReady = true)

        val params = buildPictureInPictureParams(state, IntRect(10, 20, 330, 200))
        val rebuffering = buildPictureInPictureParams(state.copy(isPlaying = false, buffering = true), IntRect.Zero)

        assertTrue(params.isAutoEnterEnabled)
        assertTrue(rebuffering.isAutoEnterEnabled)
        assertEquals(Rational(16, 9), params.aspectRatio)
        assertEquals(Rect(10, 20, 330, 200), params.sourceRectHint)
    }

    @Test fun homeDoesNotCreateAFloatingWindowForPausedFinishedFailedOrAbsentPlayback() {
        val active = PlaybackState(playing = playing, isPlaying = true, playWhenReady = true)
        val states = listOf(PlaybackState(), active.copy(playWhenReady = false), active.copy(isPlaying = false), active.copy(error = "Unavailable"))

        val params = states.map { buildPictureInPictureParams(it, IntRect.Zero) }

        params.forEach { assertFalse(it.isAutoEnterEnabled) }
    }

    @Test @Config(sdk = [28]) fun olderPhonesCanBuildPictureInPictureWithoutNewerPlatformCalls() {
        val state = PlaybackState(playing = playing, isPlaying = true, playWhenReady = true)

        val params = buildPictureInPictureParams(state, IntRect(0, 0, 320, 180))

        assertNotNull(params)
        assertTrue(state.canEnterPictureInPicture)
    }

    @Test @Config(sdk = [28, 34]) fun floatingControlsOfferPauseWhilePlayingOrBufferingAndPlayWhilePaused() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val active = PlaybackState(playing = playing, isPlaying = true, playWhenReady = true)
        val states = listOf(active, active.copy(isPlaying = false, buffering = true), active.copy(isPlaying = false, playWhenReady = false))

        val actions = states.map { pictureInPictureActions(context, it).single() }

        assertEquals(listOf("Pause", "Pause", "Play"), actions.map { it.title.toString() })
        actions.forEachIndexed { index, action ->
            assertTrue(action.isEnabled)
            assertTrue(shadowOf(action.actionIntent).isImmutable)
            val intent = shadowOf(action.actionIntent).savedIntent
            assertEquals(context.packageName, intent.`package`)
            assertEquals(index == 2, intent.getBooleanExtra(PictureInPictureControls.Playing, false))
        }
        assertEquals(1, buildPictureInPictureParams(active, IntRect.Zero, listOf(actions[0])).actions.size)
    }

    @Test fun unavailableOrStoppedPlaybackDoesNotOfferAStaleFloatingPlayButton() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(pictureInPictureActions(context, PlaybackState()).isEmpty())
        assertTrue(pictureInPictureActions(context, PlaybackState(playing = playing, error = "Unavailable")).isEmpty())
    }
}
