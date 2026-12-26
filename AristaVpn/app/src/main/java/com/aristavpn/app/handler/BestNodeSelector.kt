package com.aristavpn.app.handler

import android.content.Context
import com.aristavpn.app.AppConfig
import com.aristavpn.app.core.CoreServiceManager
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.util.LogUtil

object BestNodeSelector {

    fun selectAndApply(context: Context, subscriptionId: String): Boolean {
        if (subscriptionId.isBlank()) return false

        val currentlySelectedSubscriptionId =
            MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
        if (currentlySelectedSubscriptionId != subscriptionId) return false

        val bestGuid = MmkvManager.decodeServerList(subscriptionId)
            .mapNotNull { guid ->
                if (MmkvManager.decodeServerConfig(guid) == null) return@mapNotNull null
                val delayMillis = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                if (delayMillis > 0L) guid to delayMillis else null
            }
            .minByOrNull { it.second }
            ?.first ?: return false

        if (MmkvManager.getSelectServer() == bestGuid) return false

        MmkvManager.setSelectServer(bestGuid)
        LogUtil.i(AppConfig.TAG, "BestNodeSelector selected the lowest-delay server for $subscriptionId: $bestGuid")

        if (CoreServiceManager.isRunning()) {
            MessageHelper.sendMsg2Service(context, AppConfig.MSG_STATE_RESTART, "")
        }

        return true
    }
}
