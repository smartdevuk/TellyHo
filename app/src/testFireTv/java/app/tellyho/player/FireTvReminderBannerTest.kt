package app.tellyho.player

import android.app.Application
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@OptIn(ExperimentalTestApi::class)
class FireTvReminderBannerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val start = System.currentTimeMillis() + 120_000
    private val first = ProgrammeReminder("one", "test", "station", "Pacific Sport", "station", "1",
        "Championship semi-final", start, start + 3_600_000, start - 120_000, delivered = true)
    private val current = mutableStateOf<ProgrammeReminder?>(null)
    private val events = mutableListOf<String>()
    private val watch get() = compose.onNodeWithText("Watch")
    private val dismiss get() = compose.onNodeWithText("Dismiss")
    private val video get() = compose.onNodeWithText("Playing")

    private fun show() {
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                Text("Playing", Modifier.focusRequester(focus).onPreviewKeyEvent { events.add("leaked"); true }.focusable())
                current.value?.let { reminder ->
                    FireTvReminderBanner(reminder, watch = { events.add("watch ${reminder.id}") },
                        dismiss = { events.add("dismiss ${reminder.id}") }, seen = { events.add("seen ${reminder.id}") })
                }
            }
        }
        video.assertIsFocused()
        compose.runOnIdle { current.value = first }
        watch.assertIsFocused()
        compose.onNodeWithText("Closes in 10s", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            val flags = requireNotNull(ShadowDialog.getLatestDialog().window).attributes.flags
            assertEquals(0, flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    @Test fun remoteDismissAndBackReturnFocusWithoutChangingPlayback() {
        show()
        watch.performKeyInput { pressKey(Key.DirectionRight) }
        dismiss.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        watch.assertDoesNotExist()
        video.assertIsFocused()
        compose.runOnIdle { current.value = first.copy(id = "two") }
        watch.assertIsFocused().performKeyInput { pressKey(Key.Back) }
        watch.assertDoesNotExist()
        video.assertIsFocused()
        compose.mainClock.advanceTimeBy(11_000)
        assertEquals(listOf("dismiss one", "dismiss two"), events)
    }

    @Test fun onlyADeliberateSelectCanWatch() {
        show()
        compose.runOnIdle {
            val window = ShadowDialog.getLatestDialog()
            val time = SystemClock.uptimeMillis()
            fun send(action: Int, elapsed: Long, repeat: Int = 0) {
                window.dispatchKeyEvent(dpadEvent(KeyEvent.KEYCODE_DPAD_CENTER, action, time, elapsed, repeat))
            }
            send(KeyEvent.ACTION_DOWN, 500, 1)
            send(KeyEvent.ACTION_UP, 520)
            send(KeyEvent.ACTION_DOWN, 0)
            send(KeyEvent.ACTION_DOWN, 500, 1)
            send(KeyEvent.ACTION_UP, 520)
        }
        watch.assertIsFocused()
        assertTrue(events.isEmpty())
        watch.performKeyInput { pressKey(Key.DirectionDown) }
        dismiss.assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        watch.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        watch.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(11_000)
        assertEquals(listOf("watch one"), events)
    }

    @Test fun timeoutOnlyMarksItsOwnReminderSeenAndTheNextOneGetsTenSeconds() {
        show()
        compose.mainClock.advanceTimeBy(5200)
        compose.onNodeWithText("Closes in 5s", substring = true).assertIsDisplayed()
        assertTrue(events.isEmpty())
        compose.mainClock.advanceTimeBy(5100)
        watch.assertDoesNotExist()
        video.assertIsFocused()
        assertEquals(listOf("seen one"), events)
        compose.runOnIdle { current.value = first.copy(id = "two") }
        watch.assertIsFocused()
        compose.onNodeWithText("Closes in 10s", substring = true).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(10_300)
        watch.assertDoesNotExist()
        video.assertIsFocused()
        assertEquals(listOf("seen one", "seen two"), events)
    }
}
