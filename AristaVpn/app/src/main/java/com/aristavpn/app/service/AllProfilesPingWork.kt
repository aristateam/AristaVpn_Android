package com.aristavpn.app.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aristavpn.app.R
import com.aristavpn.app.enums.NotificationChannelType
import com.aristavpn.app.helper.NotificationHelper
import com.aristavpn.app.util.LogUtil
import java.util.concurrent.TimeUnit

/**
 * Schedules an immediate all-profile probe on app launch and a separate 15-minute cycle.
 * The worker only dispatches the dedicated service; native probing and MMKV access stay
 * in the existing :tasks service process.
 */
object AllProfilesPingScheduler {
    private const val IMMEDIATE_WORK = "all_profiles_ping_immediate"
    private const val PERIODIC_WORK = "all_profiles_ping_periodic"

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val workManager = WorkManager.getInstance(context)

        workManager.enqueueUniqueWork(
            IMMEDIATE_WORK,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AllProfilesPingDispatchWorker>()
                .setConstraints(constraints)
                .build()
        )

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AllProfilesPingDispatchWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
        )
    }
}

class AllProfilesPingDispatchWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val channel = NotificationChannelType.CORE_TEST
            NotificationHelper.ensureNotificationChannel(
                applicationContext,
                channel.channelId,
                channel.channelNameRes,
                NotificationManager.IMPORTANCE_LOW
            )
            val notification = NotificationCompat.Builder(applicationContext, channel.channelId)
                .setSmallIcon(R.drawable.ic_stat_name)
                .setContentTitle(applicationContext.getString(R.string.app_name))
                .setContentText(applicationContext.getString(R.string.title_real_ping_all_server))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            setForeground(ForegroundInfo(DISPATCH_NOTIFICATION_ID, notification))

            val serviceIntent = Intent(applicationContext, AllProfilesPingService::class.java)
            ContextCompat.startForegroundService(applicationContext, serviceIntent)
            Result.success()
        } catch (error: Exception) {
            LogUtil.e("AristaVpn", "Failed to dispatch independent all-profile ping", error)
            Result.retry()
        }
    }

    private companion object {
        const val DISPATCH_NOTIFICATION_ID = 15
    }
}
