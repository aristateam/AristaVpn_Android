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

internal fun shouldRunSelectedSubscriptionPostUpdateActions(
    selectedOnly: Boolean,
    autoTestAfterUpdate: Boolean,
): Boolean = selectedOnly && autoTestAfterUpdate

internal fun shouldScheduleSubscriptionAutoUpdate(
    subscriptionId: String,
    selectedSubscriptionId: String,
    autoUpdate: Boolean,
    url: String,
): Boolean = autoUpdate && url.isNotBlank()

object SubscriptionUpdater {

    // -------------------------------------------------------------------------
    // Public API — the only methods external callers should ever use
    // -------------------------------------------------------------------------

    /**
     * Reconcile the independent 30-minute auto-update work for every enabled subscription.
     * Startup/boot callers keep each subscription's existing schedule.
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
        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        val rw = RemoteWorkManager.getInstance(context)

        // The subscriptions section uses one shared 30-minute auto-update policy.
        // Persist it so existing and newly imported subscriptions use the same setting.
        var settingsMigrated = false
        if (subItem.enabled && subItem.url.isNotBlank()) {
            if (!subItem.autoUpdate || subItem.updateInterval != SUBSCRIPTION_AUTO_INTERVAL_MINUTES) {
                subItem.autoUpdate = true
                subItem.updateInterval = SUBSCRIPTION_AUTO_INTERVAL_MINUTES
                MmkvManager.encodeSubscription(subId, subItem)
                settingsMigrated = true
            }
        }
        val workPolicy = if (settingsMigrated) {
            ExistingPeriodicWorkPolicy.REPLACE
        } else {
            existingWorkPolicy
        }

        if (!shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = subId,
                selectedSubscriptionId = "",
                autoUpdate = subItem.enabled && subItem.autoUpdate,
                url = subItem.url
            )
        ) {
            cancelOne(context, subId)
            LogUtil.d(
                AppConfig.TAG,
                "SubscriptionUpdater: cancelled disabled/invalid task for ${subItem.remarks}"
            )
            return
        }

        val intervalMinutes = SUBSCRIPTION_AUTO_INTERVAL_MINUTES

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
        if (workPolicy == ExistingPeriodicWorkPolicy.REPLACE && initialDelayMillis < 5000L) {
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
            workPolicy,
            request
        )

        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: scheduled [${subItem.remarks}] interval=${intervalMinutes}min " +
                    "initialDelay=${initialDelayMillis / 1000}s policy=$workPolicy"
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
    private const val SUBSCRIPTION_AUTO_INTERVAL_MINUTES = 30L

    fun isSelectedCycleEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false)

    /**
     * Disables only the explicit selected-subscription cycle. Standard/manual update paths
     * remain available and are reconciled separately.
     */
    fun disableSelectedCycle(context: Context = AristaVpnApplication.application) {
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
        RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
    }

    fun selectedCycleSubscriptionId(): String =
        MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "").orEmpty()

    /**
     * Starts an immediate update-and-test run, then repeats it every 15 minutes for exactly
     * the currently selected subscription. The scheduler itself does not start the VPN service;
     * after a successful batch, the subscription service applies the fastest tested profile.
     */
    fun startSelectedCycle(context: Context = AristaVpnApplication.application, subId: String) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        val subscription = MmkvManager.decodeSubscription(subId)
        if (subId.isBlank() || currentlySelectedId != subId ||
            subscription == null || !subscription.enabled || subscription.url.isBlank()
        ) {
            stopSelectedCycle(context)
            LogUtil.w(AppConfig.TAG, "Selected subscription cycle not started: invalid or stale subscription $subId")
            return
        }

        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, true)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)

        // Schedule only this selected subscription's 15-minute cycle. Do not reconcile all
        // standard subscription workers here: newly migrated workers could run immediately.
        scheduleSelectedCycle(context, subId)

        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(
                AppConfig.MSG_SUB_UPDATE_START,
                false,
                listOf(subId),
                selectedOnly = true
            )
        )
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle started for $subId (15-minute interval)")
    }

    /**
     * If the user changes subscriptions while the cycle is enabled, move the cycle to the
     * new selection, cancel the previous schedule, and immediately update/test only the new one.
     */
    fun onSelectedSubscriptionChanged(context: Context = AristaVpnApplication.application, subId: String) {
        val cycleWasEnabled = isSelectedCycleEnabled()
        val previousSubId = selectedCycleSubscriptionId()
        if (cycleWasEnabled && previousSubId == subId) {
            // Group refreshes must not restart the cycle or reschedule unrelated subscriptions.
            return
        }
        if (cycleWasEnabled) {
            RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
            if (previousSubId.isNotBlank()) {
                MessageHelper.sendMsg2SubscriptionService(
                    context,
                    SubscriptionUpdateMessage(
                        AppConfig.MSG_SUB_UPDATE_CANCEL_SELECTED_CYCLE,
                        false,
                        listOf(previousSubId),
                        selectedOnly = true
                    )
                )
            }

            val subscription = MmkvManager.decodeSubscription(subId)
            if (subId.isNotBlank() && subscription != null &&
                subscription.enabled && subscription.url.isNotBlank() &&
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() == subId
            ) {
                MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)
                scheduleSelectedCycle(context, subId)
                MessageHelper.sendMsg2SubscriptionService(
                    context,
                    SubscriptionUpdateMessage(
                        AppConfig.MSG_SUB_UPDATE_START,
                        false,
                        listOf(subId),
                        selectedOnly = true
                    )
                )
                LogUtil.i(AppConfig.TAG, "Selected subscription cycle moved from $previousSubId to $subId")
            } else {
                disableSelectedCycle(context)
                LogUtil.w(AppConfig.TAG, "Selected subscription cycle stopped: new selection is not updateable")
            }
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdater: selection changed to $subId")
    }

    fun stopSelectedCycle(context: Context = AristaVpnApplication.application) {
        val activeSubId = selectedCycleSubscriptionId()
        disableSelectedCycle(context)
        if (activeSubId.isNotBlank()) {
            MessageHelper.sendMsg2SubscriptionService(
                context,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_CANCEL_SELECTED_CYCLE,
                    false,
                    listOf(activeSubId),
                    selectedOnly = true
                )
            )
        }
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
            val currentlySelectedId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
            if (!MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false) ||
                MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "") != requestedSubId ||
                currentlySelectedId != requestedSubId
            ) {
                return Result.success()
            }

            val subscription = MmkvManager.decodeSubscription(requestedSubId)
                ?: return Result.success()
            if (!subscription.enabled || subscription.url.isBlank()) return Result.success()

            // Re-check the active selection immediately before dispatch. The service also
            // enforces selectedOnly, closing the race if the user switches at this point.
            if (MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != requestedSubId) {
                return Result.success()
            }

            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_START,
                    false,
                    listOf(requestedSubId),
                    selectedOnly = true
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

            val subscription = MmkvManager.decodeSubscription(subId)
            if (!shouldScheduleSubscriptionAutoUpdate(
                    subscriptionId = subId,
                    selectedSubscriptionId = "",
                    autoUpdate = subscription?.enabled == true && subscription.autoUpdate,
                    url = subscription?.url.orEmpty()
                )
            ) {
                cancelOne(applicationContext, subId)
                LogUtil.i(
                    AppConfig.TAG,
                    "SubscriptionUpdater: skipped disabled/invalid worker for $subId"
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
                    selectedOnly = false
                )
            )

            return Result.success()
        }
    }
}
