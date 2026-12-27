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
    enabled: Boolean = true,
): Boolean =
    selectedSubscriptionId.isNotBlank() &&
        subscriptionId == selectedSubscriptionId &&
        enabled &&
        autoUpdate &&
        url.isNotBlank()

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
        val subItem = MmkvManager.decodeSubscription(subId) ?: run {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdater.updateLastUpdatedAndReschedule: SKIPPED subId=$subId reason=subscription record not found")
            return
        }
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
                url = subItem.url,
                enabled = subItem.enabled
            )
        ) {
            cancelOne(context, subId)
            val reason = when {
                !subItem.enabled -> "subscription is disabled"
                !subItem.autoUpdate -> "automatic subscription update is disabled"
                subItem.url.isBlank() -> "subscription URL is empty"
                selectedSubscriptionId != subId -> "subscription is not currently selected"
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
    // Selected subscription cycle
    // -------------------------------------------------------------------------

    private const val SELECTED_CYCLE_WORK_NAME = "selected_subscription_update_cycle"
    private const val KEY_SELECTED_CYCLE_ENABLED = "selected_subscription_cycle_enabled"
    private const val KEY_SELECTED_CYCLE_SUB_ID = "selected_subscription_cycle_sub_id"
    private const val KEY_SELECTED_CYCLE_RECONNECT_IF_RUNNING = "selected_subscription_cycle_reconnect_if_running"
    private const val KEY_SELECTED_CYCLE_INPUT_SUB_ID = "selectedCycleSubId"
    private const val SELECTED_CYCLE_INTERVAL_MINUTES = 15L

    fun isSelectedCycleEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false)

    /**
     * Permanently disables the experimental periodic selected-subscription cycle.
     * Kept separate from subscription update service cancellation so manual updates remain intact.
     */
    fun disableSelectedCycle(context: Context = AristaVpnApplication.application) {
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_RECONNECT_IF_RUNNING, false)
        RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
    }

    fun selectedCycleSubscriptionId(): String =
        MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "").orEmpty()

    /**
     * Persists a unique 15-minute periodic cycle for one selected subscription.
     * The initial update/test is performed by MainActivity before this method is called.
     */
    fun startSelectedCycle(
        context: Context = AristaVpnApplication.application,
        subId: String,
        reconnectIfRunning: Boolean = true
    ) {
        val subscription = MmkvManager.decodeSubscription(subId)
        if (subId.isBlank() || subscription == null || !subscription.enabled || subscription.url.isBlank()) {
            disableSelectedCycle(context)
            LogUtil.w(AppConfig.TAG, "Selected subscription cycle not started: invalid or disabled subscription")
            return
        }

        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, true)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_RECONNECT_IF_RUNNING, reconnectIfRunning)
        scheduleSelectedCycle(context, subId)
        LogUtil.i(
            AppConfig.TAG,
            "Selected subscription cycle started subId=$subId interval=${SELECTED_CYCLE_INTERVAL_MINUTES}min reconnectIfRunning=$reconnectIfRunning"
        )
    }

    /**
     * Rebinds an active cycle to the newly selected subscription. The UI stops the VPN
     * before changing groups; this method only updates the scheduled subscription target.
     */
    fun onSelectedSubscriptionChanged(context: Context = AristaVpnApplication.application, subId: String) {
        val cycleWasActive = isSelectedCycleEnabled()
        val previousCycleSubId = selectedCycleSubscriptionId()
        if (cycleWasActive) {
            if (previousCycleSubId == subId) {
                // App/UI initialization for the same selected subscription must preserve
                // the existing reconnect policy and simply ensure its schedule exists.
                val subscription = MmkvManager.decodeSubscription(subId)
                if (subscription != null && subscription.enabled && subscription.url.isNotBlank()) {
                    scheduleSelectedCycle(context, subId, ExistingPeriodicWorkPolicy.KEEP)
                    LogUtil.i(AppConfig.TAG, "Selected cycle schedule preserved subId=$subId policy=KEEP reason=same subscription reinitialized")
                } else {
                    disableSelectedCycle(context)
                }
            } else {
                // A user-selected subscription change is a hard stop for the old VPN
                // session. Rebind the cycle, but never let its next run start that VPN.
                startSelectedCycle(context, subId, reconnectIfRunning = false)
            }
        } else {
            disableSelectedCycle(context)
        }
        sync(context)
        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: selection changed to $subId; selected cycle rebound=$cycleWasActive"
        )
    }

    fun stopSelectedCycle(context: Context = AristaVpnApplication.application) {
        // Stop only the 15-minute automation. Do not stop the shared update service:
        // a 30-minute subscription update may be running independently.
        disableSelectedCycle(context)
        MessageHelper.sendMsg2SubscriptionService(
            context,
            SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_CYCLE_CANCEL, false)
        )
        LogUtil.i(AppConfig.TAG, "Selected subscription cycle stopped")
    }

    private fun scheduleSelectedCycle(
        context: Context,
        subId: String,
        policy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.REPLACE
    ) {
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
            policy,
            request
        )
        LogUtil.i(
            AppConfig.TAG,
            "Selected cycle scheduled subId=$subId interval=${SELECTED_CYCLE_INTERVAL_MINUTES}min initialDelay=${SELECTED_CYCLE_INTERVAL_MINUTES}min policy=$policy workName=$SELECTED_CYCLE_WORK_NAME"
        )
    }

    class SelectedCycleTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            val requestedSubId = inputData.getString(KEY_SELECTED_CYCLE_INPUT_SUB_ID)
                ?: run {
                    LogUtil.e(AppConfig.TAG, "SelectedCycleTask: ABORT reason=missing input subscription ID")
                    return Result.success()
                }
            val currentlySelectedId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
            val cycleEnabled = MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false)
            val storedCycleSubId = MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "").orEmpty()
            LogUtil.i(AppConfig.TAG, "SelectedCycleTask: START requestedSubId=$requestedSubId selectedSubId=$currentlySelectedId cycleSubId=$storedCycleSubId enabled=$cycleEnabled runAttempt=$runAttemptCount")
            if (!cycleEnabled || storedCycleSubId != requestedSubId || currentlySelectedId != requestedSubId) {
                LogUtil.w(AppConfig.TAG, "SelectedCycleTask: SKIPPED subId=$requestedSubId reason=cycle state mismatch enabled=$cycleEnabled cycleSubId=$storedCycleSubId selectedSubId=$currentlySelectedId")
                return Result.success()
            }

            val subscription = MmkvManager.decodeSubscription(requestedSubId)
                ?: run {
                    LogUtil.w(AppConfig.TAG, "SelectedCycleTask: SKIPPED subId=$requestedSubId reason=subscription record missing")
                    return Result.success()
                }
            if (!subscription.enabled || subscription.url.isBlank()) {
                LogUtil.w(AppConfig.TAG, "SelectedCycleTask: SKIPPED subId=$requestedSubId reason=subscription disabled or URL blank enabled=${subscription.enabled}")
                return Result.success()
            }

            LogUtil.i(AppConfig.TAG, "SelectedCycleTask: DISPATCH subId=$requestedSubId action=RealDelayOnly selectedOnly=true reconnectIfRunning=${MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_RECONNECT_IF_RUNNING, false)}")
            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_START,
                    false,
                    listOf(requestedSubId),
                    reconnectIfRunning = MmkvManager.decodeSettingsBool(
                        KEY_SELECTED_CYCLE_RECONNECT_IF_RUNNING,
                        false
                    ),
                    selectedOnly = true,
                    realDelayOnly = true
                )
            )
            LogUtil.i(AppConfig.TAG, "SelectedCycleTask: DISPATCHED subId=$requestedSubId result=service-start-requested")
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
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater.UpdateTask: START subId=$subId selectedSubId=${MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()} attempt=$runAttemptCount")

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
                    url = subscription?.url.orEmpty(),
                    enabled = subscription?.enabled == true
                )
            ) {
                cancelOne(applicationContext, subId)
                LogUtil.w(
                    AppConfig.TAG,
                    "SubscriptionUpdater.UpdateTask: SKIPPED subId=$subId selectedSubId=$selectedSubscriptionId reason=worker no longer eligible autoUpdate=${subscription?.autoUpdate} urlPresent=${!subscription?.url.isNullOrBlank()}"
                )
                return Result.success()
            }

            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater.UpdateTask: ELIGIBLE subId=$subId action=update-and-test forced=true")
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
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater.UpdateTask: DISPATCHED subId=$subId result=service-start-requested")

            return Result.success()
        }
    }
}
