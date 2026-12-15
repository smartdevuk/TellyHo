package app.tellyho.player

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProgrammeRemindersTest {
    private lateinit var context: Application
    private lateinit var store: LibraryStore
    private lateinit var reminders: ProgrammeReminders
    private lateinit var alarms: AlarmManager
    private lateinit var notifications: NotificationManager
    private val now = 1_800_000_000_000L
    private val channel = Channel(id = "bbc-one", sourceId = "tv", key = "101", name = "BBC One FHD", epg = "BBCOne.uk")
    private val programme = Programme("tv", "BBCOne.uk", "An evening out", now + 600_000, now + 4_200_000)

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("isolated-reminders.db")
        store = LibraryStore(context, TestSecrets(), "isolated-reminders.db")
        store.saveSource("tv", "Family TV", "xtream", Connection("https://provider.example", "user", "private-password"))
        store.stage(listOf(channel)); store.commitCatalogue("tv")
        reminders = ProgrammeReminders(context, store)
        alarms = context.getSystemService(AlarmManager::class.java)
        notifications = context.getSystemService(NotificationManager::class.java)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }
    @After fun tearDown() { store.close(); context.deleteDatabase("isolated-reminders.db") }

    @Test fun savingTwiceKeepsOneLocalReminderAndOneAlarmTwoMinutesBeforeStart() {
        val first = reminders.save(channel, programme, now)
        val second = reminders.save(channel, programme, now)

        assertEquals(first.id, second.id)
        assertEquals(programme.start - 120_000, store.reminders(now).single().notifyAt)
        val alarm = shadowOf(alarms).scheduledAlarms.single()
        assertEquals(first.notifyAt, alarm.triggerAtMs)
        assertNotEquals(0L, alarm.windowLengthMs)
        assertEquals(ReminderActions.Fire, shadowOf(alarm.operation).savedIntent.action)
        assertTrue(shadowOf(alarm.operation).isImmutable)
        assertFalse(reminders.preciseTimingAllowed())
    }
    @Test fun dueReminderIsDeliveredOnceWithSeparateShowWatchAndDismissActions() {
        val saved = reminders.save(channel, programme, now)
        reminders.deliverDue(saved.notifyAt - 1)
        assertEquals(0, shadowOf(notifications).size())
        reminders.deliverDue(saved.notifyAt)
        val notification = shadowOf(notifications).getNotification(saved.id, 0)

        assertEquals(programme.title, notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains(channel.name))
        assertEquals(ReminderActions.Show, shadowOf(notification.contentIntent).savedIntent.action)
        assertEquals(ReminderActions.Watch, shadowOf(notification.actions[0].actionIntent).savedIntent.action)
        assertEquals(saved.id, shadowOf(notification.actions[0].actionIntent).savedIntent.getStringExtra(ReminderActions.Id))
        assertEquals(ReminderActions.Dismiss, shadowOf(notification.actions[1].actionIntent).savedIntent.action)
        assertEquals(ReminderActions.Dismiss, shadowOf(notification.deleteIntent).savedIntent.action)
        assertTrue(store.reminder(saved.id)!!.delivered)
        assertFalse(store.reminder(saved.id)!!.shown)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())

        reminders.shown(saved.id)
        reminders.deliverDue(saved.notifyAt + 10_000)
        assertTrue(store.reminder(saved.id)!!.shown)
        assertEquals(1, shadowOf(notifications).size())
        assertTrue(reminders.showAgain(saved.id, saved.notifyAt + 10_000))
        assertFalse(store.reminder(saved.id)!!.shown)
    }
    @Test fun deniedPhoneNotificationsStillDeliverTheInAppReminder() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val saved = reminders.save(channel, programme, now)

        reminders.deliverDue(saved.notifyAt)

        assertFalse(reminders.notificationsAllowed())
        assertEquals(0, shadowOf(notifications).size())
        assertTrue(store.reminders(now).single().delivered)
        assertFalse(store.reminders(now).single().shown)
    }
    @Test fun dismissalCancelsAlertsAndRestoreDoesNotResurrectDismissedOrExpiredShows() {
        val cancelled = reminders.save(channel, programme, now)
        reminders.dismiss(cancelled.id)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        val active = reminders.save(channel, programme.copy(start = programme.start + 60_000), now)
        reminders.deliver(active.id, active.notifyAt)
        reminders.dismiss(active.id)
        assertEquals(0, shadowOf(notifications).size())
        assertFalse(reminders.showAgain(active.id, active.notifyAt))
        val expired = reminders.save(channel, programme.copy(start = programme.start + 120_000), now)

        reminders.restore(programme.end + 1)

        assertFalse(store.reminder(expired.id)!!.delivered)
        assertEquals(0, shadowOf(notifications).size())
        assertTrue(store.reminders(programme.end + 1).isEmpty())
    }
    @Test fun reopeningRestoresTheSavedAlarmWithoutDuplicatingIt() {
        val saved = reminders.save(channel, programme, now)
        shadowOf(alarms).scheduledAlarms.toList().forEach { alarm -> alarm.operation?.let { alarms.cancel(it) } }
        store.close()
        store = LibraryStore(context, TestSecrets(), "isolated-reminders.db")
        reminders = ProgrammeReminders(context, store)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        reminders.restore(now)
        reminders.restore(now)

        assertEquals(saved.id, store.reminders(now).single().id)
        assertEquals(saved.notifyAt, shadowOf(alarms).scheduledAlarms.single().triggerAtMs)
        assertEquals(0L, shadowOf(alarms).scheduledAlarms.single().windowLengthMs)
        assertTrue(reminders.preciseTimingAllowed())
    }
    @Test fun invalidPastOrUnrelatedProgrammesCannotBeSaved() {
        assertTrue(runCatching { reminders.save(channel, programme.copy(start = now), now) }.isFailure)
        assertTrue(runCatching { reminders.save(channel, programme.copy(sourceId = "other"), now) }.isFailure)
        assertTrue(runCatching { reminders.save(channel, programme.copy(epg = "other"), now) }.isFailure)
        assertTrue(runCatching { reminders.save(channel.copy(available = false), programme, now) }.isFailure)
        assertTrue(store.reminders(now).isEmpty())
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }
    @Test fun migrationPreservesProvidersFavouriteOrderAndFilmProgress() {
        val two = channel.copy(id = "bbc-two", key = "102", name = "BBC Two FHD", epg = "BBCTwo.uk")
        val film = channel.copy(id = "film", key = "film", type = "movie", name = "A film")
        store.stage(listOf(channel, two, film)); store.commitCatalogue("tv")
        store.toggleFavourite(channel); store.toggleFavourite(two)
        val order = store.favourites().map { it.id }.reversed()
        store.orderFavourites(order); store.progress(film, 120_000, 600_000)
        store.writableDatabase.execSQL("DROP TABLE reminders")
        store.writableDatabase.version = 1
        store.close()

        store = LibraryStore(context, TestSecrets(), "isolated-reminders.db")

        assertEquals("private-password", store.connection("tv").password)
        assertEquals(order, store.favourites().map { it.id })
        assertEquals(120_000L, store.unfinished().single().position)
        assertEquals(3, store.library("live").size + store.library("movie").size)
        assertTrue(store.reminders(now).isEmpty())
        assertNotNull(store.saveReminder(channel, programme, now))
    }
    @Test fun providerRenumberingKeepsTheIntendedChannelAndNeverUsesAnotherProvider() {
        val saved = reminders.save(channel, programme, now)
        val replacement = channel.copy(id = "new-id", key = "201")
        store.stage(listOf(replacement)); store.commitCatalogue("tv")

        assertEquals("new-id", store.reminderChannel(saved)?.id)
        store.stage(listOf(replacement.copy(name = "BBC Two FHD", epg = "BBCTwo.uk"))); store.commitCatalogue("tv")
        assertNull(store.reminderChannel(saved))
        reminders.cancelSource("tv"); store.deleteSource("tv")
        reminders.restore(now)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        assertNull(store.reminder(saved.id))
    }
}
