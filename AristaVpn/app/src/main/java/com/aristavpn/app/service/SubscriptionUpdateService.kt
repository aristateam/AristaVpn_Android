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
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.helper.NotificationHelper
import com.aristavpn.app.util.LogUtil
import com.aristavpn.app.util.DiagnosticLogger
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

internal fun resolveBestTestedServer(
    serverGuids: List<String>,
    delayForGuid: (String) -> Long?,
): String? =
    serverGuids.mapNotNull { guid ->
        val delay = delayForGuid(guid) ?: return@mapNotNull null
        if (delay <= 0L) null else guid to delay
    }.minByOrNull { it.second }?.first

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
        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "onCreate")
        CoreNativeManager.initCoreEnv(this)
        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "CoreNativeManager.initCoreEnv completed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "onDestroy activeWorkers=${activeWorkers.size} runningTasks=${runningTasks.get()}; cancelling remaining workers")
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
        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "onStartCommand startId=$startId intentPresent=${intent != null}")
        val message = intent?.serializable<SubscriptionUpdateMessage>("content")
        val requestId = intent?.getStringExtra(MessageHelper.EXTRA_REQUEST_ID)
        if (message == null) {
            DiagnosticLogger.warning("SUBSCRIPTION_SERVICE", "request rejected reason=missing_or_unreadable_message startId=$startId")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "request received key=${message.key} requestId=$requestId requestedSubIds=${message.subIds} selectedOnly=${message.selectedOnly} forcedUpdate=${message.forcedUpdate}")
        when (message.key) {
            AppConfig.MSG_SUB_UPDATE_START -> handleUpdateStart(message, requestId)
            AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                DiagnosticLogger.warning("SUBSCRIPTION_SERVICE", "update request cancelled by command requestId=$requestId")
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
            DiagnosticLogger.warning("SUBSCRIPTION_SERVICE", "update request rejected requested=${message.subIds} currentlySelected=$currentlySelectedId selectedOnly=${message.selectedOnly} reason=no_eligible_targets")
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
        DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "update batch accepted requestId=$requestId targets=$targetSubIds concurrencyLimit=2")

        runningTasks.incrementAndGet()
        serviceScope.launch {
            try {
                updateSemaphore.withPermit {
                    targetSubIds.forEach { subId ->
                        val subscriptionMutex = subscriptionMutexes.computeIfAbsent(subId) { Mutex() }
                        subscriptionMutex.withLock {
                            updateSingle(subId, message.forcedUpdate)
                        }
                    }
                }
            } catch (e: Exception) {
                DiagnosticLogger.failure("SUBSCRIPTION_SERVICE", "update batch crashed requestId=$requestId targets=$targetSubIds", e)
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService update failed", e)
            } finally {
                DiagnosticLogger.record("SUBSCRIPTION_SERVICE", "update batch finished requestId=$requestId targets=$targetSubIds activeWorkers=${activeWorkers.size}")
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
        DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "begin subId=$subId forcedUpdate=$forcedUpdate")
        val subItem = MmkvManager.decodeSubscription(subId)
        if (subItem == null) {
            DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "skipped subId=$subId reason=subscription_record_missing")
            return
        }
        if (!subItem.enabled || subItem.url.isEmpty()) {
            val reason = if (!subItem.enabled) "subscription_disabled" else "subscription_url_empty"
            DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "skipped subId=$subId name=${subItem.remarks} reason=$reason")
            return
        }

        val sub = SubscriptionCache(subId, subItem)

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Updating ${subItem.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_pref_auto_update_subscription,
            content = getString(R.string.subscription_update_updating, subItem.remarks)
        )

        val updateEnabled = forcedUpdate || MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, true)
        var downloadSucceeded: Boolean? = null
        DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "download phase decision subId=$subId enabled=$updateEnabled forced=$forcedUpdate")
        if (updateEnabled) {
            val updateResult = AristaVpnConfigManager.updateConfigViaSub(sub)
            downloadSucceeded = updateResult.successCount > 0
            DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "download phase completed subId=$subId result=$updateResult successful=$downloadSucceeded")
        } else {
            DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "download phase skipped subId=$subId reason=update_subscription_setting_off")
        }

        val autoTestEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)
        DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "Real Delay phase decision subId=$subId enabled=$autoTestEnabled")
        if (autoTestEnabled) {
            when (downloadSucceeded) {
                false -> DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "download failed subId=$subId; Real Delay will still test the currently stored profiles, not newly downloaded profiles")
                null -> DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "subscription download was disabled; Real Delay will test the currently stored profiles")
                true -> DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "Real Delay will test profiles from the successful subscription update subId=$subId")
            }
            testSubscriptionServers(sub)

            val autoRemoveInvalid = MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)
            DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "remove-invalid phase decision subId=$subId enabled=$autoRemoveInvalid")
            if (autoRemoveInvalid) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: removing invalid servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_del_invalid_config,
                    content = subItem.remarks
                )
                val beforeCount = MmkvManager.decodeServerList(subId).size
                AristaVpnConfigManager.removeInvalidServer(subId)
                val afterCount = MmkvManager.decodeServerList(subId).size
                DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "remove-invalid completed subId=$subId removed=${beforeCount - afterCount} remaining=$afterCount")
            }
            val autoSort = MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)
            DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "sort phase decision subId=$subId enabled=$autoSort")
            if (autoSort) {
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: sorting servers for ${subItem.remarks}")
                showNotification(
                    context = this,
                    titleResId = R.string.title_sort_by_test_results,
                    content = subItem.remarks
                )
                AristaVpnConfigManager.sortByTestResultsForSub(subId)
                DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "sort completed subId=$subId serverCount=${MmkvManager.decodeServerList(subId).size}")
            }

            selectBestTestedServer(subId)
        } else {
            DiagnosticLogger.warning("SUBSCRIPTION_UPDATE", "Real Delay, optional cleanup/sort and best-node selection skipped subId=$subId reason=auto_test_after_update_disabled")
        }

        DiagnosticLogger.record("SUBSCRIPTION_UPDATE", "finished subId=$subId name=${subItem.remarks}")
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Finished ${subItem.remarks}")
    }

    private fun selectBestTestedServer(subId: String) {
        val selectedSubscriptionId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (selectedSubscriptionId != subId) {
            DiagnosticLogger.warning("BEST_NODE", "selection skipped targetSubId=$subId currentSelectedSubId=$selectedSubscriptionId reason=subscription_changed")
            LogUtil.i(
                AppConfig.TAG,
                "SubscriptionUpdateService: skipped best-server selection because subscription changed"
            )
            return
        }

        val testedServerGuids = MmkvManager.decodeServerList(subId)
        val bestGuid = resolveBestTestedServer(
            serverGuids = testedServerGuids,
            delayForGuid = { guid ->
                if (MmkvManager.decodeServerConfig(guid) == null) {
                    null
                } else {
                    MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis
                }
            }
        )
        DiagnosticLogger.record("BEST_NODE", "evaluated subId=$subId candidateCount=${testedServerGuids.size} bestGuid=$bestGuid bestDelayMs=${bestGuid?.let { MmkvManager.decodeServerAffiliationInfo(it)?.testDelayMillis }}")
        if (bestGuid.isNullOrBlank()) {
            DiagnosticLogger.warning("BEST_NODE", "selection skipped subId=$subId reason=no_successful_positive_real_delay")
            LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService: no successful Real Delay result for $subId")
            return
        }

        // Re-check immediately before committing in case the user changed subscriptions during testing.
        val selectedAgain = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (selectedAgain != subId) {
            DiagnosticLogger.warning("BEST_NODE", "selection commit aborted targetSubId=$subId currentSelectedSubId=$selectedAgain reason=subscription_changed_during_selection")
            return
        }

        val previousGuid = MmkvManager.getSelectServer()
        if (previousGuid == bestGuid) {
            DiagnosticLogger.record("BEST_NODE", "best node unchanged subId=$subId guid=$bestGuid; restart not required")
            return
        }

        MmkvManager.setSelectServer(bestGuid)
        DiagnosticLogger.record("BEST_NODE", "selected new best node subId=$subId oldGuid=$previousGuid newGuid=$bestGuid; requesting restart only through existing core service channel")
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: selected best server $bestGuid for $subId")

        // The daemon receiver exists only while a core service is active. Restarting through
        // its normal control message switches a running VPN/proxy/root session without starting
        // a stopped service.
        MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_RESTART, "") { handled ->
            if (handled) {
                DiagnosticLogger.record("BEST_NODE", "restart request acknowledged by active core-service receiver; restart was accepted")
            } else {
                DiagnosticLogger.warning("BEST_NODE", "restart request was not handled because no active core-service receiver acknowledged it; VPN/core was not started by this operation")
            }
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
        DiagnosticLogger.record("REAL_DELAY", "batch starting subId=$subId name=${sub.subscription.remarks} serverCount=${guids.size} concurrency=${com.aristavpn.app.handler.SettingsManager.getRealPingConcurrency()}")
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
            DiagnosticLogger.record("REAL_DELAY", "batch finished subId=$subId name=${sub.subscription.remarks}")
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: test phase finished for ${sub.subscription.remarks}")
        } else {
            DiagnosticLogger.warning("REAL_DELAY", "batch skipped subId=$subId reason=no_servers_in_subscription")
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
                DiagnosticLogger.record("REAL_DELAY", "progress sub=$remarks completed=${event.text}")
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: ${event.text} in $remarks")
            }

            is RealPingEvent.Result -> {
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
                if (event.delayMillis > 0L) DiagnosticLogger.record("REAL_DELAY", "server result sub=$remarks guid=${event.guid} result=success delayMs=${event.delayMillis}")
                else DiagnosticLogger.warning("REAL_DELAY", "server result sub=$remarks guid=${event.guid} result=failure delayMs=${event.delayMillis}")
            }

            is RealPingEvent.Finish -> {
                DiagnosticLogger.record("REAL_DELAY", "worker emitted Finish sub=$remarks")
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
