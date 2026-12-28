package com.aristavpn.app.vm

import android.app.Application
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.dto.SubscriptionUpdateMessage
import com.aristavpn.app.dto.SubscriptionUpdateResult
import com.aristavpn.app.dto.entities.SubscriptionCache
import com.aristavpn.app.handler.AristaVpnConfigManager
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsChangeManager
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SubscriptionUpdateViewModel(application: Application) : BaseViewModel(application) {

    fun getUpdatableSubscriptions(): List<SubscriptionCache> {
        return MmkvManager.decodeSubscriptions()
            .filter { it.subscription.enabled && it.subscription.url.isNotEmpty() }
    }

    fun updateSubscriptionsOnly(
        subId: String? = null,
        onLoadingStateChanged: ((Boolean) -> Unit)? = null,
        onUpdated: (() -> Unit)? = null
    ) {
        launchLoading {
            onLoadingStateChanged?.invoke(true)
            try {
                val result = withContext(Dispatchers.IO) {
                    if (subId != null) {
                        val subCache = MmkvManager.decodeSubscriptions().find { it.guid == subId }
                        if (subCache != null) {
                            AristaVpnConfigManager.updateConfigViaSub(subCache)
                        } else {
                            SubscriptionUpdateResult()
                        }
                    } else {
                        AristaVpnConfigManager.updateConfigViaSubAll()
                    }
                }

                when {
                    result.successCount + result.failureCount + result.skipCount == 0 ->
                        toast(R.string.title_update_subscription_no_subscription)

                    result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                        toast(
                            getQuantityString(
                                R.plurals.title_update_config_count,
                                result.configCount,
                                result.configCount,
                            )
                        )

                    else ->
                        toast(
                            getString(
                                R.string.title_update_subscription_result,
                                result.configCount,
                                result.successCount,
                                result.failureCount,
                                result.skipCount
                            )
                        )
                }
                if (result.configCount > 0) {
                    SettingsChangeManager.makeSetupGroupTab()
                }
                onUpdated?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                toastError(R.string.toast_failure)
            } finally {
                onLoadingStateChanged?.invoke(false)
            }
        }
    }

    fun updateSubscriptionsMore(
        subIds: List<String>? = null,
        selectedOnly: Boolean = false,
        onUpdated: (() -> Unit)? = null
    ) {
        if (subIds.isNullOrEmpty()) {
            onUpdated?.invoke()
            return
        }

        SettingsChangeManager.makeSetupGroupTab()
        MessageHelper.sendMsg2SubscriptionService(
            app,
            SubscriptionUpdateMessage(
                AppConfig.MSG_SUB_UPDATE_START,
                false,
                subIds,
                selectedOnly = selectedOnly,
                selectFirstSortedNode = selectedOnly
            )
        )

        toast(R.string.subscription_updater_job_tips)
        onUpdated?.invoke()
    }
}
