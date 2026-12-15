package app.tellyho.player

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w844dp-h390dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppLandscapePlaybackUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @After fun clearLibrary() { compose.runOnIdle { compose.activity.playback.stop(); compose.activity.library.repository.store.deleteSource("fixture") } }

    @Test fun landscapeGuideWithoutPlaybackShowsSeveralCompleteRows() {
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 6 }

        compose.onNodeWithText("Programme 5").assertIsDisplayed()

        val grid = compose.onNodeWithContentDescription("TV guide grid").fetchSemanticsNode().boundsInRoot
        assertTrue("The guide should fill the landscape screen below its filters: $grid", grid.height >= 260)
        compose.runOnIdle { captureApp(compose.activity, "app-guide-landscape") }
    }

    @Test fun landscapeDayButtonsOpenTomorrowsListingsAndReturnToToday() {
        compose.runOnIdle {
            val channel = seedGuide(compose.activity).first()
            val library = compose.activity.library
            val tomorrow = Instant.ofEpochMilli(library.state.value.guideStart).atZone(ZoneId.systemDefault())
                .plusDays(1).toInstant().toEpochMilli()
            library.repository.store.stageGuide(listOf(Programme(channel.sourceId, channel.epg, "Tomorrow on Channel 1", tomorrow, tomorrow + 3_600_000)), "tomorrow")
            library.repository.store.commitGuide(channel.sourceId, "tomorrow", 3)
        }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 6 }

        compose.onNodeWithContentDescription("Next guide day").assertIsDisplayed().performClick()

        compose.waitUntil(10000) { compose.activity.library.state.value.programmes.values.flatten().any { it.title == "Tomorrow on Channel 1" } }
        compose.onNodeWithText("Tomorrow on Channel 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous guide day").performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.programmes.values.flatten().any { it.title == "Programme 1" } }
        compose.onNodeWithText("Programme 1").assertIsDisplayed()
    }

    @Test fun landscapePinnedGuideKeepsThreeCompleteRowsAndVideoVisible() {
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 6 }
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }

        compose.onNodeWithText("Programme 3").assertIsDisplayed()

        val grid = compose.onNodeWithContentDescription("TV guide grid").fetchSemanticsNode().boundsInRoot
        val programme = compose.onNodeWithText("Programme 3").fetchSemanticsNode().boundsInRoot
        val preview = compose.onNodeWithContentDescription("Video player").fetchSemanticsNode().boundsInRoot
        assertTrue("The third row should fit fully: $programme in $grid", programme.bottom <= grid.bottom)
        assertTrue(preview.left < 20 && preview.top < 40)
        assertTrue(preview.height in 90f..120f)
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.onNodeWithText("Full screen").assertIsDisplayed()
        val expand = compose.onNodeWithText("Full screen").fetchSemanticsNode().boundsInRoot
        assertTrue("The full-screen button should be on the right", expand.left > 650)
        compose.runOnIdle { captureApp(compose.activity, "app-playing-guide-landscape") }
    }
}
