package app.tellyho.player

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvRecentChannelsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val news = Channel(id = "news", key = "1", name = "News", epg = "news.tv", sourceId = "family")
    private val arts = news.copy(id = "arts", key = "2", name = "Arts", epg = "arts.tv")
    private val sports = news.copy(id = "sport", key = "3", name = "Sport", epg = "sport.tv")

    @OptIn(ExperimentalTestApi::class)
    @Test fun remoteStartsOnPreviousChannelAndPlaysOnlyAfterSelect() {
        val channels = listOf(news, arts, sports, arts, news.copy(id = "gone", available = false, name = "Gone"))
        val now = System.currentTimeMillis()
        val programme = Programme("family", arts.epg, "Evening concert", now - 60_000, now + 3_600_000)
        val chosen = mutableListOf<String>()
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                var open by remember { mutableStateOf(false) }
                if (open) FireTvRecentChannels(channels, news.id, { chosen.add(it.id) }, { open = false },
                    programmes = mapOf("family:arts.tv" to listOf(programme)))
                else Button(onClick = { open = true }) { Text("Open recent channels") }
            }
        }

        compose.onNodeWithText("Open recent channels").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Open recent channels").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Evening concert").assertIsDisplayed()
        compose.onNodeWithContentDescription("Watch Gone").assertDoesNotExist()
        compose.onNodeWithContentDescription("Watch Arts").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithContentDescription("Watch Sport").assertIsFocused()
        assertTrue(chosen.isEmpty())
        compose.onNodeWithContentDescription("Watch Sport").performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(listOf(sports.id), chosen)
    }

    @Test fun backDismissesTheRailWithoutTuningAChannelEvenWhenHistoryIsEmpty() {
        var selections = 0
        var dismissals = 0
        compose.setContent {
            TellyHoTheme { FireTvRecentChannels(emptyList(), null, { selections++ }, { dismissals++ }) }
        }
        compose.onNodeWithText("Watch a live channel to find it here.").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, dismissals)
        assertEquals(0, selections)
    }
}
