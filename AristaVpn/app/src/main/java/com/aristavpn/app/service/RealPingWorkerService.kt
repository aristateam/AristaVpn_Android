package com.aristavpn.app.service

import android.content.Context
import com.aristavpn.app.core.CoreConfigManager
import com.aristavpn.app.core.CoreNativeManager
import com.aristavpn.app.dto.RealPingEvent
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.extension.isComplexType
import com.aristavpn.app.extension.isNotNullEmpty
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.handler.SpeedtestManager
import com.aristavpn.app.util.DiagnosticLogger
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
        DiagnosticLogger.record("REAL_DELAY_WORKER", "start batch size=${guids.size} onlyTcp=$onlyTcp concurrency=$concurrency")
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                try {
                    DiagnosticLogger.record("REAL_DELAY_WORKER", "server probe started guid=$guid mode=${if (onlyTcp) "TCP" else "REAL_DELAY"}")
                    val result = if (onlyTcp) startTcping(guid) else startRealPing(guid)
                    if (result > 0L) DiagnosticLogger.record("REAL_DELAY_WORKER", "server probe succeeded guid=$guid delayMs=$result")
                    else DiagnosticLogger.warning("REAL_DELAY_WORKER", "server probe returned failure guid=$guid result=$result")
                    if (scope.isActive) onEvent(RealPingEvent.Result(guid, result))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    DiagnosticLogger.failure("REAL_DELAY_WORKER", "server probe crashed guid=$guid", error)
                    if (scope.isActive) onEvent(RealPingEvent.Result(guid, -1L))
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
            DiagnosticLogger.warning("REAL_DELAY_WORKER", "Real Delay failed guid=$guid reason=server_config_missing")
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
                DiagnosticLogger.warning("REAL_DELAY_WORKER", "Real Delay preflight TCP failed guid=$guid host=$url port=$port result=$tcpTime")
                return retFailure
            }
        }

        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            DiagnosticLogger.warning("REAL_DELAY_WORKER", "Real Delay config generation failed guid=$guid")
            return retFailure
        }
        return RealPingExecutionLimiter.run(config.configType) {
            val delay = CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
            DiagnosticLogger.record("REAL_DELAY_WORKER", "native Real Delay completed guid=$guid resultMs=$delay")
            delay
        }
    }

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: run {
            DiagnosticLogger.warning("REAL_DELAY_WORKER", "TCP test failed guid=$guid reason=server_config_missing")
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
            DiagnosticLogger.record("REAL_DELAY_WORKER", "TCP test completed guid=$guid host=$url port=$port resultMs=$tcpTime")
            return tcpTime
        }

        DiagnosticLogger.warning("REAL_DELAY_WORKER", "TCP test unsupported or incomplete config guid=$guid; returned $retFailure")
        return retFailure
    }
}
