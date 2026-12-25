package com.readershell.ebook

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Sends places and saves books while the app is closed, as far as the device allows it. */
class BackgroundSync(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result =
        if ((applicationContext as EbookApp).syncNow { isStopped }) Result.success() else Result.retry()

    companion object {
        /** A place is waiting: send it at the next connection of any kind. */
        fun sendLater(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "send", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<BackgroundSync>().setConstraints(on(NetworkType.CONNECTED))
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
            )
        }

        /** Look for new books every few hours, on Wi-Fi. */
        fun keepUp(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "books", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<BackgroundSync>(3, TimeUnit.HOURS)
                    .setConstraints(on(NetworkType.UNMETERED)).build(),
            )
        }

        private fun on(type: NetworkType) = Constraints.Builder().setRequiredNetworkType(type).build()
    }
}
