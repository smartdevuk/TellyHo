package app.tellyho.player

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvRemoteSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val preferences get() = compose.activity.getSharedPreferences("remote-test", Context.MODE_PRIVATE)

    @Test fun defaultsRecognisePhysicalAndKeyboardSelectAndKeepChannelSwitchesOnTheRing() {
        val settings = FireTvRemoteSettings.load(preferences)
        for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            assertEquals(FireTvAction.Recent, settings.action(key))
            assertEquals(FireTvAction.Options, settings.action(key, held = true))
        }
        assertEquals(FireTvAction.Previous, settings.action(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(FireTvAction.Browser, settings.action(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(FireTvAction.ChannelUp, settings.action(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(FireTvAction.ChannelDown, settings.action(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(settings, settings.assign(FireTvButton.HoldSelect, FireTvAction.ChannelUp))
        assertEquals(settings, settings.assign(FireTvButton.Left, FireTvAction.ClassicSelect))
    }

    @Test fun switchingPresetsPreservesTheCustomLayoutUntilReset() {
        val classic = FireTvRemoteSettings().selectPreset(FireTvPreset.Classic)
        assertEquals(FireTvAction.ClassicSelect, classic.action(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(FireTvAction.Recent, classic.action(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(FireTvAction.Guide, classic.action(KeyEvent.KEYCODE_MENU))
        val custom = classic.assign(FireTvButton.Left, FireTvAction.Previous)
            .copy(scrollSpeed = FireTvScrollSpeed.Fast, recentCount = 20, historyDelaySeconds = 0, showHints = false, guideSounds = false)
        assertEquals("←", custom.buttonLabel(FireTvAction.Previous))
        assertEquals("↓", custom.buttonLabel(FireTvAction.Recent))
        custom.selectPreset(FireTvPreset.Recommended).save(preferences)
        val restored = FireTvRemoteSettings.load(preferences)
        assertEquals(FireTvAction.Browser, restored.action(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(custom, restored.selectPreset(FireTvPreset.Custom))
        FireTvRemoteSettings().save(preferences)
        assertEquals(FireTvRemoteSettings(), FireTvRemoteSettings.load(preferences))
    }

    @Test fun unknownStoredActionsAndOutOfRangeCountsFallBackToSafeChoices() {
        preferences.edit().putString("fireTvRemote.preset", "Custom")
            .putString("fireTvRemote.Select", "ChannelDown").putString("fireTvRemote.Left", "Unavailable")
            .putString("fireTvRemote.speed", "Unknown").putInt("fireTvRemote.count", 10000)
            .putInt("fireTvRemote.delay", -10).apply()
        assertEquals(FireTvRemoteSettings(preset = FireTvPreset.Custom), FireTvRemoteSettings.load(preferences))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun openingAnAssignmentFocusesTheCurrentActionAndSelectSavesTheNewAction() {
        compose.setContent { TellyHoTheme { FireTvRemotePanel(preferences) } }
        val button = compose.onNodeWithText("Right")
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithContentDescription("Current").assertIsFocused().assert(hasText("Previous channel"))
            .performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNode(hasClickAction() and hasText("TV guide")).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle {
            val saved = FireTvRemoteSettings.load(preferences)
            assertEquals(FireTvPreset.Custom, saved.preset)
            assertEquals(FireTvAction.Guide, saved.action(KeyEvent.KEYCODE_DPAD_RIGHT))
        }
    }
}
