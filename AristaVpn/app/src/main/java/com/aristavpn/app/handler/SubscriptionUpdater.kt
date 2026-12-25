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

object SubscriptionUpdater {

    // -------------------------------------------------------------------------
    // Public API — the only methods external callers should ever use
    // -------------------------------------------------------------------------

    /**
     * Sync all subscription tasks with current settings.
     *
     * Startup/boot callers should use the default mode so existing periodic work is kept.
     * Use forceReschedule=true only when the next run time needs to be recalculated from
     * the latest persisted subscription state (for example after a manual refresh).
     * Call from: MainActivity.onCreate(), BootReceiver.onReceive().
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

        MmkvManager.decodeSubscriptions()
            .filter { it.subscription.autoUpdate && it.subscription.url.isNotEmpty() }
            .forEach { sub ->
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
        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        val rw = RemoteWorkManager.getInstance(context)
        if (!subItem.autoUpdate) {
            cancelOne(context, subId)
            LogUtil.d(AppConfig.TAG, "SubscriptionUpdater: cancelled task for ${subItem.remarks}")
            return
        }

        if (subItem.url.isEmpty()) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater: url isEmpty for ${subItem.remarks}, skip")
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
    // Selected subscription cycle
    // -------------------------------------------------------------------------

    private const val SELECTED_CYCLE_WORK_NAME = "selected_subscription_update_cycle"
    private const val KEY_SELECTED_CYCLE_ENABLED = "selected_subscription_cycle_enabled"
    private const val KEY_SELECTED_CYCLE_SUB_ID = "selected_subscription_cycle_sub_id"
    private const val KEY_SELECTED_CYCLE_INPUT_SUB_ID = "selectedCycleSubId"
    private const val SELECTED_CYCLE_INTERVAL_MINUTES = 15L

    fun isSelectedCycleEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false)

    fun selectedCycleSubscriptionId(): String =
        MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "").orEmpty()

    /**
     * Starts an immediate run and persists a unique 15-minute periodic cycle for one group.
     * This work is independent from the VPN service lifecycle.
     */
    fun startSelectedCycle(context: Context = AristaVpnApplication.application, subId: String) {
        if (subId.isBlank() || MmkvManager.decodeSubscription(subId)?.let { !it.enabled || it.url.isBlank() } != false) {
            LogUtil.w(AppConfig.TAG, "Selected subscription cycle cannot start for invalid subscription: $subId")
            return
        }
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, true)
        scheduleSelectedCycle(context, subId)
        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(
                AppConfig.MSG_SUB_UPDATE_START,
                false,
                listOf(subId),
                reconnectIfRunning = true
            )
        )
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle started for $subId")
    }

    /**
     * Rebinds an active cycle to the newly selected subscription. The previous update service
     * is stopped before the new subscription is submitted; no VPN start/stop action is issued.
     */
    fun onSelectedSubscriptionChanged(context: Context = AristaVpnApplication.application, subId: String) {
        if (!isSelectedCycleEnabled()) return
        if (subId.isBlank() || MmkvManager.decodeSubscription(subId)?.let { !it.enabled || it.url.isBlank() } != false) {
            stopSelectedCycle(context)
            return
        }
        if (selectedCycleSubscriptionId() == subId) return

        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_CANCEL, false)
        )
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)
        scheduleSelectedCycle(context, subId)
        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, false, listOf(subId))
        )
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle switched to $subId")
    }

    /**
     * Temporarily disables the experimental selected-subscription cycle.
     * Cancels persisted periodic work without stopping unrelated subscription updates
     * or changing the VPN service lifecycle.
     */
    fun disableSelectedCycle(context: Context = AristaVpnApplication.application) {
        RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle disabled")
    }

    fun stopSelectedCycle(context: Context = AristaVpnApplication.application) {
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
        RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_CANCEL, false)
        )
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle stopped")
    }

    private fun scheduleSelectedCycle(context: Context, subId: String) {
        val request = PeriodicWorkRequestBuilder<SelectedCycleTask>(
            SELECTED_CYCLE_INTERVAL_MINUTES,
            TimeUnit.MINUTES
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(KEY_SELECTED_CYCLE_INPUT_SUB_ID to subId))
            .setInitialDelay(SELECTED_CYCLE_INTERVAL_MINUTES, TimeUnit.MINUTES)
            .addTag(SELECTED_CYCLE_WORK_NAME)
            .build()

        RemoteWorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SELECTED_CYCLE_WORK_NAME,
            ExistingPeriodicWorkPolicy.REPLACE,
            request
        )
    }

    class SelectedCycleTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            val requestedSubId = inputData.getString(KEY_SELECTED_CYCLE_INPUT_SUB_ID)
                ?: return Result.success()
            if (!MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false) ||
                MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "") != requestedSubId
            ) {
                return Result.success()
            }

            val subscription = MmkvManager.decodeSubscription(requestedSubId)
                ?: return Result.success()
            if (!subscription.enabled || subscription.url.isBlank()) return Result.success()

            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_START,
                    false,
                    listOf(requestedSubId),
                    reconnectIfRunning = true
                )
            )
            return Result.success()
        }
    }

    // -------------------------------------------------------------------------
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

            updateLastUpdatedAndReschedule(applicationContext, subId)

            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, true, listOf(subId))
            )

            return Result.success()
        }
    }
}
