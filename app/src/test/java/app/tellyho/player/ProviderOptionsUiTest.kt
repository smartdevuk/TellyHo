package app.tellyho.player

import android.app.Application
import androidx.activity.ComponentActivity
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
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProviderOptionsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val provider = Source("tv", "Family TV", "xtream")
    private val connection = Connection("https://provider.example", "username", "private-password", "https://provider.example/guide.xml")

    @Test fun automaticIsTheDefaultAndACustomUserAgentCanBeAddedOrCleared() {
        var saved: Connection? = null
        compose.setContent { TellyHoTheme { SourceDialog(provider, connection, {}, { _, _, _, value, _ -> saved = value }) } }
        compose.onNodeWithText("User agent · optional").assertDoesNotExist()

        compose.onNodeWithText("Advanced connection settings").performScrollTo().performClick()
        compose.onNodeWithText("User agent · optional").performScrollTo().performTextInput("FamilyPlayer/1.0 (Android)")
        compose.onNodeWithText("Save & refresh").performScrollTo().performClick()

        assertEquals("FamilyPlayer/1.0 (Android)", saved?.userAgent)
        assertEquals(connection.password, saved?.password)
        assertEquals(connection.epg, saved?.epg)

        compose.onNodeWithText("User agent · optional").performScrollTo().performTextClearance()
        compose.onNodeWithText("Save & refresh").performScrollTo().performClick()

        assertEquals("", saved?.userAgent)
        assertEquals(connection.username, saved?.username)
    }

    @Test fun editingOtherProviderDetailsKeepsTheExistingCustomUserAgent() {
        val existing = Connection(connection.address, connection.username, connection.password, connection.epg, "FamilyPlayer/2.0")
        var savedName = ""
        var saved: Connection? = null
        compose.setContent { TellyHoTheme { SourceDialog(provider, existing, {}, { _, name, _, value, _ -> savedName = name; saved = value }) } }
        compose.onNodeWithText("User agent · optional").performScrollTo().assertTextContains(existing.userAgent)

        compose.onNodeWithText("Advanced connection settings").performScrollTo().performClick()
        compose.onNodeWithText("Provider name").performScrollTo().performTextReplacement("Holiday TV")
        compose.onNodeWithText("Save & refresh").performScrollTo().performClick()

        assertEquals("Holiday TV", savedName)
        assertEquals(existing.userAgent, saved?.userAgent)
        assertEquals(existing.password, saved?.password)
    }

    @Test fun anOverlongHeaderShowsAnErrorAndCannotBeSaved() {
        var saves = 0
        compose.setContent { TellyHoTheme { SourceDialog(provider, connection, {}, { _, _, _, _, _ -> saves++ }) } }
        compose.onNodeWithText("Advanced connection settings").performScrollTo().performClick()
        compose.onNodeWithText("User agent · optional").performScrollTo().performTextInput("x".repeat(257))

        compose.onNodeWithText("Use up to 256 letters, numbers and punctuation on one line.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save & refresh").performScrollTo().assertIsNotEnabled()
        assertEquals(0, saves)

        compose.onNodeWithText("User agent · optional").performScrollTo().performTextReplacement("FamilyPlayer/1.0")
        compose.onNodeWithText("Save & refresh").performScrollTo().assertIsEnabled()
    }
}
