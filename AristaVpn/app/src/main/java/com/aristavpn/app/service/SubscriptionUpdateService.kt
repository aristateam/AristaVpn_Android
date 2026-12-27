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
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.onStartCommand: REJECTED reason=missing message startId=$startId")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.onStartCommand: RECEIVED key=${message.key} subIds=${message.subIds} selectedOnly=${message.selectedOnly} realDelayOnly=${message.realDelayOnly} forced=${message.forcedUpdate} reconnectIfRunning=${message.reconnectIfRunning} requestId=$requestId startId=$startId")

        when (message.key) {
            AppConfig.MSG_SUB_UPDATE_START -> handleUpdateStart(message, requestId)
            AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                NotificationHelper.stopForeground(this)
                stopSelf(startId)
            }

            AppConfig.MSG_SUB_UPDATE_CYCLE_CANCEL -> {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: CYCLE_CANCEL requested activeCycleWorkers=${activeCycleWorkers.size} activeWorkers=${activeWorkers.size}")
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
        val targetSubIds = resolveSubscriptionUpdateTargets(
            requestedSubIds = message.subIds,
            currentlySelectedId = currentlySelectedId,
            selectedOnly = message.selectedOnly
        )
        if (targetSubIds.isEmpty()) {
            LogUtil.e(
                AppConfig.TAG,
                "SubscriptionUpdateService.handleUpdateStart: REJECTED requestedSubIds=${message.subIds} selectedSubId=$currentlySelectedId selectedOnly=${message.selectedOnly} realDelayOnly=${message.realDelayOnly} reason=no eligible target"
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

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.handleUpdateStart: ACCEPTED targets=$targetSubIds selectedSubId=$currentlySelectedId realDelayOnly=${message.realDelayOnly} reconnectIfRunning=${message.reconnectIfRunning}")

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
                                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle SKIPPED subId=$subId reason=subscription mutex busy (another update/test is active)")
                                return@forEach
                            }
                            try {
                                val subItem = MmkvManager.decodeSubscription(subId)
                                if (subItem == null || !subItem.enabled || subItem.url.isBlank()) {
                                    LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle SKIPPED subId=$subId reason=subscription missing/disabled/blank URL exists=${subItem != null} enabled=${subItem?.enabled} urlPresent=${!subItem?.url.isNullOrBlank()}")
                                } else if (!SubscriptionUpdater.isSelectedCycleEnabled() ||
                                    SubscriptionUpdater.selectedCycleSubscriptionId() != subId ||
                                    MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty() != subId
                                ) {
                                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle SKIPPED subId=$subId reason=cycle state mismatch cycleEnabled=${SubscriptionUpdater.isSelectedCycleEnabled()} cycleSubId=${SubscriptionUpdater.selectedCycleSubscriptionId()} selectedSubId=${MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()}")
                                } else if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)) {
                                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle SKIPPED subId=$subId reason=PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION is OFF")
                                } else {
                                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle START RealDelay subId=$subId remarks=${subItem.remarks}")
                                    testSubscriptionServers(SubscriptionCache(subId, subItem), cycleOnly = true)
                                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle RealDelay FINISHED subId=$subId; beginning best-node selection")
                                    reconnectToBestTestedServer(subId, message.reconnectIfRunning)
                                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: 15m cycle COMPLETE subId=$subId")
                                }
                            } finally {
                                subscriptionMutex.unlock()
                            }
                        } else {
                            subscriptionMutex.withLock {
                                updateSingle(subId, message.forcedUpdate)
                                if (message.reconnectIfRunning) {
                                    reconnectToBestTestedServer(subId, reconnectIfRunning = true)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.handleUpdateStart: FAILED targets=$targetSubIds realDelayOnly=${message.realDelayOnly}", e)
            } finally {
                MessageHelper.sendMsg2UI(
                    this@SubscriptionUpdateService,
                    AppConfig.MSG_SUB_UPDATE_FINISH,
                    targetSubIds.singleOrNull().orEmpty(),
                    requestId
                )
                val remainingTasks = runningTasks.decrementAndGet()
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.handleUpdateStart: FINISHED targets=$targetSubIds remainingTasks=$remainingTasks activeWorkers=${activeWorkers.size}")
                if (remainingTasks == 0 && activeWorkers.isEmpty()) {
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

    private suspend fun reconnectToBestTestedServer(subId: String, reconnectIfRunning: Boolean) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (!SubscriptionUpdater.isSelectedCycleEnabled() ||
            SubscriptionUpdater.selectedCycleSubscriptionId() != subId ||
            currentlySelectedId != subId ||
            !MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)
        ) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=cycle disabled, subscription not selected, or auto-test setting OFF cycleEnabled=${SubscriptionUpdater.isSelectedCycleEnabled()} cycleSubId=${SubscriptionUpdater.selectedCycleSubscriptionId()} selectedSubId=$currentlySelectedId autoTest=${MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)}")
            return
        }

        val serverGuids = MmkvManager.decodeServerList(subId)
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SCAN_START subId=$subId nodes=${serverGuids.size}")
        val testedResults = serverGuids.mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            val delayMillis = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
            if (delayMillis > 0L) guid to delayMillis else null
        }
        val best = testedResults.minByOrNull { it.second } ?: run {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: NO_BEST_NODE subId=$subId totalNodes=${serverGuids.size} successfulNodes=0 reason=no positive Real Delay results")
            return
        }
        val bestGuid = best.first
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SCAN_FINISHED subId=$subId totalNodes=${serverGuids.size} successfulNodes=${testedResults.size} bestNodeGuid=$bestGuid bestDelayMs=${best.second}")

        if (MmkvManager.getSelectServer() == bestGuid) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: no change subId=$subId nodeGuid=$bestGuid reason=best node already selected")
            return
        }

        val previousGuid = MmkvManager.getSelectServer()
        MmkvManager.setSelectServer(bestGuid)
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SELECTED subId=$subId previousNodeGuid=$previousGuid bestNodeGuid=$bestGuid bestDelayMs=${best.second}")
        if (!reconnectIfRunning) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: RESTART_SKIPPED subId=$subId reason=reconnectIfRunning=false; best node selection persisted")
            return
        }

        val coreRunningResult = CompletableDeferred<Boolean>()
        MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_QUERY_RUNNING, "") { handled ->
            coreRunningResult.complete(handled)
        }
        val coreIsRunning = withTimeoutOrNull(3_000L) { coreRunningResult.await() }
        if (coreIsRunning == null) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: RESTART_SKIPPED subId=$subId reason=VPN state query timed out after 3000ms")
            return
        }
        if (!coreIsRunning) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: RESTART_SKIPPED subId=$subId reason=VPN core is stopped; best node remains selected")
            return
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: RESTART_REQUESTED subId=$subId nodeGuid=$bestGuid")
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
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: START subId=$subId remarks=${sub.subscription.remarks} cycleOnly=$cycleOnly nodeCount=${guids.size}")
        if (cycleOnly) {
            // Do not let a node that failed to produce a result in this 15-minute pass
            // inherit a stale positive delay from an earlier test.
            MmkvManager.clearAllTestDelayResults(guids)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: cleared previous delay results subId=$subId nodes=${guids.size}")
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: QUEUED subId=$subId nodes=${guids.size} cycleOnly=$cycleOnly remarks=${sub.subscription.remarks}")
        if (guids.isEmpty()) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: SKIPPED sub=${sub.subscription.remarks} subId=$subId reason=no server configurations")
        }
        if (guids.isNotEmpty()) {
            val deferred = CompletableDeferred<Unit>()
            val successCount = AtomicInteger(0)
            val failureCount = AtomicInteger(0)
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
                    when (event) {
                        is RealPingEvent.Result -> if (event.delayMillis > 0L) successCount.incrementAndGet() else failureCount.incrementAndGet()
                        is RealPingEvent.Finish -> LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: WORKER_FINISH subId=$subId cycleOnly=$cycleOnly success=${successCount.get()} failed=${failureCount.get()} total=${successCount.get() + failureCount.get()}")
                        is RealPingEvent.Progress -> Unit
                    }
                    handleWorkerEvent(event, sub.subscription.remarks, completeWorker)
                }
            )
            activeWorkers.add(worker)
            if (cycleOnly) {
                activeCycleWorkers.add(worker)
                activeCycleCompletions[worker] = completeWorker
            }
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: WORKER_START subId=$subId cycleOnly=$cycleOnly workerCount=${activeWorkers.size}")
            worker.start()
            deferred.await()
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: FINISHED subId=$subId cycleOnly=$cycleOnly success=${successCount.get()} failed=${failureCount.get()} total=${successCount.get() + failureCount.get()}")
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
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.handleWorkerEvent: FINISH sub=$remarks")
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
