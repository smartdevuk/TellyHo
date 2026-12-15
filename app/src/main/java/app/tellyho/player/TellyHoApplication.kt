package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class TellyHoApplication : Application(), androidx.work.Configuration.Provider {
    val repository by lazy { LibraryRepository(this) }
    val offline by lazy { OfflineDownloads(this, repository) }
    val reminders by lazy { ProgrammeReminders(this, repository.store) }
    internal val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().setMinimumLoggingLevel(android.util.Log.WARN).build()
    override fun onCreate() {
        super.onCreate(); scheduleRefresh(this, repository.preferences.getBoolean("wifiRefresh", true))
        backgroundScope.launch {
            reminders.restore()
            runCatching { repository.store.scheduleFollows(reminders) }.onSuccess { repository.changed() }
        }
    }
}

fun scheduleRefresh(context: Context, wifiOnly: Boolean) {
    val constraints = Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).setRequiresStorageNotLow(true).build()
    val request = PeriodicWorkRequestBuilder<RefreshWorker>(24, TimeUnit.HOURS).setConstraints(constraints).build()
    WorkManager.getInstance(context).enqueueUniquePeriodicWork("daily-library-refresh", ExistingPeriodicWorkPolicy.UPDATE, request)
}
fun requestRefresh(context: Context, sourceId: String) {
    val request = OneTimeWorkRequestBuilder<RefreshWorker>().setInputData(workDataOf("sourceId" to sourceId))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresStorageNotLow(true).build()).build()
    WorkManager.getInstance(context).enqueueUniqueWork("refresh:$sourceId", ExistingWorkPolicy.REPLACE, request)
}

class RefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val repository = (applicationContext as TellyHoApplication).repository
        val id = inputData.getString("sourceId")
        val sources = repository.store.sources().filter { if (id != null) it.id == id else it.status == "error" || it.syncedAt < System.currentTimeMillis() - 86_400_000 }
        var successful = true
        var retryable = false
        for (source in sources) if (!repository.refresh(source.id)) {
            successful = false
            retryable = retryable || repository.shouldRetryRefresh(source.id)
        }
        if (sources.isNotEmpty()) {
            val reminders = (applicationContext as TellyHoApplication).reminders
            runCatching { repository.store.scheduleFollows(reminders) }.onSuccess { repository.changed() }
        }
        return if (successful) Result.success() else if (retryable && runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
