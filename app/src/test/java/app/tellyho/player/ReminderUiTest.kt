package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReminderUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val channel = Channel(id = "one", sourceId = "tv", key = "101", name = "BBC One FHD", epg = "one")
    private fun capture(name: String) {
        val file = File("build/previews/$name.png"); file.parentFile?.mkdirs()
        compose.runOnIdle {
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val view = if (dialog?.isShowing == true) dialog.window!!.decorView else compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    @Test fun groupSearchFiltersCaseInsensitivelyAndResetsWhenReopened() {
        var selected = ""
        val choices = listOf("UK Entertainment", "uk Sport", "US Films") + (1..100).map { "Other group $it" }
        compose.setContent { TellyHoTheme { Picker("All groups", "", choices) { selected = it } } }
        compose.onNodeWithText("All groups").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("uK")

        compose.onNodeWithText("UK Entertainment").assertIsDisplayed()
        compose.onNodeWithText("uk Sport").assertIsDisplayed()
        compose.onNodeWithText("US Films").assertDoesNotExist()
        compose.onNodeWithText("uk Sport").performClick()
        assertEquals("uk Sport", selected)

        compose.onNodeWithText("All groups").performClick()
        compose.onNodeWithText("US Films").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("no such group")
        compose.onNodeWithText("No matching groups or options").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear filter").performClick()
        compose.onNodeWithText("US Films").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("UK")
        capture("group-search-phone")
    }
    @Test fun futureProgrammeOffersReminderWithoutChangingPlaybackOrCanWatchTheChannelNow() {
        val start = System.currentTimeMillis() + 600_000
        val programme = Programme("tv", "one", "A future adventure", start, start + 3_600_000)
        var played: Pair<Channel, Programme?>? = null
        var saved: Pair<Channel, Programme>? = null
        compose.setContent { TellyHoTheme { GuideScreen(
            LibraryState(section = Section.Guide, items = listOf(channel), guideStart = start, programmes = mapOf("tv:one" to listOf(programme)), loading = false),
            false, {}, { item, show -> played = item to show }, {}, {}, {}, remind = { item, show -> saved = item to show }
        ) } }
        compose.onNodeWithText(programme.title).performClick()
        compose.onNodeWithText("Watch channel now").assertIsDisplayed()
        compose.onNodeWithText("Remind me").assertIsDisplayed()
        assertNull(played)
        capture("future-programme-options-phone")
        compose.onNodeWithText("Remind me").performClick()
        assertEquals(channel to programme, saved)
        assertNull(played)

        compose.onNodeWithText(programme.title).performClick()
        compose.onNodeWithText("Watch channel now").performClick()
        assertEquals(channel to null, played)
    }
    @Test fun existingReminderCanBeRemovedFromTheSameProgramme() {
        val start = System.currentTimeMillis() + 600_000
        val programme = Programme("tv", "one", "A future adventure", start, start + 3_600_000)
        val reminder = ProgrammeReminder("reminder", "tv", "one", channel.name, "one", "101", programme.title, start, programme.end, start - 120_000)
        var removed = false
        compose.setContent { TellyHoTheme { GuideScreen(
            LibraryState(section = Section.Guide, items = listOf(channel), guideStart = start, programmes = mapOf("tv:one" to listOf(programme)), reminders = listOf(reminder), loading = false),
            false, {}, { _, _ -> }, {}, {}, {}, remind = { _, _ -> removed = true }
        ) } }
        compose.onNodeWithText(programme.title).performClick()
        compose.onNodeWithText("Remove reminder").performClick()
        assertTrue(removed)
    }
    @Test fun inAppPromptOnlySwitchesPlaybackWhenWatchIsChosenAndCanBeDismissed() {
        val start = System.currentTimeMillis() + 120_000
        val reminder = ProgrammeReminder("reminder", "tv", "one", channel.name, "one", "101", "A future adventure", start, start + 3_600_000, start - 120_000, delivered = true)
        var watched = false
        var dismissed = false
        var seen = false
        compose.setContent { TellyHoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            ProgrammeReminderBanner(reminder, { watched = true }, { dismissed = true }, { seen = true })
        } } }
        compose.onNodeWithText("Starting soon").assertIsDisplayed()
        assertFalse(watched)
        capture("programme-reminder-phone")
        compose.onNodeWithText("Dismiss").performClick()
        assertTrue(dismissed)
        assertFalse(watched)
        compose.onNodeWithText("Watch").performClick()
        assertTrue(watched)
        compose.mainClock.advanceTimeBy(15_100)
        compose.waitForIdle()
        assertTrue(seen)
    }
    @Test
    @Config(sdk = [28], qualifiers = "w844dp-h390dp-land-mdpi")
    fun filteredGroupsRemainUsableInLandscape() {
        compose.setContent { TellyHoTheme { Picker("All groups", "", listOf("UK Entertainment", "UK Sport", "US Films")) {} } }
        compose.onNodeWithText("All groups").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("uk")
        compose.onNodeWithText("UK Sport").assertIsDisplayed()
        capture("group-search-landscape")
    }
}
