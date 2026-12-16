package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvUpdateControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val preferences get() = compose.activity.getSharedPreferences("update-test", Context.MODE_PRIVATE)
    private val release = AppUpdate(91, "1.9.1", File("release-91.apk"))

    @OptIn(ExperimentalTestApi::class)
    @Test fun decliningAnUpdateKeepsManualInstallationAvailableAfterRestartAndANewerReleaseGetsItsOwnPrompt() {
        var safeToPrompt by mutableStateOf(false)
        var instance by mutableIntStateOf(0)
        var staged = release
        val manualChecks = mutableListOf<Boolean>()
        val installs = mutableListOf<File>()
        val launchInstaller: (File) -> InstallUpdateResult = { installs.add(it); InstallUpdateResult.InstallerOpened }
        compose.setContent {
            key(instance) {
                val updates = remember { AppUpdates(preferences, { staged }, { force -> manualChecks.add(force); staged }) }
                TellyHoTheme {
                    Column {
                        AppUpdateHost(updates, canCheck = false, canPrompt = safeToPrompt, launchInstaller)
                        AppUpdateSettings(updates, launchInstaller)
                    }
                }
            }
        }
        compose.onNodeWithText("Telly Ho! update").assertDoesNotExist()
        compose.runOnIdle { safeToPrompt = true }
        compose.onNodeWithText("Later").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Telly Ho! update").assertDoesNotExist()
        compose.runOnIdle { instance++ }
        compose.onNodeWithText("Version 1.9.1 is available.").assertIsDisplayed()
        compose.onNodeWithText("Telly Ho! update").assertDoesNotExist()

        val check = compose.onNodeWithText("Check for updates")
        check.performSemanticsAction(SemanticsActions.RequestFocus)
        check.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(listOf(true), manualChecks) }
        val install = compose.onNodeWithText("Install update")
        install.performSemanticsAction(SemanticsActions.RequestFocus)
        install.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle {
            assertEquals(listOf(release.apk), installs)
            staged = AppUpdate(92, "1.9.2", File("release-92.apk"))
            instance++
        }
        compose.onNodeWithText("Version 1.9.2 is ready to install.").assertIsDisplayed()
    }

    @Test fun automaticChecksWaitForStartupAndAManualCheckDuringThatTimeIsImmediate() = runBlocking {
        var clock = 1_750_000_000_000L
        val checks = mutableListOf<Boolean>()
        fun controller() = AppUpdates(preferences, { null }, { manual -> checks.add(manual); null },
            now = { clock }, startupDelayMillis = 20_000L)

        val automatic = controller()
        clock += 19_999L
        automatic.check(manual = false)
        assertTrue(checks.isEmpty())
        assertEquals(1L, automatic.timeUntilCheck())
        clock++
        automatic.check(manual = false)
        assertEquals(listOf(false), checks)
        clock += 24 * 3_600_000L
        val restarted = controller()
        restarted.check(manual = true)
        clock += 20_000L
        restarted.check(manual = false)
        assertEquals(listOf(false, true), checks)
    }

    @Test fun failuresRetryLaterAndKeepTheVerifiedUpdateWhileManualChecksBypassTheWait() = runBlocking {
        var clock = 1_750_000_000_000L
        var online = true
        val checks = mutableListOf<Boolean>()
        val updates = AppUpdates(preferences, { release }, { force ->
            checks.add(force)
            if (!online) throw IOException("Update site unavailable.")
            release
        }, { clock })

        updates.check(manual = false)
        clock += 23 * 3_600_000L
        updates.check(manual = false)
        assertEquals(listOf(false), checks)
        clock += 3_600_000L
        online = false
        updates.check(manual = false)
        assertEquals(release, updates.available)
        assertEquals("Update site unavailable.", updates.message)
        assertEquals(3_600_000L, updates.timeUntilCheck())

        online = true
        updates.check(manual = true)
        assertEquals(listOf(false, false, true), checks)
        assertEquals("", updates.message)
    }

    @Test fun manualPreviewIsLabelledAndCanBeInstalledWithoutAnAutomaticPrompt() = runBlocking {
        val preview = release.copy(preview = true)
        val updates = AppUpdates(preferences, { preview }, { preview })
        updates.restore()
        updates.offerIfNew()
        assertNull(updates.prompt)
        compose.setContent { TellyHoTheme { AppUpdateSettings(updates) { InstallUpdateResult.InstallerOpened } } }
        compose.onNodeWithText("Fire TV preview 1.9.1 is available.").assertIsDisplayed()
        compose.onNodeWithText("Install update").assertIsEnabled()
        var installer: File? = null
        updates.install(preview) { installer = it; InstallUpdateResult.InstallerOpened }
        assertEquals(preview.apk, installer)
    }

    @Test fun noNewerVersionExplainsWhichReleaseChannelsWereChecked() = runBlocking {
        val updates = AppUpdates(preferences, { null }, { null })
        updates.check(manual = false)
        assertEquals("No newer stable Fire TV release found.", updates.message)
        updates.check(manual = true)
        assertEquals(if (fireTvPreview) "No newer Fire TV preview or stable release found."
            else "No newer stable Fire TV release found.", updates.message)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun theDailyCheckCanRunDuringPlaybackWithoutShowingThePromptUntilSafe() {
        var safe by mutableStateOf(false)
        val checks = mutableListOf<Boolean>()
        val updates = AppUpdates(preferences, { null }, { manual -> checks.add(manual); release })
        compose.setContent {
            TellyHoTheme {
                AppUpdateHost(updates, canCheck = true, canPrompt = safe) {
                    fail("Update should require confirmation")
                    InstallUpdateResult.InstallerOpened
                }
            }
        }
        compose.runOnIdle {
            assertEquals(listOf(false), checks)
            assertEquals(release, updates.available)
        }
        compose.onNodeWithText("Telly Ho! update").assertDoesNotExist()
        compose.runOnIdle { safe = true }
        compose.onNodeWithText("Later").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { safe = false }
        compose.runOnIdle { safe = true }
        compose.onNodeWithText("Telly Ho! update").assertDoesNotExist()
        assertEquals(listOf(false), checks)
    }

    @Test fun anUpdateReplacedAfterThePromptRequiresANewInstallChoice() = runBlocking {
        var staged = release
        val updates = AppUpdates(preferences, { staged }, { staged })
        updates.restore()
        val chosen = requireNotNull(updates.available)
        val newer = AppUpdate(92, "1.9.2", File("release-92.apk"))
        staged = newer

        updates.install(chosen) { fail("An unselected version reached the installer"); InstallUpdateResult.InstallerOpened }

        assertEquals(newer, updates.available)
        assertTrue(updates.message.contains("changed"))
    }
}
