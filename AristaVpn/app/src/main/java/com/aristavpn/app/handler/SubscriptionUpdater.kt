package com.aristavpn.app.handler

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.ContextCompat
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
import com.aristavpn.app.util.DiagnosticLogger
import java.util.concurrent.TimeUnit

internal fun shouldScheduleSubscriptionAutoUpdate(
    subscriptionId: String,
    selectedSubscriptionId: String,
    autoUpdate: Boolean,
    url: String,
    enabled: Boolean = true,
): Boolean =
    enabled &&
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

        val selectedId = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        val subscriptions = MmkvManager.decodeSubscriptions()
        DiagnosticLogger.record("SCHEDULER", "sync begin selectedSubId=$selectedId subscriptions=${subscriptions.size} forceReschedule=$forceReschedule policy=$existingWorkPolicy")
        subscriptions.forEach { sub ->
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
        DiagnosticLogger.record("SCHEDULER", "sync complete selectedSubId=$selectedId")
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
        DiagnosticLogger.record("SCHEDULER", "cancel unique work requested subId=$subId workName=${taskName(subId)}")
        val cancellation = RemoteWorkManager.getInstance(context).cancelUniqueWork(taskName(subId))
        cancellation.addListener({
            try {
                cancellation.get()
                DiagnosticLogger.record("SCHEDULER", "cancel unique work completed subId=$subId workName=${taskName(subId)}")
            } catch (error: Exception) {
                DiagnosticLogger.failure("SCHEDULER", "cancel unique work failed subId=$subId workName=${taskName(subId)}", error)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Update the last updated timestamp and reschedule the task.
     * This is used to reset the periodic timer and prevent rapid rescheduling loops.
     */
    fun updateLastUpdatedAndReschedule(context: Context = AristaVpnApplication.application, subId: String) {
        val subItem = MmkvManager.decodeSubscription(subId)
        if (subItem == null) {
            DiagnosticLogger.warning("SCHEDULER", "timer reset skipped subId=$subId reason=subscription_record_missing")
            return
        }
        subItem.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(subId, subItem)
        DiagnosticLogger.record("SCHEDULER", "timer reset subId=$subId lastUpdated=${subItem.lastUpdated} configuredIntervalMin=${subItem.updateInterval}")
        syncOne(context, subId)
    }

    private const val SELECTED_CYCLE_WORK_NAME = "selected_subscription_update_cycle"
    private const val KEY_SELECTED_CYCLE_ENABLED = "selected_subscription_cycle_enabled"
    private const val KEY_SELECTED_CYCLE_SUB_ID = "selected_subscription_cycle_sub_id"
    private const val KEY_SELECTED_CYCLE_INPUT_SUB_ID = "selectedCycleSubId"
    private const val SELECTED_CYCLE_INTERVAL_MINUTES = 15L

    fun isSelectedCycleEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_SELECTED_CYCLE_ENABLED, false)

    fun selectedCycleSubscriptionId(): String =
        MmkvManager.decodeSettingsString(KEY_SELECTED_CYCLE_SUB_ID, "").orEmpty()

    fun startSelectedCycle(
        context: Context = AristaVpnApplication.application,
        subId: String
    ) {
        val selectedId = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        val subscription = MmkvManager.decodeSubscription(subId)
        if (subId.isBlank() || selectedId != subId || subscription == null ||
            !subscription.enabled || subscription.url.isBlank()
        ) {
            DiagnosticLogger.warning("SCHEDULER", "15-minute cycle start rejected subId=$subId selectedSubId=$selectedId reason=subscription_not_eligible")
            stopSelectedCycle(context)
            return
        }

        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, true)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, subId)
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

        val operation = RemoteWorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SELECTED_CYCLE_WORK_NAME,
            ExistingPeriodicWorkPolicy.REPLACE,
            request
        )
        DiagnosticLogger.record("SCHEDULER", "15-minute selected-subscription cycle start requested subId=$subId intervalMin=$SELECTED_CYCLE_INTERVAL_MINUTES")
        operation.addListener({
            try {
                operation.get()
                DiagnosticLogger.record("SCHEDULER", "WorkManager confirmed 15-minute cycle subId=$subId")
            } catch (error: Exception) {
                MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
                MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
                DiagnosticLogger.failure("SCHEDULER", "15-minute cycle enqueue failed subId=$subId", error)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stopSelectedCycle(context: Context = AristaVpnApplication.application) {
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_ENABLED, false)
        MmkvManager.encodeSettings(KEY_SELECTED_CYCLE_SUB_ID, "")
        val operation = RemoteWorkManager.getInstance(context).cancelUniqueWork(SELECTED_CYCLE_WORK_NAME)
        DiagnosticLogger.record("SCHEDULER", "15-minute selected-subscription cycle stop requested")
        operation.addListener({
            try {
                operation.get()
                DiagnosticLogger.record("SCHEDULER", "15-minute selected-subscription cycle cancellation confirmed")
            } catch (error: Exception) {
                DiagnosticLogger.failure("SCHEDULER", "15-minute cycle cancellation failed", error)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    class SelectedCycleTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            val subId = inputData.getString(KEY_SELECTED_CYCLE_INPUT_SUB_ID).orEmpty()
            val selectedId = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
            val activeSubId = selectedCycleSubscriptionId()
            val subscription = MmkvManager.decodeSubscription(subId)
            if (!isSelectedCycleEnabled() || subId.isBlank() || activeSubId != subId ||
                selectedId != subId || subscription == null || !subscription.enabled ||
                subscription.url.isBlank()
            ) {
                DiagnosticLogger.warning("SCHEDULER", "15-minute cycle worker skipped subId=$subId activeSubId=$activeSubId selectedSubId=$selectedId reason=cycle_or_subscription_not_active")
                return Result.success()
            }

            DiagnosticLogger.record("SCHEDULER", "15-minute cycle dispatching existing subscription update and Real Delay pipeline subId=$subId")
            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    key = AppConfig.MSG_SUB_UPDATE_START,
                    forcedUpdate = false,
                    subIds = listOf(subId),
                    selectedOnly = true
                )
            )
            return Result.success()
        }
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
        val subItem = MmkvManager.decodeSubscription(subId)
        if (subItem == null) {
            DiagnosticLogger.warning("SCHEDULER", "schedule skipped subId=$subId reason=subscription_record_missing")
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
            val reason = when {
                selectedSubscriptionId.isBlank() -> "no_subscription_selected"
                subId != selectedSubscriptionId -> "not_selected"
                !subItem.enabled -> "subscription_disabled"
                !subItem.autoUpdate -> "auto_update_disabled"
                subItem.url.isEmpty() -> "subscription_url_empty"
                else -> "unknown_schedule_gate"
            }
            DiagnosticLogger.record("SCHEDULER", "schedule cancelled subId=$subId name=${subItem.remarks} reason=$reason enabled=${subItem.enabled} autoUpdate=${subItem.autoUpdate} urlPresent=${subItem.url.isNotEmpty()} selectedSubId=$selectedSubscriptionId")
            cancelOne(context, subId)
            LogUtil.d(
                AppConfig.TAG,
                "SubscriptionUpdater: cancelled non-selected/disabled task for ${subItem.remarks}"
            )
            return
        }

        val intervalMinutes = maxOf(
            AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES,
            subItem.updateInterval
        )
        DiagnosticLogger.record("SCHEDULER", "schedule eligible subId=$subId name=${subItem.remarks} enabled=${subItem.enabled} configuredIntervalMin=${subItem.updateInterval} effectiveIntervalMin=$intervalMinutes minimumIntervalMin=${AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES} lastUpdated=${subItem.lastUpdated} selectedSubId=$selectedSubscriptionId")
        if (!subItem.enabled) {
            DiagnosticLogger.warning("SCHEDULER", "subscription is disabled but current scheduler eligibility predicate does not check enabled; worker may dispatch and SubscriptionUpdateService will skip it")
        }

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

        try {
            val enqueueOperation = rw.enqueueUniquePeriodicWork(
                taskName(subId),
                existingWorkPolicy,
                request
            )
            DiagnosticLogger.record("SCHEDULER", "periodic work enqueue request submitted subId=$subId workName=${taskName(subId)}")
            enqueueOperation.addListener({
                try {
                    enqueueOperation.get()
                    DiagnosticLogger.record("SCHEDULER", "WorkManager confirmed periodic work enqueue subId=$subId workName=${taskName(subId)}")
                } catch (error: Exception) {
                    DiagnosticLogger.failure("SCHEDULER", "WorkManager rejected periodic work enqueue subId=$subId workName=${taskName(subId)}", error)
                }
            }, ContextCompat.getMainExecutor(context))
        } catch (error: Exception) {
            DiagnosticLogger.failure("SCHEDULER", "periodic work enqueue threw subId=$subId workName=${taskName(subId)}", error)
            throw error
        }

        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: scheduled [${subItem.remarks}] interval=${intervalMinutes}min " +
                    "initialDelay=${initialDelayMillis / 1000}s policy=$existingWorkPolicy"
        )
        DiagnosticLogger.record("SCHEDULER", "periodic work request configured subId=$subId name=${subItem.remarks} intervalMin=$intervalMinutes initialDelayMs=$initialDelayMillis networkConstraint=CONNECTED policy=$existingWorkPolicy; awaiting WorkManager confirmation and runtime constraints")
    }

    // -------------------------------------------------------------------------
    // Legacy cleanup
    // -------------------------------------------------------------------------

    // Keep these legacy identifiers only to cancel work and clear settings left by
    // installations that ran the experimental 15-minute selected-subscription cycle.
    private const val LEGACY_SELECTED_CYCLE_WORK_NAME = "selected_subscription_update_cycle"
    private const val LEGACY_SELECTED_CYCLE_ENABLED_KEY = "selected_subscription_cycle_enabled"
    private const val LEGACY_SELECTED_CYCLE_SUB_ID_KEY = "selected_subscription_cycle_sub_id"

    fun clearLegacySelectedCycle(context: Context = AristaVpnApplication.application) {
        MmkvManager.encodeSettings(LEGACY_SELECTED_CYCLE_ENABLED_KEY, false)
        MmkvManager.encodeSettings(LEGACY_SELECTED_CYCLE_SUB_ID_KEY, "")
        DiagnosticLogger.record("SCHEDULER", "legacy 15-minute selected-subscription cycle cancellation requested workName=$LEGACY_SELECTED_CYCLE_WORK_NAME")
        val cancellation = RemoteWorkManager.getInstance(context).cancelUniqueWork(LEGACY_SELECTED_CYCLE_WORK_NAME)
        cancellation.addListener({
            try {
                cancellation.get()
                DiagnosticLogger.record("SCHEDULER", "legacy 15-minute selected-subscription cycle cancellation confirmed workName=$LEGACY_SELECTED_CYCLE_WORK_NAME")
            } catch (error: Exception) {
                DiagnosticLogger.failure("SCHEDULER", "legacy selected-subscription cycle cancellation failed workName=$LEGACY_SELECTED_CYCLE_WORK_NAME", error)
            }
        }, ContextCompat.getMainExecutor(context))
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdater: cleared legacy selected-subscription cycle")
    }

    /**
     * Reconcile standard auto-update work after the selected subscription changes.
     * The experimental 15-minute cycle is no longer part of this flow.
     */
    fun onSelectedSubscriptionChanged(context: Context = AristaVpnApplication.application, subId: String) {
        sync(context)
        if (isSelectedCycleEnabled()) {
            startSelectedCycle(context, subId)
            DiagnosticLogger.record("SCHEDULER", "15-minute cycle rebound to newly selected subscription subId=$subId")
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdater: auto-update selection changed to $subId")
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
            DiagnosticLogger.record("SCHEDULER", "UpdateTask.doWork started inputSubId=$subId runAttemptCount=$runAttemptCount")
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater update starting via Service: $subId")

            if (subId.isNullOrEmpty()) {
                DiagnosticLogger.warning("SCHEDULER", "UpdateTask stopped reason=missing_subscription_id")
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
                val reason = when {
                    selectedSubscriptionId.isBlank() -> "no_subscription_selected"
                    selectedSubscriptionId != subId -> "selected_subscription_changed"
                    subscription == null -> "subscription_record_missing"
                    subscription == null -> "subscription_record_missing"
                    !subscription.enabled -> "subscription_disabled"
                    subscription.autoUpdate.not() -> "auto_update_disabled"
                    subscription.url.isEmpty() -> "subscription_url_empty"
                    else -> "schedule_gate_rejected"
                }
                DiagnosticLogger.warning("SCHEDULER", "UpdateTask skipped subId=$subId reason=$reason selectedSubId=$selectedSubscriptionId")
                cancelOne(applicationContext, subId)
                LogUtil.i(
                    AppConfig.TAG,
                    "SubscriptionUpdater: skipped stale/non-selected worker for $subId"
                )
                return Result.success()
            }

            DiagnosticLogger.record("SCHEDULER", "UpdateTask eligible subId=$subId; resetting next timer before dispatching update service")
            updateLastUpdatedAndReschedule(applicationContext, subId)

            DiagnosticLogger.record("SCHEDULER", "dispatching selected-only subscription update request subId=$subId forcedUpdate=true")
            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(
                    AppConfig.MSG_SUB_UPDATE_START,
                    true,
                    listOf(subId),
                    selectedOnly = true
                )
            )
            DiagnosticLogger.record("SCHEDULER", "UpdateTask dispatched update request subId=$subId; worker finished (service work continues asynchronously)")

            return Result.success()
        }
    }
}
