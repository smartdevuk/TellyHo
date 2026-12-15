package app.tellyho.player

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppLaunchTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun installedAppLaunchesIntoHomeAndOpensTheLocalProviderForm() {
        compose.waitUntil(timeoutMillis = 10000) { compose.onAllNodesWithText("Add a provider").fetchSemanticsNodes().isNotEmpty() }

        compose.runOnIdle { captureApp(compose.activity, "telly-ho-first-run") }
        compose.onNodeWithText("Add a provider").performClick()

        compose.onNodeWithText("Bring your TV with you.").assertIsDisplayed()
        compose.onNodeWithText("Connect & import").assertIsDisplayed()
        compose.onNodeWithText("Provider password").assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertDoesNotExist()
        compose.onNodeWithText("Connect Plex").performScrollTo().performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("Continue with Plex").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use a code").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close Plex setup").performClick()
    }
}
