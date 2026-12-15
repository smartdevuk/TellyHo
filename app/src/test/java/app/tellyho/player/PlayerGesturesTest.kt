package app.tellyho.player

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerGesturesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun holdingTheVideoStartsTemporarySpeedAndReleasingDoesNotTriggerASingleTap() {
        var held by mutableStateOf(false)
        var taps = 0
        var doubles = 0
        compose.setContent { TellyHoTheme {
            Box(Modifier.fillMaxSize().testTag("video").videoPlayerGestures("video", { taps++ }, { doubles++ }, { held = true }, { held = false })) {
                if (held) Text("2× speed")
            }
        } }
        compose.onNodeWithTag("video").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(650)

        compose.onNodeWithText("2× speed").assertIsDisplayed()

        compose.onNodeWithTag("video").performTouchInput { up() }
        compose.mainClock.advanceTimeBy(400)

        compose.onNodeWithText("2× speed").assertDoesNotExist()
        assertEquals(0, taps)
        assertEquals(0, doubles)
    }
    @Test fun aCancelledTouchRestoresNormalSpeed() {
        var held by mutableStateOf(false)
        compose.setContent { TellyHoTheme {
            Box(Modifier.fillMaxSize().testTag("video").videoPlayerGestures("video", {}, {}, { held = true }, { held = false }))
        } }
        compose.onNodeWithTag("video").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(650)
        compose.runOnIdle { assertTrue(held) }

        compose.onNodeWithTag("video").performTouchInput { cancel() }

        compose.runOnIdle { assertFalse(held) }
    }
    @Test fun removingTheVideoWhileAHoldIsActiveReleasesTemporarySpeed() {
        var shown by mutableStateOf(true)
        var held by mutableStateOf(false)
        compose.setContent { TellyHoTheme {
            if (shown) Box(Modifier.fillMaxSize().testTag("video").videoPlayerGestures("video", {}, {}, { held = true }, { held = false }))
        } }
        compose.onNodeWithTag("video").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(650)
        compose.runOnIdle { assertTrue(held); shown = false }

        compose.waitForIdle()

        compose.runOnIdle { assertFalse(held) }
    }
    @Test fun ordinaryTapsAndDoubleTapsKeepTheirExistingActionsWithoutStartingDoubleSpeed() {
        var taps = 0
        var doubles = 0
        var holds = 0
        compose.setContent { TellyHoTheme {
            Box(Modifier.fillMaxSize().testTag("video").videoPlayerGestures("video", { taps++ }, { doubles++ }, { holds++ }, {}))
        } }
        compose.onNodeWithTag("video").performTouchInput { click() }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle { assertEquals(1, taps); assertEquals(0, doubles) }

        compose.onNodeWithTag("video").performTouchInput { doubleClick() }
        compose.mainClock.advanceTimeBy(650)

        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, doubles); assertEquals(0, holds) }
    }
}
