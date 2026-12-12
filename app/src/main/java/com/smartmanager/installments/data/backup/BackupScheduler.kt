package com.smartmanager.installments.data.backup

import android.content.Context
import androidx.room.InvalidationTracker
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smartmanager.installments.App
import com.smartmanager.installments.data.db.AppDatabase
import java.util.concurrent.TimeUnit

/** Runs a backup in the background. A failed run is retried by WorkManager with back-off and recorded in the history. */
class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? App)?.container ?: return Result.failure()
        val trigger = if (inputData.getString("trigger") == "CHANGE") BackupTrigger.CHANGE else BackupTrigger.DAILY
        val results = container.backupManager.backupNow(trigger)
        return if (results.any { !it.ok } && runAttemptCount < 3) Result.retry() else Result.success()
    }
}

object BackupScheduler {
    private const val DAILY = "smi-backup-daily"
    private const val CHANGE = "smi-backup-change"
    /** Wait this long after the first change before backing up, so a burst of edits yields one backup. */
    const val DEBOUNCE_MINUTES = 10L

    fun start(context: Context, db: AppDatabase) {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS).build())
        db.invalidationTracker.addObserver(object : InvalidationTracker.Observer("customers", "contracts", "payments", "products", "installments") {
            override fun onInvalidated(tables: Set<String>) {
                wm.enqueueUniqueWork(
                    CHANGE, ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<BackupWorker>()
                        .setInitialDelay(DEBOUNCE_MINUTES, TimeUnit.MINUTES)
                        .setInputData(androidx.work.workDataOf("trigger" to "CHANGE"))
                        .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build()).build(),
                )
            }
        })
    }
}
