package app.tellyho.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.ListenerSet
import androidx.media3.exoplayer.ExoPlaybackException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerOverlayTapTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var playback: Playback
    private var guideOpened = 0
    private val channel = Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview")

    @Before fun setUp() {
        playback = Playback(compose.activity, (compose.activity.application as TellyHoApplication).repository)
    }
    @After fun tearDown() { compose.runOnIdle { playback.release() } }
    private fun showPlayer(programme: Programme? = null, type: String = "live") {
        val state = PlaybackState(playing = Playing(channel.copy(type = type), programme), fullscreen = true, isPlaying = true, playWhenReady = true, duration = programme?.duration ?: 0)
        // Render the real controls without preparing media or contacting a provider.
        compose.setContent { TellyHoTheme { PlayerOverlay(playback, state, Modifier.fillMaxSize()) { guideOpened++ } } }
    }
    private fun tapVideo() {
        compose.onNodeWithContentDescription("Video player").performTouchInput { click(Offset(width * .2f, height * .3f)) }
        compose.mainClock.advanceTimeBy(400)
    }

    @Test fun firstTapKeepsCatchupControlsAndProgressVisibleThenSecondTapOpensTheGuide() {
        showPlayer(Programme("absent", "", "Earlier programme", 1_000, 3_601_000))

        tapVideo()

        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        compose.onNodeWithContentDescription("Subtitles").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, guideOpened) }

        tapVideo()

        compose.runOnIdle { assertEquals(1, guideOpened) }
    }
    @Test fun afterTheControlsFadeTheNextTapShowsControlsAgainInsteadOfOpeningTheGuide() {
        showPlayer()
        compose.mainClock.advanceTimeBy(2800)
        compose.onNodeWithContentDescription("Subtitles").assertDoesNotExist()
        tapVideo()
        compose.onNodeWithContentDescription("Subtitles").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, guideOpened) }

        compose.mainClock.advanceTimeBy(2800)
        compose.onNodeWithContentDescription("Subtitles").assertDoesNotExist()
        tapVideo()

        compose.onNodeWithContentDescription("Subtitles").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, guideOpened) }
        tapVideo()
        compose.runOnIdle { assertEquals(1, guideOpened) }
    }
    @Test fun aDoubleTapOpensTheGuideDirectlyFromFullscreenTv() {
        showPlayer()
        compose.mainClock.advanceTimeBy(2800)

        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(width * .2f, height * .3f)) }

        compose.runOnIdle { assertEquals(1, guideOpened) }
    }
    @Test fun filmTapsStillTogglePlaybackControlsWithoutOpeningTheTvGuide() {
        showPlayer(type = "movie")

        tapVideo()
        compose.onNodeWithContentDescription("Subtitles").assertDoesNotExist()
        tapVideo()
        compose.onNodeWithContentDescription("Subtitles").assertIsDisplayed()
        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(width * .2f, height * .3f)) }

        compose.runOnIdle { assertEquals(0, guideOpened) }
    }

    @Test fun playbackDetailsCanBeOpenedAndClosedAndNetworkErrorsOfferOnlyOrdinaryRetry() {
        val failed = mutableStateOf(PlaybackState(playing = Playing(channel), fullscreen = true,
            error = "The video decoder failed.", errorDetails = "ERROR_CODE_DECODING_FAILED · video/avc", canRetryCompatibility = true))
        compose.setContent { TellyHoTheme { PlayerOverlay(playback, failed.value, Modifier.fillMaxSize()) { guideOpened++ } } }
        compose.onNodeWithText("Try compatibility").assertIsDisplayed()

        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("Playback details").assertIsDisplayed()
        compose.onNodeWithText("ERROR_CODE_DECODING_FAILED · video/avc").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Playback details").assertDoesNotExist()

        compose.runOnIdle { failed.value = failed.value.copy(error = "The provider could not be reached.",
            errorDetails = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", canRetryCompatibility = false) }
        compose.onNodeWithText("Try compatibility").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Details").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, guideOpened) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun silentAudioExplainsUnsupportedFormatAndOffersDetailsWithoutAFatalError() {
        val audio = Tracks(listOf(Tracks.Group(TrackGroup(Format.Builder().setSampleMimeType("audio/mpeg-L2")
            .setLanguage("en").setChannelCount(2).setSampleRate(48000).build()), false,
            intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE), booleanArrayOf(false))))
        val state = PlaybackState(playing = Playing(channel), fullscreen = true, playWhenReady = true, tracks = audio)
        compose.setContent { TellyHoTheme { PlayerOverlay(playback, state, Modifier.fillMaxSize()) { guideOpened++ } } }

        compose.onNodeWithContentDescription("Audio tracks").performClick()

        compose.onNodeWithText("MP2 · 2 channels · Unsupported on this device", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("Try compatibility").assertIsDisplayed()
        compose.onNodeWithText("Playback details").performClick()
        compose.onNodeWithText("audio/mpeg-l2", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Unsupported · Not selected", substring = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, guideOpened) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun switchingOffAutomaticRecoveryKeepsManualCompatibilityAndSafeDetailsAvailable() {
        compose.runOnIdle {
            (compose.activity.application as TellyHoApplication).repository.preferences.edit()
                .putBoolean("autoCompatibility", false).apply()
            playback.player.setMediaItem(MediaItem.Builder().setMediaId(channel.id).setUri("file:///tablet-decoder-test.m3u8").build())
            ReflectionHelpers.setField(playback, "liveFallbackAllowed", true)
            ReflectionHelpers.getField<MutableStateFlow<PlaybackState>>(playback, "mutable").value =
                PlaybackState(playing = Playing(channel), fullscreen = true)
        }
        compose.setContent { TellyHoTheme {
            PlayerOverlay(playback, playback.state.collectAsState().value, Modifier.fillMaxSize()) { guideOpened++ }
        } }
        val error = ExoPlaybackException.createForRenderer(IllegalStateException("private-provider-details"),
            "VideoRenderer", 0, Format.Builder().setSampleMimeType("video/avc").build(), C.FORMAT_HANDLED,
            false, PlaybackException.ERROR_CODE_DECODING_FAILED)

        compose.runOnIdle {
            // Deliver at ExoPlayer's real application-listener boundary; the local item stays unprepared.
            ReflectionHelpers.getField<ListenerSet<Player.Listener>>(playback.player, "listeners")
                .sendEvent(Player.EVENT_PLAYER_ERROR) { it.onPlayerError(error) }
            assertEquals("file:///tablet-decoder-test.m3u8", playback.player.currentMediaItem?.localConfiguration?.uri.toString())
        }

        compose.onNodeWithText("This device could not decode the video.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Try compatibility").assertIsDisplayed()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("ERROR_CODE_DECODING_FAILED", substring = true).assertIsDisplayed()
        compose.onNodeWithText("video/avc", substring = true).assertIsDisplayed()
        compose.onNodeWithText("private-provider-details", substring = true).assertDoesNotExist()
    }

    @Test fun slowStartupExplainsTheCurrentStageWithoutCoveringPauseAndClearsOnReady() {
        val current = mutableStateOf(PlaybackState(playing = Playing(channel), fullscreen = true, buffering = true,
            playWhenReady = true, loadingStage = LoadingStage.Connecting))
        compose.setContent { TellyHoTheme {
            PlayerOverlay(playback, current.value, Modifier.fillMaxSize()) { guideOpened++ }
        } }
        compose.onNodeWithText("Connecting to provider").assertIsDisplayed()
        compose.runOnIdle { current.value = current.value.copy(loadingStage = LoadingStage.Buffering) }
        compose.mainClock.advanceTimeBy(10_500)

        val notice = compose.onNodeWithText("Buffering", substring = true).fetchSemanticsNode().boundsInRoot
        val pause = compose.onNodeWithContentDescription("Pause").fetchSemanticsNode().boundsInRoot
        assertTrue(notice.bottom < pause.top)
        compose.onNodeWithText("Taking longer than usual · Details").performClick()
        compose.onNodeWithText("Still waiting for playable media.", substring = true).assertIsDisplayed()
        compose.runOnIdle { current.value = current.value.copy(loadingStage = null, buffering = false, isPlaying = true) }
        compose.onNodeWithText("Playback details").assertDoesNotExist()
        compose.onNodeWithText("Buffering", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Taking longer than usual · Details").assertDoesNotExist()
    }

    @Test fun theGuidePreviewShowsVersionsWithoutOpeningErrorDetails() {
        val failed = PlaybackState(playing = Playing(channel), fullscreen = true, guide = true, error = "Couldn’t play",
            alternatives = listOf(channel.copy(id = "second", key = "2", name = "BBC One HD")))
        compose.setContent { TellyHoTheme { PlayerOverlay(playback, failed, Modifier.size(166.dp, 94.dp)) { guideOpened++ } } }

        compose.onNodeWithText("Versions").assertIsDisplayed().performClick()

        compose.onNodeWithText("BBC One HD").assertIsDisplayed()
        compose.onNodeWithText("Remember if playback works").assertIsDisplayed()
        compose.onNodeWithText("Playback details").assertDoesNotExist()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun aStalledAndThenEndedLiveStreamOffersVersionsWithoutAnAutomaticSwitch() {
        val first = channel.copy(id = "station1", sourceId = "test-live", name = "Sky Football UHD")
        val other = first.copy(id = "station2", key = "2", name = "UK | Sky Sports Football FHD")
        val store = (compose.activity.application as TellyHoApplication).repository.store
        try {
            compose.runOnIdle {
                store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('test-live','TV','xtream','test')")
                store.stage(listOf(first, other))
                store.commitCatalogue(first.sourceId)
                playback.player.setMediaItem(MediaItem.Builder().setMediaId(first.id).setUri("file:///local-test.ts").build())
                ReflectionHelpers.getField<MutableStateFlow<PlaybackState>>(playback, "mutable").value =
                    PlaybackState(playing = Playing(first), fullscreen = true, buffering = true)
            }
            compose.setContent { TellyHoTheme {
                PlayerOverlay(playback, playback.state.collectAsState().value, Modifier.fillMaxSize()) { guideOpened++ }
            } }

            compose.mainClock.advanceTimeBy(10_500)
            compose.waitUntil(10000) { compose.onAllNodesWithText("Try another version").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                assertEquals(first.id, playback.player.currentMediaItem?.mediaId)
                ReflectionHelpers.getField<ListenerSet<Player.Listener>>(playback.player, "listeners")
                    .sendEvent(Player.EVENT_PLAYBACK_STATE_CHANGED) { it.onPlaybackStateChanged(Player.STATE_ENDED) }
            }

            compose.waitUntil(10000) { compose.onAllNodesWithText("Try another version · 1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("The live stream ended.").assertIsDisplayed()
            compose.onNodeWithText("Try another version · 1").performClick()
            compose.onNodeWithText(other.name).assertIsDisplayed()
            compose.runOnIdle { assertEquals(first.id, playback.player.currentMediaItem?.mediaId) }
        } finally {
            compose.runOnIdle { store.deleteSource(first.sourceId) }
        }
    }

    @Test fun aFailedCompatibilityAttemptExplainsBothFailuresAndDoesNotOfferAnEndlessRetry() {
        val state = PlaybackState(playing = Playing(channel), fullscreen = true, compatibilityMode = true,
            error = "This device could not decode the video.", errorDetails = "ERROR_CODE_DECODING_FAILED",
            recoveryDetails = listOf("Standard playback · ERROR_CODE_DECODER_INIT_FAILED"))
        compose.setContent { TellyHoTheme { PlayerOverlay(playback, state, Modifier.fillMaxSize()) { guideOpened++ } } }
        compose.onNodeWithText("Compatibility mode was tried").assertIsDisplayed()
        compose.onNodeWithText("Try compatibility").assertDoesNotExist()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("Standard playback · ERROR_CODE_DECODER_INIT_FAILED").assertIsDisplayed()
        compose.onNodeWithText("ERROR_CODE_DECODING_FAILED").assertIsDisplayed()
    }
}
