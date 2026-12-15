package app.tellyho.player

import android.app.Notification
import android.app.NotificationManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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
