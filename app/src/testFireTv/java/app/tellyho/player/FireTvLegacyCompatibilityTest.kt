package app.tellyho.player

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvLegacyCompatibilityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After fun clearLibrary() {
        compose.runOnIdle { compose.activity.library.repository.store.deleteSource("fixture") }
    }

    @Test fun coldLaunchDisplaysHomeAndOpensTheCachedGuide() {
        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()
        compose.runOnIdle { seedGuide(compose.activity) }
        compose.waitUntil(10000) { compose.onAllNodesWithText("Programme 1").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsDisplayed()
        compose.onNodeWithText("Programme 1").assertIsDisplayed()
    }

    @Test fun aDueProgrammePostsANotificationWithWatchAndDismissActions() {
        compose.runOnIdle {
            val activity = compose.activity
            val channel = seedGuide(activity).first()
            val now = System.currentTimeMillis()
            val programme = Programme(channel.sourceId, channel.epg, "Upcoming bulletin", now + 600_000, now + 2_400_000)
            val reminders = activity.library.reminders
            val notifications = shadowOf(activity.getSystemService(NotificationManager::class.java))
            notifications.setNotificationsEnabled(true)

            val saved = reminders.save(channel, programme, now)
            reminders.deliverDue(saved.notifyAt)

            val posted = notifications.getNotification(saved.id, 0)
            assertEquals(programme.title, posted.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(ReminderActions.Watch, shadowOf(posted.actions[0].actionIntent).savedIntent.action)
            assertEquals(ReminderActions.Dismiss, shadowOf(posted.actions[1].actionIntent).savedIntent.action)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvStartTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun withSavedChannel(action: String, verify: (MainActivity, Channel) -> Unit) {
        val intent = Intent(action)
        if (action == Intent.ACTION_MAIN) intent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).create()
        val activity = controller.get()
        // Seed the actual activity's repository before onStart and onResume. Robolectric can
        // give the test context and the AndroidViewModel different application instances.
        val repository = activity.library.repository
        val store = repository.store
        val channel = Channel(id = "channel-6", sourceId = "fixture", key = "6", name = "Test station", epg = "station")
        try {
            controller.use {
                store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection,syncedAt) VALUES('fixture','Local test','xtream','test',?)",
                    arrayOf(System.currentTimeMillis()))
                store.stage(listOf(channel))
                store.commitCatalogue("fixture")
                val now = System.currentTimeMillis()
                store.stageGuide(listOf(Programme("fixture", channel.epg, "Current programme", now - 600_000, now + 600_000)), "fixture")
                store.commitGuide("fixture", "fixture", 3)
                repository.rememberTvChannel(channel.id)
                assertEquals(channel.id, repository.tvStartupChannel()?.id)
                repository.changed()
                it.start().resume().visible()
                compose.waitForIdle()
                verify(activity, channel)
            }
        } finally {
            store.deleteSource("fixture")
            repository.preferences.edit().remove("tv.lastPlayed").commit()
        }
    }

    @Test fun openingTheLauncherRestoresLiveTvAndBackFocusesItsCurrentProgramme() {
        withSavedChannel(Intent.ACTION_MAIN) { activity, channel ->
            val player = activity.playback
            compose.waitUntil(10000) {
                compose.waitForIdle()
                player.state.value.playing != null
            }
            assertEquals(channel.id, player.state.value.playing?.item?.id)
            assertTrue(player.state.value.fullscreen && !player.state.value.guide)
            compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            val guideChannel = hasContentDescription(channel.name) and hasClickAction()
            compose.waitUntil(10000) { compose.onAllNodes(guideChannel).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(guideChannel).assertIsDisplayed().assertIsNotFocused()
            compose.onNodeWithText("Current programme").assertIsDisplayed().assertIsFocused()
        }
    }

    @Test fun openingDownloadsDoesNotTuneTheSavedChannel() {
        withSavedChannel(OfflineDownloadService.Show) { activity, _ ->
            assertEquals(Section.Offline, activity.library.state.value.section)
            assertNull(activity.playback.state.value.playing)
        }
    }
}
