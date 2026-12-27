package com.aristavpn.app.handler

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.workDataOf
import com.aristavpn.app.AristaVpnApplication
import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.SubscriptionUpdateMessage
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.util.LogUtil
import java.util.concurrent.TimeUnit

internal fun shouldScheduleSubscriptionAutoUpdate(
    subscriptionId: String,
    selectedSubscriptionId: String,
    autoUpdate: Boolean,
    url: String,
): Boolean =
    selectedSubscriptionId.isNotBlank() &&
        subscriptionId == selectedSubscriptionId &&
        autoUpdate &&
        url.isNotEmpty()

object SubscriptionUpdater {

    // -------------------------------------------------------------------------
    // Public API — the only methods external callers should ever use
    // -------------------------------------------------------------------------

    /**
     * Reconcile periodic work against the currently selected subscription.
     * Any previously scheduled work for a non-selected subscription is cancelled.
     * Startup/boot callers keep the selected subscription's existing schedule.
     */
    fun sync(
        context: Context = AristaVpnApplication.application,
        forceReschedule: Boolean = false
    ) {
        val existingWorkPolicy =
            if (forceReschedule) {
                ExistingPeriodicWorkPolicy.REPLACE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }

        MmkvManager.decodeSubscriptions().forEach { sub ->
            scheduleOne(
                context = context,
                subId = sub.guid,
                existingWorkPolicy = existingWorkPolicy
            )
        }
        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: sync complete forceReschedule=$forceReschedule"
        )
    }

    /**
     * Sync a single subscription's task.
     * Call from: SubEditActivity after saving, after a manual update (to reset the timer).
     */
    fun syncOne(context: Context = AristaVpnApplication.application, subId: String) {
        scheduleOne(
            context = context,
            subId = subId,
            existingWorkPolicy = ExistingPeriodicWorkPolicy.REPLACE
        )
    }

    /**
     * Cancel the auto-update task for a single subscription.
     * Call from: when a subscription is deleted.
     */
    fun cancelOne(context: Context = AristaVpnApplication.application, subId: String) {
        RemoteWorkManager.getInstance(context)
            .cancelUniqueWork(taskName(subId))
    }

    /**
     * Update the last updated timestamp and reschedule the task.
     * This is used to reset the periodic timer and prevent rapid rescheduling loops.
     */
    fun updateLastUpdatedAndReschedule(context: Context = AristaVpnApplication.application, subId: String) {
        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        subItem.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(subId, subItem)
        syncOne(context, subId)
    }

    // -------------------------------------------------------------------------
    // Internal scheduling logic
    // -------------------------------------------------------------------------

    private fun taskName(subId: String) = "${AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME}_$subId"

    private fun scheduleOne(
        context: Context,
        subId: String,
        existingWorkPolicy: ExistingPeriodicWorkPolicy
    ) {
        val subItem = MmkvManager.decodeSubscription(subId) ?: run {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdater.scheduleOne: SKIPPED subId=$subId reason=subscription record not found")
            return
        }
        val rw = RemoteWorkManager.getInstance(context)
        val selectedSubscriptionId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (!shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = subId,
                selectedSubscriptionId = selectedSubscriptionId,
                autoUpdate = subItem.autoUpdate,
                url = subItem.url
            )
        ) {
            cancelOne(context, subId)
            val reason = when {
                selectedSubscriptionId != subId -> "subscription is not currently selected"
                !subItem.autoUpdate -> "automatic subscription update is disabled"
                subItem.url.isBlank() -> "subscription URL is empty"
                else -> "subscription does not meet scheduling requirements"
            }
            LogUtil.w(
                AppConfig.TAG,
                "SubscriptionUpdater.scheduleOne: 30-minute auto-update NOT SCHEDULED sub=${subItem.remarks} subId=$subId reason=$reason"
            )
            return
        }

        val intervalMinutes = maxOf(
            AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES,
            subItem.updateInterval
        )

        // Base initial delay on the last successful update time persisted in subscription.
        val lastUpdated = subItem.lastUpdated
        val intervalMillis = intervalMinutes * 60 * 1000L
        val now = System.currentTimeMillis()
        var initialDelayMillis = if (lastUpdated <= 0L) {
            // Stagger the first AristaPanel fetches across the interval so the 40 built-in
            // subscriptions do not all download at once on first launch.
            if (subId.startsWith("aristapanel_")) {
                val staggerWindow = (intervalMinutes - 1L).coerceAtLeast(1L).toInt()
                ((subId.hashCode() and Int.MAX_VALUE) % staggerWindow + 1) * 60_000L
            } else {
                0L
            }
        } else {
            maxOf(0L, lastUpdated + intervalMillis - now)
        }

        // Add a small floor to initial delay to prevent rapid rescheduling loops.
        if (existingWorkPolicy == ExistingPeriodicWorkPolicy.REPLACE && initialDelayMillis < 5000L) {
            initialDelayMillis = 5000L
        }

        val request = PeriodicWorkRequestBuilder<UpdateTask>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(KEY_SUB_ID to subId))
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .addTag(AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME)
            .build()

        rw.enqueueUniquePeriodicWork(
            taskName(subId),
            existingWorkPolicy,
            request
        )

        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: scheduled [${subItem.remarks}] interval=${intervalMinutes}min " +
                    "initialDelay=${initialDelayMillis / 1000}s policy=$existingWorkPolicy"
        )
    }

    // -------------------------------------------------------------------------
    // Compatibility facade: selected-cycle ownership and scheduling live in SubscriptionUpdateService.
    fun isSelectedCycleEnabled(): Boolean =
        com.aristavpn.app.service.SubscriptionUpdateService.isSelectedCycleEnabled()

    fun disableSelectedCycle(context: Context = AristaVpnApplication.application) =
        com.aristavpn.app.service.SubscriptionUpdateService.disableSelectedCycle(context)

    fun selectedCycleSubscriptionId(): String =
        com.aristavpn.app.service.SubscriptionUpdateService.selectedCycleSubscriptionId()

    fun startSelectedCycle(context: Context = AristaVpnApplication.application, subId: String) =
        com.aristavpn.app.service.SubscriptionUpdateService.startSelectedCycle(context, subId)

    fun onSelectedSubscriptionChanged(context: Context = AristaVpnApplication.application, subId: String) =
        com.aristavpn.app.service.SubscriptionUpdateService.onSelectedSubscriptionChanged(context, subId)

    fun stopSelectedCycle(context: Context = AristaVpnApplication.application) =
        com.aristavpn.app.service.SubscriptionUpdateService.stopSelectedCycle(context)

    // Worker
    // -------------------------------------------------------------------------

    private const val KEY_SUB_ID = "subId"

    class UpdateTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {

        @SuppressLint("MissingPermission")
        override suspend fun doWork(): Result {
            val subId = inputData.getString(KEY_SUB_ID)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater update starting via Service: $subId")

            if (subId.isNullOrEmpty()) {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdater: missing subId in worker input")
                return Result.success()
            }

            val selectedSubscriptionId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
            val subscription = MmkvManager.decodeSubscription(subId)
            if (!shouldScheduleSubscriptionAutoUpdate(
                    subscriptionId = subId,
                    selectedSubscriptionId = selectedSubscriptionId,
                    autoUpdate = subscription?.autoUpdate == true,
                    url = subscription?.url.orEmpty()
                )
            ) {
                cancelOne(applicationContext, subId)
                LogUtil.i(
                    AppConfig.TAG,
                    "SubscriptionUpdater: skipped stale/non-selected worker for $subId"
                )
                return Result.success()
            }

            updateLastUpdatedAndReschedule(applicationContext, subId)

            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_START,
                    true,
                    listOf(subId),
                    selectedOnly = true
                )
            )

            return Result.success()
        }
    }
}
