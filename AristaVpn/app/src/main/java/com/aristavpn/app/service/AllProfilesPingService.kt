package com.aristavpn.app.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.core.CoreNativeManager
import com.aristavpn.app.dto.RealPingEvent
import com.aristavpn.app.dto.RealPingResult
import com.aristavpn.app.enums.NotificationChannelType
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.helper.NotificationHelper
import com.aristavpn.app.util.LogUtil

internal fun resolveAllProfilePingGuids(guids: List<String>): List<String> =
    guids.asSequence().filter(String::isNotBlank).distinct().toList()

/**
 * Runs scheduled all-profile probes independently of CoreTestService and the VPN service.
 * It never changes the selected profile, starts/stops the VPN, sorts profiles, or removes nodes.
 */
class AllProfilesPingService : Service() {
    private var worker: RealPingWorkerService? = null
    private var isRunning = false

    override fun onCreate() {
        super.onCreate()
        CoreNativeManager.initCoreEnv(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isRunning) return START_NOT_STICKY

        NotificationHelper.startForeground(
            this,
            NotificationChannelType.AUTO_PROFILE_TEST,
            getString(R.string.app_name),
            getString(R.string.title_real_ping_all_server)
        )

        val guids = resolveAllProfilePingGuids(MmkvManager.decodeAllServerList())
        if (guids.isEmpty()) {
            NotificationHelper.stopForeground(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        isRunning = true
        LogUtil.i(AppConfig.TAG, "Starting independent all-profile ping for ${guids.size} profiles")
        val batch = RealPingWorkerService(
            context = this,
            guids = guids,
            onlyTcp = false,
            onEvent = ::handleWorkerEvent
        )
        worker = batch
        batch.start()
        return START_NOT_STICKY
    }

    private fun handleWorkerEvent(event: RealPingEvent) {
        when (event) {
            is RealPingEvent.Progress -> NotificationHelper.updateNotification(
                NotificationChannelType.AUTO_PROFILE_TEST,
                this,
                getString(R.string.app_name),
                getString(R.string.connection_running_task_left, event.text)
            )

            is RealPingEvent.Result -> {
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
                MessageHelper.sendMsg2UI(
                    this,
                    AppConfig.MSG_MEASURE_CONFIG_SUCCESS,
                    RealPingResult(event.guid, event.delayMillis),
                    REQUEST_ID
                )
            }

            is RealPingEvent.Finish -> {
                LogUtil.i(AppConfig.TAG, "Independent all-profile ping finished")
                isRunning = false
                worker = null
                NotificationHelper.stopForeground(this)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        worker?.cancel()
        worker = null
        isRunning = false
        NotificationHelper.stopForeground(this)
        super.onDestroy()
    }

    companion object {
        const val REQUEST_ID = "all-profiles-auto-ping"
    }
}
