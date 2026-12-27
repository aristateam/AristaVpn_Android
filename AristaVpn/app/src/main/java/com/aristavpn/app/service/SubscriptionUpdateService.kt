package com.aristavpn.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.core.CoreNativeManager
import android.net.VpnService
import com.aristavpn.app.core.LauncherManager
import com.aristavpn.app.dto.RealPingEvent
import com.aristavpn.app.dto.SubscriptionUpdateResult
import com.aristavpn.app.dto.SubscriptionUpdateMessage
import com.aristavpn.app.dto.entities.SubscriptionCache
import com.aristavpn.app.enums.NotificationChannelType
import com.aristavpn.app.extension.serializable
import com.aristavpn.app.handler.AristaVpnConfigManager
import com.aristavpn.app.handler.AppLocaleManager
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SubscriptionUpdater
import com.aristavpn.app.handler.shouldRunSelectedSubscriptionPostUpdateActions
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.helper.NotificationHelper
import com.aristavpn.app.util.LogUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal fun hasSuccessfulSubscriptionUpdate(
    updateRequested: Boolean,
    result: SubscriptionUpdateResult,
): Boolean = updateRequested && result.successCount > 0 && result.configCount > 0

internal fun selectFastestSuccessfulServer(
    subscriptionGuids: List<String>,
    batchResults: Map<String, Long>,
): String? = subscriptionGuids.distinct().mapNotNull { guid ->
    batchResults[guid]?.takeIf { it > 0L }?.let { guid to it }
}.minByOrNull { it.second }?.first

internal fun sortServerGuidsByBatchResults(
    subscriptionGuids: List<String>,
    batchResults: Map<String, Long>,
): List<String> = subscriptionGuids.withIndex()
    .sortedWith(
        compareBy<IndexedValue<String>> {
            batchResults[it.value]?.takeIf { delay -> delay > 0L } ?: Long.MAX_VALUE
        }.thenBy { it.index }
    )
    .map { it.value }

internal fun resolveSubscriptionUpdateTargets(
    requestedSubIds: List<String>,
    currentlySelectedId: String,
    selectedOnly: Boolean,
): List<String> {
    val distinctRequested = requestedSubIds.filter { it.isNotBlank() }.distinct()
    if (!selectedOnly) return distinctRequested
    if (currentlySelectedId.isBlank()) return emptyList()
    return distinctRequested.filter { it == currentlySelectedId }
}

class SubscriptionUpdateService : Service() {

    override fun attachBaseContext(newBase: Context?) {
        super.attachBaseContext(newBase?.let(AppLocaleManager::localizedContext))
    }

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private val runningTasks = AtomicInteger(0)

    // manage active batch workers so each batch is independent and cancellable
    private val activeWorkers = ConcurrentHashMap<String, RealPingWorkerService>()
    private val selectedCycleWorkers = ConcurrentHashMap<String, RealPingWorkerService>()
    private val subscriptionMutexes = ConcurrentHashMap<String, Mutex>()
    @Volatile private var selectedCycleJob: Job? = null
    @Volatile private var selectedCycleSubId: String = ""

    private val updateSemaphore = Semaphore(2)

