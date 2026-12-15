package app.tellyho.player

import android.app.PictureInPictureParams
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackLifecycleTest {
    private val preview = Channel(id = "offline", sourceId = "absent", key = "0", name = "Local lifecycle preview")

    private fun attachPreview(activity: MainActivity) {
        activity.playback.play(preview)
        // Leave a local media item unprepared; no provider or stream is opened.
        activity.playback.player.setMediaItem(MediaItem.fromUri("file:///local-lifecycle-preview.ts"))
        activity.playback.player.playWhenReady = true
    }

    @Test fun closingTheFloatingWindowStopsAndClearsPlaybackEvenIfAndroidStillReportsPip() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            activity.enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            assertTrue(activity.isInPictureInPictureMode)
            assertFalse(activity.isFinishing)

            controller.pause().stop()

            assertTrue(activity.isInPictureInPictureMode)
            assertNull(activity.playback.state.value.playing)
            assertEquals(0, activity.playback.player.mediaItemCount)
            assertFalse(activity.playback.player.playWhenReady)
            assertFalse(activity.playback.state.value.canEnterPictureInPicture)
        }
    }

    @Test fun hidingTheAppWithoutPipStopsPlaybackAndDelayedActionsCannotRestartIt() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            Handler(Looper.getMainLooper()).postDelayed({ activity.playback.play(preview.copy(id = "queued-next")) }, 1000)

            controller.pause().stop()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            activity.playback.retry()
            activity.playback.togglePlay()

            assertNull(activity.playback.state.value.playing)
            assertEquals(0, activity.playback.player.mediaItemCount)
            assertFalse(activity.playback.player.playWhenReady)
        }
    }

    @Test fun aVisibleFloatingWindowKeepsItsPlayerWhenTheActivityPausesAndResumes() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            activity.enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            val player = activity.playback.player

            controller.pause()

            assertSame(player, activity.playback.player)
            assertEquals(1, player.mediaItemCount)
            assertTrue(player.playWhenReady)
            assertEquals("offline", activity.playback.state.value.playing?.item?.id)

            controller.resume()

            assertEquals(1, player.mediaItemCount)
            assertTrue(player.playWhenReady)
        }
    }

    @Test fun returningToTheAppAllowsFreshPlaybackWithoutAutomaticallyRestartingTheClosedVideo() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            controller.pause().stop()

            controller.start().resume()

            assertNull(activity.playback.state.value.playing)

            activity.playback.play(preview.copy(id = "chosen-channel"))

            assertEquals("chosen-channel", activity.playback.state.value.playing?.item?.id)
        }
    }

    @Test fun floatingWindowActionsPauseAndResumeTheSamePlayerWithoutReopeningTheApp() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            activity.enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            controller.pause()
            val player = activity.playback.player
            val pause = pictureInPictureActions(activity, activity.playback.state.value.copy(error = "")).single()

            pause.actionIntent.send()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(player.playWhenReady)
            assertSame(player, activity.playback.player)
            assertTrue(activity.isInPictureInPictureMode)
            val play = pictureInPictureActions(activity, activity.playback.state.value.copy(error = "")).single()
            assertEquals("Play", play.title)
            play.actionIntent.send()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(player.playWhenReady)
            assertSame(player, activity.playback.player)
            assertEquals("offline", activity.playback.state.value.playing?.item?.id)
            assertTrue(activity.isInPictureInPictureMode)
        }
    }

    @Test fun floatingControlMessagesCannotRestartPlaybackAfterTheWindowHasClosed() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            attachPreview(activity)
            activity.enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            controller.pause().stop()

            activity.sendBroadcast(Intent(PictureInPictureControls.Action).setPackage(activity.packageName).putExtra(PictureInPictureControls.Playing, true))
            shadowOf(Looper.getMainLooper()).idle()

            assertNull(activity.playback.state.value.playing)
            assertFalse(activity.playback.player.playWhenReady)
            assertEquals(0, activity.playback.player.mediaItemCount)
        }
    }
}
