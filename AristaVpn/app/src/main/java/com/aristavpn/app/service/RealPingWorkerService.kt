package com.aristavpn.app.service

import android.content.Context
import com.aristavpn.app.core.CoreConfigManager
import com.aristavpn.app.AppConfig
import com.aristavpn.app.core.CoreNativeManager
import com.aristavpn.app.dto.RealPingEvent
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.extension.isComplexType
import com.aristavpn.app.extension.isNotNullEmpty
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.handler.SpeedtestManager
import com.aristavpn.app.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    suspend fun <T> run(configType: EConfigType, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val dispatcher = Executors.newFixedThreadPool(if (onlyTcp) concurrency * 2 else concurrency).asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)

    fun start() {
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                val nodeStartedAt = System.currentTimeMillis()
                LogUtil.i(AppConfig.TAG, "RealPingWorkerService: NODE_START nodeGuid=$guid mode=${if (onlyTcp) "TCP" else "Real Delay"}")
                try {
                    val result = if (onlyTcp) startTcping(guid) else startRealPing(guid)
                    if (scope.isActive) {
                        LogUtil.i(AppConfig.TAG, "RealPingWorkerService: NODE_FINISHED nodeGuid=$guid mode=${if (onlyTcp) "TCP" else "Real Delay"} resultMs=$result elapsedMs=${System.currentTimeMillis() - nodeStartedAt}")
                        onEvent(RealPingEvent.Result(guid, result))
                    }
                } catch (e: Throwable) {
                    LogUtil.e(
                        AppConfig.TAG,
                        "RealPingWorkerService.start: NODE TEST ERROR nodeGuid=$guid mode=${if (onlyTcp) "TCP" else "Real Delay"} elapsedMs=${System.currentTimeMillis() - nodeStartedAt} reason=${e.message ?: e.javaClass.simpleName}",
                        e
                    )
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Result(guid, -1L))
                    }
                } finally {
                    val count = totalCount.decrementAndGet()
                    val left = runningCount.decrementAndGet()
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Progress("$left / $count"))
                    }
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                if (isActive) {
                    onEvent(RealPingEvent.Finish("0"))
                }
            } catch (_: CancellationException) {
                // If cancelled, don't send finish event to avoid confusion
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private suspend fun startRealPing(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: run {
            LogUtil.e(AppConfig.TAG, "RealPingWorkerService.startRealPing: FAILED nodeGuid=$guid reason=server profile not found")
            return retFailure
        }
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.startsWith("h3") != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)
            if (tcpTime <= -1L) {
                LogUtil.w(AppConfig.TAG, "RealPingWorkerService.startRealPing: FAILED nodeGuid=$guid stage=TCP precheck host=$url port=$port reason=TCP connection failed or timed out")
                return retFailure
            }
        }

        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            LogUtil.e(AppConfig.TAG, "RealPingWorkerService.startRealPing: FAILED nodeGuid=$guid stage=build speed-test config reason=CoreConfigManager returned status=false")
            return retFailure
        }
        val delay = RealPingExecutionLimiter.run(config.configType) {
            CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
        }
        if (delay <= 0L) {
            LogUtil.w(AppConfig.TAG, "RealPingWorkerService.startRealPing: FAILED nodeGuid=$guid stage=measure outbound delay result=$delay reason=probe returned a non-positive delay")
        }
        return delay
    }

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: run {
            LogUtil.e(AppConfig.TAG, "RealPingWorkerService.startTcping: FAILED nodeGuid=$guid reason=server profile not found")
            return retFailure
        }
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)

            if (tcpTime <= -1L) {
                LogUtil.w(AppConfig.TAG, "RealPingWorkerService.startTcping: FAILED nodeGuid=$guid stage=TCP connect host=$url port=$port reason=connection failed or timed out")
            }
            return tcpTime
        }

        LogUtil.w(AppConfig.TAG, "RealPingWorkerService.startTcping: FAILED nodeGuid=$guid reason=profile type or endpoint does not support TCP-only test")
        return retFailure
    }
}