    override fun onCreate() {
        super.onCreate()
        CoreNativeManager.initCoreEnv(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService is being destroyed")
        val snapshot = activeWorkers.values.toList()
        snapshot.forEach { it.cancel() }
        activeWorkers.clear()
        selectedCycleWorkers.clear()
        selectedCycleJob?.cancel()
        serviceJob.cancel()
        NotificationHelper.stopForeground(this)
        NotificationHelper.cancel(NotificationChannelType.SUBSCRIPTION_UPDATE, this)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationHelper.startForeground(
            this,
            NotificationChannelType.SUBSCRIPTION_UPDATE,
            getString(R.string.title_pref_auto_update_subscription),
            getString(R.string.app_name)
        )
        val message = intent?.serializable<SubscriptionUpdateMessage>("content")
        val requestId = intent?.getStringExtra(MessageHelper.EXTRA_REQUEST_ID)
        if (message == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (message.key) {
            AppConfig.MSG_SUB_UPDATE_START -> handleUpdateStart(message, requestId, startId)
            AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }
            AppConfig.MSG_SUB_UPDATE_CANCEL_SELECTED_CYCLE -> {
                cancelSelectedCycle(message.subIds, startId)
            }

            else -> {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleUpdateStart(message: SubscriptionUpdateMessage, requestId: String?, startId: Int) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        val targetSubIds = resolveSubscriptionUpdateTargets(
            requestedSubIds = message.subIds,
            currentlySelectedId = currentlySelectedId,
            selectedOnly = message.selectedOnly
        )
        if (targetSubIds.isEmpty()) {
            LogUtil.w(
                AppConfig.TAG,
                "SubscriptionUpdateService: rejected empty or stale selected-only update request"
            )
            MessageHelper.sendMsg2UI(
                this,
                AppConfig.MSG_SUB_UPDATE_FINISH,
                "",
                requestId
            )
            if (runningTasks.get() == 0 && activeWorkers.isEmpty()) {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }
            return
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService starting update task for ${targetSubIds.size} subscriptions")

        if (message.selectedOnly) {
            val requestedCycleSubId = targetSubIds.singleOrNull().orEmpty()
            if (selectedCycleSubId == requestedCycleSubId && selectedCycleJob?.isActive == true) {
                LogUtil.i(AppConfig.TAG, "Skipping overlapping 15-minute cycle for $requestedCycleSubId")
                return
            }
            // A request for a different selected subscription supersedes the previous cycle.
            selectedCycleJob?.cancel()
            targetSubIds.forEach { subId ->
                selectedCycleWorkers.remove(subId)?.let { worker ->
                    activeWorkers.remove(subId, worker)
                    worker.cancel()
                }
            }
            selectedCycleSubId = requestedCycleSubId
        }

        runningTasks.incrementAndGet()
        val task = serviceScope.launch {
            try {
                updateSemaphore.withPermit {
                    targetSubIds.forEach { subId ->
                        val subscriptionMutex = subscriptionMutexes.computeIfAbsent(subId) { Mutex() }
                        subscriptionMutex.withLock {
                            val batchResults = updateSingle(subId, message.forcedUpdate, message.selectedOnly)
                            if (message.reconnectIfRunning && batchResults != null) {
                                reconnectToBestTestedServer(subId, batchResults)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService update failed", e)
            } finally {
                MessageHelper.sendMsg2UI(
                    this@SubscriptionUpdateService,
                    AppConfig.MSG_SUB_UPDATE_FINISH,
                    targetSubIds.singleOrNull().orEmpty(),
                    requestId
                )
                if (runningTasks.decrementAndGet() == 0 && activeWorkers.isEmpty()) {
                    NotificationHelper.stopForeground(this@SubscriptionUpdateService)
                    stopSelf(startId)
                }
            }
        }
        if (message.selectedOnly) {
            selectedCycleJob = task
            task.invokeOnCompletion {
                if (selectedCycleJob === task) {
                    selectedCycleJob = null
                    selectedCycleSubId = ""
                }
            }
        }
    }

    private fun cancelSelectedCycle(subIds: List<String>, startId: Int) {
        val requestedSubId = subIds.singleOrNull().orEmpty()
        if (requestedSubId.isNotBlank()) {
            selectedCycleWorkers.remove(requestedSubId)?.let { worker ->
                activeWorkers.remove(requestedSubId, worker)
                worker.cancel()
            }
        }
        if (requestedSubId.isBlank() || selectedCycleSubId == requestedSubId) {
            selectedCycleJob?.cancel()
            selectedCycleJob = null
            selectedCycleSubId = ""
        }
        if (runningTasks.get() == 0 && activeWorkers.isEmpty()) {
            NotificationHelper.stopForeground(this)
            stopSelf(startId)
        }
    }

    private suspend fun updateSingle(subId: String, forcedUpdate: Boolean, selectedOnly: Boolean): Map<String, Long>? {
        if (selectedOnly &&
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId
        ) {
            LogUtil.i(AppConfig.TAG, "Skipping update for stale selected subscription $subId")
            return null
        }

        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        if (!subItem.enabled || subItem.url.isEmpty()) {
            return null
        }

        val sub = SubscriptionCache(subId, subItem)

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Updating ${subItem.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_pref_auto_update_subscription,
            content = getString(R.string.subscription_update_updating, subItem.remarks)
        )

        val updateRequested =
            forcedUpdate || MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, true)
        val updateSucceeded = if (updateRequested) {
            val updateResult = AristaVpnConfigManager.updateConfigViaSub(sub)
            hasSuccessfulSubscriptionUpdate(updateRequested = true, result = updateResult)
        } else {
            false
        }

        // The selected cycle is an update -> test -> select pipeline. Testing old cached
        // profiles after a failed/skipped update would make stale data look like fresh success.
        if (selectedOnly && !updateSucceeded) {
            LogUtil.w(
                AppConfig.TAG,
                "Skipping Real Delay for $subId because subscription update did not succeed"
            )
            return null
        }

        // A selected-only request may become stale while the subscription URL is downloading.
        // Do not start a Real Delay batch for the old subscription after the user switches away.
        if (selectedOnly &&
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId
        ) {
            LogUtil.i(AppConfig.TAG, "Stopping stale selected-subscription cycle after update: $subId")
            return null
        }

        var batchResults: Map<String, Long>? = null
        if (shouldRunSelectedSubscriptionPostUpdateActions(
                selectedOnly = selectedOnly,
                autoTestAfterUpdate = MmkvManager.decodeSettingsBool(
                    AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true
                )
            )
        ) {
            batchResults = testSubscriptionServers(sub, selectedOnly)

            if (selectedOnly &&
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId
            ) {
                LogUtil.i(AppConfig.TAG, "Skipping post-test actions for stale selected subscription $subId")
                return null
            }

            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: removing invalid servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_del_invalid_config,
                    content = subItem.remarks
                )
                AristaVpnConfigManager.removeInvalidServer(subId)
            }
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: sorting servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_sort_by_test_results,
                    content = subItem.remarks
                )
                val currentGuids = MmkvManager.decodeServerList(subId)
                MmkvManager.encodeServerList(
                    sortServerGuidsByBatchResults(currentGuids, batchResults).toMutableList(),
                    subId
                )
            }

            // Automatic best-node switching belongs only to the explicit 15-minute Start cycle.
            if (selectedOnly) {
                selectBestTestedServerIfCurrentSubscription(subId, batchResults.orEmpty())
            }
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Finished ${subItem.remarks}")
        return batchResults
    }

    private fun reconnectToBestTestedServer(subId: String, batchResults: Map<String, Long>) {
        selectBestTestedServerIfCurrentSubscription(subId, batchResults)
    }

    /**
     * Applies the fastest successful Real Delay result for the currently selected subscription.
     * This is deliberately independent of the WorkManager scheduling implementation.
     */
    private fun selectBestTestedServerIfCurrentSubscription(
        subId: String,
        batchResults: Map<String, Long>,
    ) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (!SubscriptionUpdater.isSelectedCycleEnabled() ||
            SubscriptionUpdater.selectedCycleSubscriptionId() != subId ||
            currentlySelectedId != subId ||
            !MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)
        ) {
            LogUtil.i(AppConfig.TAG, "Skipping best-node selection: $subId is no longer selected")
            return
        }

        val currentSubscriptionGuids = MmkvManager.decodeServerList(subId)
        val bestGuid = selectFastestSuccessfulServer(
            subscriptionGuids = currentSubscriptionGuids.filter { MmkvManager.decodeServerConfig(it) != null },
            batchResults = batchResults,
        )

        if (bestGuid == null) {
            LogUtil.w(AppConfig.TAG, "No successful Real Delay result available for $subId; keeping current server")
            return
        }

        val currentGuid = MmkvManager.getSelectServer()
        if (currentGuid == bestGuid) {
            LogUtil.i(AppConfig.TAG, "Current server is already the fastest tested server for $subId")
            return
        }

        // Re-check selection immediately before applying, because the user may have switched
        // subscriptions while the test batch was running.
        if (MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId) {
            LogUtil.i(AppConfig.TAG, "Skipping stale best-node result for $subId")
            return
        }

        MmkvManager.setSelectServer(bestGuid)
        LogUtil.i(AppConfig.TAG, "Selected fastest tested server for $subId: $bestGuid")

        // Apply the selected profile through the daemon. If it is already running,
        // restart it; otherwise start the configured run mode after the best profile is saved.
        // Android requires the VPN permission to have been granted previously for background start.
        if (SettingsManager.isVpnMode() && VpnService.prepare(this) != null) {
            LogUtil.w(
                AppConfig.TAG,
                "Best node selected for $subId, but VPN permission is required before auto-connect"
            )
        } else {
            LauncherManager.restartServiceOrStart(this) {
                LauncherManager.startService(this, bestGuid)
            }
        }
    }

    private suspend fun testSubscriptionServers(
        sub: SubscriptionCache,
        selectedOnly: Boolean,
    ): Map<String, Long> {
        val subId = sub.guid
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: starting test phase for ${sub.subscription.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_real_ping_all_server,
            content = sub.subscription.remarks
        )

        val guids = MmkvManager.decodeServerList(subId)
        if (guids.isEmpty()) return emptyMap()

        // Each cycle owns its result set. MMKV remains a display cache only; it is not
        // consulted when selecting/sorting this batch, so manual tests cannot contaminate it.
        val batchResults = ConcurrentHashMap<String, Long>()
        val deferred = CompletableDeferred<Unit>()
            lateinit var worker: RealPingWorkerService
            worker = RealPingWorkerService(
                context = this,
                guids = guids,
                onEvent = { event ->
                    val selectionChanged = selectedOnly &&
                        MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId
                    if (selectionChanged) {
                        // Cancel the old batch as soon as its next result/progress event arrives.
                        // Complete the waiter explicitly because a cancelled worker emits no Finish event.
                        worker.cancel()
                        activeWorkers.remove(subId, worker)
                        selectedCycleWorkers.remove(subId, worker)
                        deferred.complete(Unit)
                    } else {
                        handleWorkerEvent(event, sub.subscription.remarks, batchResults) {
                            activeWorkers.remove(subId, worker)
                            selectedCycleWorkers.remove(subId, worker)
                            deferred.complete(Unit)
                        }
                    }
                }
            )
            activeWorkers[subId] = worker
            if (selectedOnly) selectedCycleWorkers[subId] = worker
            try {
                currentCoroutineContext().ensureActive()
                worker.start()
                deferred.await()
            } finally {
                activeWorkers.remove(subId, worker)
                selectedCycleWorkers.remove(subId, worker)
                if (!currentCoroutineContext().isActive) worker.cancel()
            }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: test phase finished for ${sub.subscription.remarks}")
        return batchResults.toMap()
    }

    private fun handleWorkerEvent(
        event: RealPingEvent,
        remarks: String,
        batchResults: ConcurrentHashMap<String, Long>,
        onWorkerDone: () -> Unit,
    ) {
        when (event) {
            is RealPingEvent.Progress -> {
                val notificationText = getString(
                    R.string.subscription_update_progress,
                    event.text,
                    remarks
                )
                showNotification(
                    context = this,
                    titleResId = R.string.title_real_ping_all_server,
                    content = notificationText
                )
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: ${event.text} in $remarks")
            }

            is RealPingEvent.Result -> {
                batchResults[event.guid] = event.delayMillis
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
            }

            is RealPingEvent.Finish -> {
                onWorkerDone()
            }
        }
    }

    private fun showNotification(context: Context, titleResId: Int, content: String) {
        NotificationHelper.notify(
            NotificationChannelType.SUBSCRIPTION_UPDATE,
            context,
            context.getString(titleResId),
            content
        )
    }
}
