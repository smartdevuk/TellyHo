package app.tellyho.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class OfflineDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val downloads get() = (application as TellyHoApplication).offline
    private var lastStartId = 0
    private var started = false
    private val host = OfflineDownloadHost { finishIfIdle() }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(Channel, "Offline downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of programmes you have chosen to save on this device"
                setShowBadge(false)
            })
        scope.launch {
            downloads.state.collectLatest { state ->
                if (started) {
                    getSystemService(NotificationManager::class.java).notify(NotificationId, notification(state))
                    if (downloads.isInitialized() && !downloads.needsService()) finishIfIdle()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        started = true
        ServiceCompat.startForeground(this, NotificationId, notification(downloads.state.value),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        if (intent?.action == Pause) {
            downloads.pauseAll()
            finishIfIdle()
        } else downloads.attachService(host)
        return START_NOT_STICKY
    }

    internal fun finishIfIdle() {
        scope.launch {
            runCatching { downloads.awaitInitialized() }
            if (started && !downloads.needsService()) {
                downloads.awaitDownloadStopped()
                if (!downloads.needsService() && stopSelfResult(lastStartId)) {
                    started = false
                    ServiceCompat.stopForeground(this@OfflineDownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        downloads.pauseAll("Android paused this long download. Open Offline and tap Resume to continue.")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() {
        started = false
        downloads.detachService(host)
        scope.cancel()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(state: OfflineState): Notification {
        val downloading = state.items.firstOrNull { it.status == OfflineStatus.Downloading }
        val queued = state.items.count { it.status == OfflineStatus.Queued }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(Show)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 0, Intent(this, OfflineDownloadService::class.java).setAction(Pause),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val message = when {
            downloading != null && downloading.totalBytes > 0 -> "${(downloading.bytes * 100 / downloading.totalBytes).coerceIn(0, 100)}% · ${offlineMegabytes(downloading.bytes)} MB saved"
            downloading != null -> "${offlineMegabytes(downloading.bytes)} MB saved"
            state.message.isNotBlank() -> state.message
            queued > 0 -> "$queued ${if (queued == 1) "programme" else "programmes"} queued"
            else -> "Preparing offline downloads…"
        }
        return NotificationCompat.Builder(this, Channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(downloading?.title ?: "Telly Ho! offline downloads").setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message)).setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(if ((downloading?.totalBytes ?: -1) > 0) 100 else 0,
                if (downloading != null && downloading.totalBytes > 0) (downloading.bytes * 100 / downloading.totalBytes).toInt().coerceIn(0, 100) else 0,
                downloading?.totalBytes?.let { it <= 0 } ?: false)
            .addAction(0, "Pause downloads", pause).build()
    }
    private fun offlineMegabytes(bytes: Long): Long = bytes / (1024 * 1024)

    companion object {
        const val Start = "app.tellyho.player.OFFLINE_START"
        const val Pause = "app.tellyho.player.OFFLINE_PAUSE"
        const val Show = "app.tellyho.player.OFFLINE_SHOW"
        private const val Channel = "offline-downloads"
        private const val NotificationId = 4001
    }
}
