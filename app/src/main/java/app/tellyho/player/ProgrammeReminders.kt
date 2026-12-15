package app.tellyho.player

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

object ReminderActions {
    const val Fire = "app.tellyho.player.REMINDER_FIRE"
    const val Dismiss = "app.tellyho.player.REMINDER_DISMISS"
    const val Show = "app.tellyho.player.REMINDER_SHOW"
    const val Watch = "app.tellyho.player.REMINDER_WATCH"
    const val Id = "reminderId"
    const val Channel = "programme-reminders"
}

class ProgrammeReminders(private val context: Context, private val store: LibraryStore) {
    val changes = MutableStateFlow(0L)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private fun changed() { changes.update { it + 1 } }
    fun preciseTimingAllowed(): Boolean = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
    fun notificationsAllowed(): Boolean = (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) && NotificationManagerCompat.from(context).areNotificationsEnabled()
    private fun broadcast(id: String, action: String): PendingIntent = PendingIntent.getBroadcast(context, 0,
        Intent(context, ReminderReceiver::class.java).setAction(action).setData("tellyho://reminder/$id/${action.substringAfterLast('_')}".toUri()).putExtra(ReminderActions.Id, id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun activity(id: String, action: String): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).setAction(action).setData("tellyho://reminder/$id/${action.substringAfterLast('_')}".toUri()).putExtra(ReminderActions.Id, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun schedule(reminder: ProgrammeReminder, now: Long = System.currentTimeMillis()) {
        if (reminder.dismissed || reminder.delivered || reminder.end <= now) return
        val operation = broadcast(reminder.id, ReminderActions.Fire)
        val time = reminder.notifyAt.coerceAtLeast(now + 1000)
        try {
            if (preciseTimingAllowed()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, operation)
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, operation)
        } catch (_: SecurityException) { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, operation) }
    }
    fun save(channel: Channel, programme: Programme, now: Long = System.currentTimeMillis()): ProgrammeReminder {
        val reminder = store.saveReminder(channel, programme, now)
        schedule(reminder, now); changed()
        return reminder
    }
    fun dismiss(id: String) { store.dismissReminder(id); alarms.cancel(broadcast(id, ReminderActions.Fire)); notifications.cancel(id, 0); changed() }
    fun shown(id: String) { store.showReminder(id, true); changed() }
    fun showAgain(id: String, now: Long = System.currentTimeMillis()): Boolean {
        val reminder = store.reminder(id)?.takeIf { !it.dismissed && it.end > now } ?: return false
        store.showReminder(id, false); changed(); return true
    }
    fun cancelSource(sourceId: String) { store.reminders(0).filter { it.sourceId == sourceId }.forEach { dismiss(it.id) } }
    fun deliver(id: String, now: Long = System.currentTimeMillis()) {
        val reminder = store.claimReminder(id, now) ?: return
        alarms.cancel(broadcast(id, ReminderActions.Fire))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications.createNotificationChannel(NotificationChannel(ReminderActions.Channel, "Programme reminders", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Shows you have chosen to be reminded about" })
        }
        if (notificationsAllowed()) {
            val text = "${reminder.channelName} · ${if (now < reminder.start) "Starts at" else "Started at"} ${clock(reminder.start)}"
            val notification = NotificationCompat.Builder(context, ReminderActions.Channel)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle(reminder.title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true).setOnlyAlertOnce(true)
                .setTimeoutAfter((reminder.end - now).coerceAtLeast(1)).setContentIntent(activity(id, ReminderActions.Show))
                .setDeleteIntent(broadcast(id, ReminderActions.Dismiss))
                .addAction(0, "Watch", activity(id, ReminderActions.Watch)).addAction(0, "Dismiss", broadcast(id, ReminderActions.Dismiss)).build()
            try { notifications.notify(id, 0, notification) } catch (_: SecurityException) { /* In-app reminders still work if notification access changes. */ }
        }
        changed()
    }
    fun deliverDue(now: Long = System.currentTimeMillis()) { store.reminders(now).filter { !it.delivered && it.notifyAt <= now }.forEach { deliver(it.id, now) } }
    fun restore(now: Long = System.currentTimeMillis()) { deliverDue(now); store.reminders(now).filter { !it.delivered }.forEach { schedule(it, now) }; changed() }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in listOf(ReminderActions.Fire, ReminderActions.Dismiss)) return
        val id = intent.getStringExtra(ReminderActions.Id)?.takeIf { it.length <= 100 } ?: return
        val application = context.applicationContext as TellyHoApplication
        val result = goAsync()
        application.backgroundScope.launch {
            try { if (intent.action == ReminderActions.Dismiss) application.reminders.dismiss(id) else application.reminders.deliver(id) }
            finally { result.finish() }
        }
    }
}

class ReminderRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        val application = context.applicationContext as TellyHoApplication
        val result = goAsync()
        application.backgroundScope.launch { try { application.reminders.restore() } finally { result.finish() } }
    }
}
