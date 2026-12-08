package dev.grubfx.healthconnect.ui.viewmodels

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.guava.await
import dev.grubfx.healthconnect.DataExporterScheduleWorker
import java.time.Duration
import java.util.concurrent.TimeUnit

const val WORK_NAME = "HealthConnectDailyExporter"
const val WORK_NAME_ONCE = "HealthConnectExporter"

val dataExportRequest: PeriodicWorkRequest = PeriodicWorkRequestBuilder<DataExporterScheduleWorker>(
    repeatInterval = 24,
    repeatIntervalTimeUnit = TimeUnit.HOURS,
    flexTimeInterval = 12,
    flexTimeIntervalUnit = TimeUnit.HOURS
).setConstraints(
    Constraints.Builder().setRequiresBatteryNotLow(true)
        .setRequiredNetworkType(NetworkType.CONNECTED).build()
).setBackoffCriteria(
    BackoffPolicy.LINEAR,
    Duration.ofMinutes(5),
).build()


class ExporterBackgroundWorkViewModel(application: Application) : AndroidViewModel(application) {
    val workManager = WorkManager.getInstance(application)

    suspend fun isWorkScheduled(): Boolean {
        val workQuery = workManager.getWorkInfosForUniqueWork(WORK_NAME).await()
        Log.d(
            "ExporterBackgroundWorkViewModel",
            "Time until next work: ${workQuery.firstOrNull()?.nextScheduleTimeMillis}"
        )
        // The list of the work holds every job that ever ran under the name,
        // also the ones that were cancelled or that failed. The switch is
        // only on when a job is still waiting or is running, so the list
        // alone says nothing about it.
        return workQuery.any {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
        }
    }

    fun scheduleWork() {
        workManager.enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, dataExportRequest
        )
        Log.d("ExporterBackgroundWorkViewModel", "Scheduled work")
    }

    fun cancelWork() {
        workManager.cancelUniqueWork(WORK_NAME)
    }
}