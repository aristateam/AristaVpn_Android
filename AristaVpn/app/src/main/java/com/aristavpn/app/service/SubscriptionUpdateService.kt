package com.aristavpn.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.core.CoreNativeManager
import com.aristavpn.app.dto.RealPingEvent
import com.aristavpn.app.dto.SubscriptionUpdateMessage
import com.aristavpn.app.dto.entities.SubscriptionCache
import com.aristavpn.app.enums.NotificationChannelType
import com.aristavpn.app.extension.serializable
import com.aristavpn.app.handler.AristaVpnConfigManager
import com.aristavpn.app.handler.AppLocaleManager
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SubscriptionUpdater
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.helper.NotificationHelper
import com.aristavpn.app.util.LogUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
    private val activeWorkers = Collections.synchronizedList(mutableListOf<RealPingWorkerService>())
    private val activeCycleWorkers = Collections.synchronizedList(mutableListOf<RealPingWorkerService>())
    private val activeCycleCompletions = ConcurrentHashMap<RealPingWorkerService, () -> Unit>()
    private val subscriptionMutexes = ConcurrentHashMap<String, Mutex>()

    private val updateSemaphore = Semaphore(2)

    override fun onCreate() {
        super.onCreate()
        CoreNativeManager.initCoreEnv(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService is being destroyed")
        val snapshot = ArrayList(activeWorkers)
        snapshot.forEach { it.cancel() }
        activeWorkers.clear()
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
            AppConfig.MSG_SUB_UPDATE_START -> handleUpdateStart(message, requestId)
            AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }

            AppConfig.MSG_SUB_UPDATE_CYCLE_CANCEL -> {
                ArrayList(activeCycleWorkers).forEach { worker ->
                    worker.cancel()
                    activeCycleCompletions.remove(worker)?.invoke()
                }
                if (runningTasks.get() == 0 && activeWorkers.isEmpty()) {
                    NotificationHelper.stopForeground(this)
                    stopSelf(startId)
                }
            }

            else -> {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleUpdateStart(message: SubscriptionUpdateMessage, requestId: String?) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        // A periodic Real Delay cycle is strictly bound to the active selected
        // subscription. Enforce this here even if a caller accidentally omits
        // selectedOnly or supplies a broader subscription list.
        val targetSubIds = if (message.realDelayOnly) {
            val cycleSubId = SubscriptionUpdater.selectedCycleSubscriptionId()
            if (
                SubscriptionUpdater.isSelectedCycleEnabled() &&
                currentlySelectedId.isNotBlank() &&
                cycleSubId == currentlySelectedId &&
                message.subIds.contains(currentlySelectedId)
            ) {
                listOf(currentlySelectedId)
            } else {
                emptyList()
            }
        } else {
            resolveSubscriptionUpdateTargets(
                requestedSubIds = message.subIds,
                currentlySelectedId = currentlySelectedId,
                selectedOnly = message.selectedOnly
            )
        }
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
            NotificationHelper.stopForeground(this)
            stopSelf()
            return
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService starting update task for ${targetSubIds.size} subscriptions")

        runningTasks.incrementAndGet()
        serviceScope.launch {
            try {
                updateSemaphore.withPermit {
                    targetSubIds.forEach { subId ->
                        val subscriptionMutex = subscriptionMutexes.computeIfAbsent(subId) { Mutex() }
                        if (message.realDelayOnly) {
                            // The 15-minute cycle is a dedicated test/select pass. It must not
                            // enter the 30-minute subscription update pipeline or its cleanup/sort stages.
                            if (!subscriptionMutex.tryLock()) {
                                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: skipped overlapping 15-minute Real Delay cycle subId=$subId")
                                return@forEach
                            }
                            try {
                                val subItem = MmkvManager.decodeSubscription(subId)
                                if (subItem == null || !subItem.enabled || subItem.url.isBlank()) {
                                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: skipped Real Delay cycle for invalid subscription subId=$subId")
                                } else if (!SubscriptionUpdater.isSelectedCycleEnabled() ||
                                    SubscriptionUpdater.selectedCycleSubscriptionId() != subId
                                ) {
                                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: skipped inactive or stale 15-minute cycle subId=$subId")
                                } else if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)) {
                                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: skipped 15-minute Real Delay cycle because auto-test setting is OFF")
                                } else {
                                    testSubscriptionServers(SubscriptionCache(subId, subItem), cycleOnly = true)
                                    // Always select the best result after the periodic test.
                                    // reconnectIfRunning controls only whether an active VPN is restarted.
                                    reconnectToBestTestedServer(
                                        subId,
                                        allowSelectionWhenVpnStopped = true,
                                        reconnectIfRunning = message.reconnectIfRunning
                                    )
                                }
                            } finally {
                                subscriptionMutex.unlock()
                            }
                        } else {
                            subscriptionMutex.withLock {
                                updateSingle(subId, message.forcedUpdate)
                                if (message.reconnectIfRunning) {
                                    reconnectToBestTestedServer(subId)
                                }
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
                    stopSelf()
                }
            }
        }
    }

    private suspend fun updateSingle(subId: String, forcedUpdate: Boolean) {
        val subItem = MmkvManager.decodeSubscription(subId) ?: run {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED subId=$subId reason=subscription record not found")
            return
        }
        if (!subItem.enabled || subItem.url.isEmpty()) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED sub=${subItem.remarks} subId=$subId reason=subscription disabled or URL empty")
            return
        }

        val sub = SubscriptionCache(subId, subItem)

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START sub=${subItem.remarks} subId=$subId")
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Updating ${subItem.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_pref_auto_update_subscription,
            content = getString(R.string.subscription_update_updating, subItem.remarks)
        )

        if (forcedUpdate || MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, true)) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=Update subscription sub=${subItem.remarks} subId=$subId")
            val updateResult = AristaVpnConfigManager.updateConfigViaSub(sub)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FINISH stage=Update subscription sub=${subItem.remarks} subId=$subId configs=${updateResult.configCount} success=${updateResult.successCount} failures=${updateResult.failureCount} skipped=${updateResult.skipCount}")
        } else {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED stage=Update subscription sub=${subItem.remarks} reason=setting is OFF")
        }

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=Real Delay test sub=${subItem.remarks} subId=$subId")
            testSubscriptionServers(sub)

            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=remove invalid configs sub=${subItem.remarks} subId=$subId")
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: removing invalid servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_del_invalid_config,
                    content = subItem.remarks
                )
                AristaVpnConfigManager.removeInvalidServer(subId)
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FINISH stage=remove invalid configs sub=${subItem.remarks} subId=$subId")
            }
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=auto sort sub=${subItem.remarks} subId=$subId")
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: sorting servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_sort_by_test_results,
                    content = subItem.remarks
                )
                AristaVpnConfigManager.sortByTestResultsForSub(subId)
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FINISH stage=auto sort sub=${subItem.remarks} subId=$subId")
            }
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FINISHED sub=${subItem.remarks} subId=$subId")
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Finished ${subItem.remarks}")
    }

    private suspend fun reconnectToBestTestedServer(
        subId: String,
        allowSelectionWhenVpnStopped: Boolean = false,
        reconnectIfRunning: Boolean = true
    ) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (!SubscriptionUpdater.isSelectedCycleEnabled() ||
            SubscriptionUpdater.selectedCycleSubscriptionId() != subId ||
            currentlySelectedId != subId ||
            !MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)
        ) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=selected-cycle disabled, subscription not selected, or auto-test setting OFF")
            return
        }

        // Preserve the existing non-cycle behavior: those callers still require a running VPN
        // before changing the selected server. The 15-minute cycle can select while VPN is off.
        if (!allowSelectionWhenVpnStopped) {
            val coreRunningResult = CompletableDeferred<Boolean>()
            MessageHelper.sendMsg2ServiceForResult(
                this,
                AppConfig.MSG_STATE_QUERY_RUNNING,
                ""
            ) { handled -> coreRunningResult.complete(handled) }
            val coreIsRunning = withTimeoutOrNull(3_000L) { coreRunningResult.await() } ?: false
            if (!coreIsRunning) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=VPN core is not running")
                return
            }
        }

        val bestGuid = MmkvManager.decodeServerList(subId).mapNotNull { guid ->
            MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            val delayMillis = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
            if (delayMillis > 0L) guid to delayMillis else null
        }.minByOrNull { it.second }?.first ?: run {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=no successful positive Real Delay result")
            return
        }

        if (MmkvManager.getSelectServer() == bestGuid) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: no change subId=$subId nodeGuid=$bestGuid reason=best node already selected")
            return
        }

        // Persist the best node independently of VPN connection state.
        MmkvManager.setSelectServer(bestGuid)
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: selected best tested node subId=$subId nodeGuid=$bestGuid")
        LogUtil.i(AppConfig.TAG, "Subscription cycle selected a faster server for $subId: $bestGuid")

        if (!reconnectIfRunning) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: selection saved without reconnect subId=$subId")
            return
        }

        // For the 15-minute cycle, check VPN state only after selecting the best node.
        // Never start the VPN if it was already stopped.
        if (allowSelectionWhenVpnStopped) {
            val coreRunningResult = CompletableDeferred<Boolean>()
            MessageHelper.sendMsg2ServiceForResult(
                this,
                AppConfig.MSG_STATE_QUERY_RUNNING,
                ""
            ) { handled -> coreRunningResult.complete(handled) }
            val coreIsRunning = withTimeoutOrNull(3_000L) { coreRunningResult.await() } ?: false
            if (!coreIsRunning) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: best node saved; VPN remains stopped subId=$subId")
                return
            }
        }

        MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RESTART, "")
    }

    private suspend fun testSubscriptionServers(sub: SubscriptionCache, cycleOnly: Boolean = false) {
        val subId = sub.guid
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: starting test phase for ${sub.subscription.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_real_ping_all_server,
            content = sub.subscription.remarks
        )

        val guids = MmkvManager.decodeServerList(subId)
        if (cycleOnly) {
            // Do not let a node that failed to produce a result in this 15-minute pass
            // inherit a stale positive delay from an earlier test.
            MmkvManager.clearAllTestDelayResults(guids)
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: queued ${guids.size} nodes for Real Delay sub=${sub.subscription.remarks} subId=$subId")
        if (guids.isEmpty()) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: SKIPPED sub=${sub.subscription.remarks} subId=$subId reason=no server configurations")
        }
        if (guids.isNotEmpty()) {
            val deferred = CompletableDeferred<Unit>()
            lateinit var worker: RealPingWorkerService
            val completeWorker: () -> Unit = {
                activeWorkers.remove(worker)
                activeCycleWorkers.remove(worker)
                activeCycleCompletions.remove(worker)
                deferred.complete(Unit)
            }
            worker = RealPingWorkerService(
                context = this,
                guids = guids,
                onEvent = { event ->
                    handleWorkerEvent(event, sub.subscription.remarks, completeWorker)
                }
            )
            activeWorkers.add(worker)
            if (cycleOnly) {
                activeCycleWorkers.add(worker)
                activeCycleCompletions[worker] = completeWorker
            }
            worker.start()
            deferred.await()
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: test phase finished for ${sub.subscription.remarks}")
        }
    }

    private fun handleWorkerEvent(event: RealPingEvent, remarks: String, onWorkerDone: () -> Unit) {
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
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
                if (event.delayMillis > 0L) {
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.handleWorkerEvent: Real Delay SUCCESS sub=$remarks nodeGuid=${event.guid} delayMs=${event.delayMillis}")
                } else {
                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.handleWorkerEvent: Real Delay FAILED sub=$remarks nodeGuid=${event.guid} delayMs=${event.delayMillis}")
                }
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
