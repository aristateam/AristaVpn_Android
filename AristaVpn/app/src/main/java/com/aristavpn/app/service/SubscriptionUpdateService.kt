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
                        subscriptionMutex.withLock {
                            updateSingle(subId, message.forcedUpdate)
                            if (message.reconnectIfRunning) {
                                reconnectToBestTestedServer(subId)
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
        var stage = "load subscription"
        try {
            val subItem = MmkvManager.decodeSubscription(subId)
            if (subItem == null) {
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FAILED stage=$stage subId=$subId reason=subscription record not found")
                return
            }
            if (!subItem.enabled) {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED sub=${subItem.remarks} reason=subscription is disabled")
                return
            }
            if (subItem.url.isBlank()) {
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FAILED sub=${subItem.remarks} reason=subscription URL is empty")
                return
            }

            val sub = SubscriptionCache(subId, subItem)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START sub=${subItem.remarks} subId=$subId")

            if (forcedUpdate || MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, true)) {
                stage = "Update subscription"
                showNotification(
                    context = this,
                    titleResId = R.string.title_pref_auto_update_subscription,
                    content = getString(R.string.subscription_update_updating, subItem.remarks)
                )
                val updateResult = AristaVpnConfigManager.updateConfigViaSub(sub)
                if (updateResult.failureCount > 0) {
                    LogUtil.e(
                        AppConfig.TAG,
                        "SubscriptionUpdateService.updateSingle: FAILED stage=$stage sub=${subItem.remarks} " +
                            "failures=${updateResult.failureCount} skipped=${updateResult.skipCount} " +
                            "configs=${updateResult.configCount} reason=subscription fetch or config parsing failed; see AristaVpnConfigManager.updateConfigViaSub logs"
                    )
                } else {
                    LogUtil.i(
                        AppConfig.TAG,
                        "SubscriptionUpdateService.updateSingle: SUCCESS stage=$stage sub=${subItem.remarks} " +
                            "updated=${updateResult.successCount} configs=${updateResult.configCount} skipped=${updateResult.skipCount}"
                    )
                }
            } else {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED stage=Update subscription sub=${subItem.remarks} reason=Update subscription setting is OFF")
            }

            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)) {
                stage = "Auto test after updating subscription / Real Delay"
                testSubscriptionServers(sub)

                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)) {
                    stage = "Remove invalid configs"
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=$stage sub=${subItem.remarks}")
                    showNotification(
                        context = this,
                        titleResId = R.string.title_del_invalid_config,
                        content = subItem.remarks
                    )
                    AristaVpnConfigManager.removeInvalidServer(subId)
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SUCCESS stage=$stage sub=${subItem.remarks}")
                }

                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)) {
                    stage = "Auto sort after testing"
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: START stage=$stage sub=${subItem.remarks}")
                    showNotification(
                        context = this,
                        titleResId = R.string.title_sort_by_test_results,
                        content = subItem.remarks
                    )
                    AristaVpnConfigManager.sortByTestResultsForSub(subId)
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SUCCESS stage=$stage sub=${subItem.remarks}")
                } else {
                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED stage=Auto sort after testing sub=${subItem.remarks} reason=setting is OFF")
                }
            } else {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: SKIPPED stage=Auto test after updating subscription sub=${subItem.remarks} reason=setting is OFF")
            }

            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.updateSingle: FINISHED sub=${subItem.remarks} subId=$subId")
        } catch (e: Exception) {
            LogUtil.e(
                AppConfig.TAG,
                "SubscriptionUpdateService.updateSingle: FAILED stage=$stage subId=$subId reason=${e.message ?: e.javaClass.simpleName}",
                e
            )
            throw e
        }
    }

    private fun reconnectToBestTestedServer(subId: String) {
        val currentlySelectedId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (!SubscriptionUpdater.isSelectedCycleEnabled()) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=15-minute selected cycle is disabled")
            return
        }
        if (SubscriptionUpdater.selectedCycleSubscriptionId() != subId) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=cycle is bound to another subscription")
            return
        }
        if (currentlySelectedId != subId) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=subscription is no longer selected; current=$currentlySelectedId")
            return
        }
        if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)) {
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SKIPPED subId=$subId reason=Auto test after updating subscription is OFF")
            return
        }

        val testedNodes = MmkvManager.decodeServerList(subId).mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid)
            if (profile == null) {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: node skipped subId=$subId nodeGuid=$guid reason=profile not found")
                return@mapNotNull null
            }
            val delayMillis = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
            if (delayMillis > 0L) guid to delayMillis else null
        }
        val best = testedNodes.minByOrNull { it.second }
        if (best == null) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: FAILED subId=$subId reason=no node has a successful positive Real Delay result")
            return
        }
        val bestGuid = best.first
        if (MmkvManager.getSelectServer() == bestGuid) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: no change subId=$subId nodeGuid=$bestGuid delayMs=${best.second} reason=best node is already selected")
            return
        }

        try {
            MmkvManager.setSelectServer(bestGuid)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: SUCCESS subId=$subId selectedNode=$bestGuid delayMs=${best.second}")
            MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RESTART, "")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.reconnectToBestTestedServer: FAILED subId=$subId nodeGuid=$bestGuid reason=${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private suspend fun testSubscriptionServers(sub: SubscriptionCache) {
        val subId = sub.guid
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: starting test phase for ${sub.subscription.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_real_ping_all_server,
            content = sub.subscription.remarks
        )

        val guids = MmkvManager.decodeServerList(subId)
        if (guids.isEmpty()) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: FAILED sub=${sub.subscription.remarks} subId=$subId reason=no server configurations found; Real Delay test cannot start")
            return
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.testSubscriptionServers: queued ${guids.size} nodes for Real Delay test sub=${sub.subscription.remarks}")
        if (guids.isNotEmpty()) {
            val deferred = CompletableDeferred<Unit>()
            lateinit var worker: RealPingWorkerService
            worker = RealPingWorkerService(
                context = this,
                guids = guids,
                onEvent = { event ->
                    handleWorkerEvent(event, sub.subscription.remarks) {
                        activeWorkers.remove(worker)
                        deferred.complete(Unit)
                    }
                }
            )
            activeWorkers.add(worker)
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
                if (event.delayMillis <= 0L) {
                    LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService.handleWorkerEvent: NODE TEST FAILED sub=$remarks nodeGuid=${event.guid} stage=Real Delay reason=worker returned delay=${event.delayMillis} (unreachable, invalid config, or probe failure); inspect RealPingWorkerService logs")
                } else {
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService.handleWorkerEvent: NODE TEST SUCCESS sub=$remarks nodeGuid=${event.guid} delayMs=${event.delayMillis}")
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
