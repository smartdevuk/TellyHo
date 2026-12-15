package app.tellyho.player

import android.app.Application
import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.InterceptPlatformTextInput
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.InputDeviceBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28], application = Application::class, qualifiers = "w960dp-h540dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvProviderFormTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(sdk = [34]) fun physicalRemoteCanSelectThePasswordVisibilityButtonWithoutEditing() {
        var toggled = false
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                LibraryTextField("", {}, label = { Text("Provider password") }, trailingIcon = {
                    SmallIcon(Icons.Outlined.Visibility, "Show or hide password") { toggled = true }
                })
            }
        }
        val button = compose.onNodeWithContentDescription("Show or hide password")
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.assertIsFocused()
        compose.runOnIdle {
            val remote = InputDeviceBuilder.newBuilder().setId(7).setName("TV remote").setSources(InputDevice.SOURCE_DPAD)
                .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)).build()
            shadowOf(compose.activity.getSystemService(InputManager::class.java)).addInputDevice(remote)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val select = KeyEvent(now, now, action, KeyEvent.KEYCODE_DPAD_CENTER, 0, 0, remote.id, 0, 0, InputDevice.SOURCE_DPAD)
                compose.activity.window.decorView.dispatchKeyEvent(select)
            }
        }
        compose.runOnIdle { assertTrue("Select should toggle password visibility", toggled) }
        compose.onNodeWithText("Provider password").assert(hasSetTextAction().not())
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test fun remoteSelectsPlaylistTypeAndSubmitsTheEnteredProvider() {
        var saved = ""
        var keyboardRequests = 0
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                InterceptPlatformTextInput(interceptor = { request, next ->
                    keyboardRequests++
                    next.startInputMethod(request)
                }) {
                    SourceDialog(null, null, {}, { _, name, type, connection, _ -> saved = "$name $type ${connection.address}" })
                }
            }
        }

        val name = compose.onNodeWithText("Provider name")
        name.performSemanticsAction(SemanticsActions.RequestFocus)
        name.assertIsFocused().assert(hasSetTextAction().not())
        compose.runOnIdle { assertEquals(0, keyboardRequests) }
        name.performKeyInput { pressKey(Key.DirectionCenter) }
        name.performTextInput("Family TV")
        compose.runOnIdle { assertTrue(keyboardRequests > 0) }
        name.performImeAction()
        name.assertIsFocused().assert(hasSetTextAction().not())
        compose.onNodeWithText("Xtream Codes").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Xtream Codes").performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("M3U playlist").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        val address = compose.onNodeWithText("Playlist URL")
        address.performSemanticsAction(SemanticsActions.RequestFocus)
        address.performKeyInput { pressKey(Key.DirectionCenter) }
        address.performTextInput("https://example.invalid/tv")
        address.performKeyInput { pressKey(Key.Back) }
        address.assertIsFocused().assert(hasSetTextAction().not())
        compose.onNodeWithText("Connect & import").performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Connect & import").performKeyInput { pressKey(Key.DirectionCenter) }

        assertEquals("Family TV m3u https://example.invalid/tv", saved)
    }
}
