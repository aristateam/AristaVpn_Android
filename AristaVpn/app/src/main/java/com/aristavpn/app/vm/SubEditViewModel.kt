package com.aristavpn.app.vm

import android.app.Application
import android.text.TextUtils
import androidx.lifecycle.viewModelScope
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.dto.entities.SubscriptionItem
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsChangeManager
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.handler.SubscriptionUpdater
import com.aristavpn.app.util.LogUtil
import com.aristavpn.app.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SubscriptionEditError { Url, Interval }

internal fun SubscriptionItem.invalidSettings(): SubscriptionEditError? = when {
    url.isNotEmpty() && (!Utils.isValidUrl(url) || (!allowInsecureUrl && !Utils.isValidSubUrl(url))) -> SubscriptionEditError.Url
    autoUpdate && updateInterval < AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES -> SubscriptionEditError.Interval
    else -> null
}

internal fun SubscriptionItem.withSubscriptionMetadata(current: SubscriptionItem): SubscriptionItem =
    copy(addedTime = current.addedTime, lastUpdated = current.lastUpdated, usageInfo = current.usageInfo)

class SubEditViewModel(application: Application) : BaseViewModel(application) {

    sealed interface SubEditViewModelEvent : ViewModelEvent {
        object SaveSuccess : SubEditViewModelEvent
        object DeleteSuccess : SubEditViewModelEvent
    }

    fun getProfileSuggestions(): List<String> {
        return SettingsManager.getProfileRemarks(
            excludeConfigTypes = setOf(
                EConfigType.CUSTOM,
                EConfigType.CUSTOM_OUTBOUND,
                EConfigType.POLICYGROUP,
                EConfigType.PROXYCHAIN,
            )
        )
    }

    fun loadSubscription(subId: String): SubscriptionItem {
        return MmkvManager.decodeSubscription(subId) ?: SubscriptionItem()
    }

    fun saveSubscription(editSubId: String, subItem: SubscriptionItem) {
        if (TextUtils.isEmpty(subItem.remarks) || subItem.invalidSettings() != null) return

        val subId = editSubId.ifBlank { Utils.getUuid() }
        if (subItem.url.isNotBlank()) {
            subItem.enabled = true
            subItem.autoUpdate = true
            subItem.updateInterval = 30L
        }
        MmkvManager.encodeSubscription(subId, subItem)
        SubscriptionUpdater.syncOne(subId = subId)
        if (subItem.url.isNotBlank()) {
            SubscriptionUpdater.refreshNow(subId = subId)
        }
        SettingsChangeManager.makeSetupGroupTab()
        toastSuccess(R.string.toast_success)
        viewModelScope.launch {
            _viewModelEvent.send(SubEditViewModelEvent.SaveSuccess)
        }
    }

    fun deleteSubscription(editSubId: String) {
        if (editSubId.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                SettingsManager.removeSubscriptionWithDefault(editSubId)
                SettingsChangeManager.makeSetupGroupTab()
                _viewModelEvent.send(SubEditViewModelEvent.DeleteSuccess)
            }
        }
    }

    internal fun saveSubscriptionWithCurrentMetadata(id: String, item: SubscriptionItem) {
        if (isLoading.value) return
        launchLoading {
            try {
                withContext(Dispatchers.IO) {
                    // A refresh can finish after the editor was opened.
                    val current = loadSubscription(id)
                    saveSubscription(id.ifEmpty { Utils.getUuid() }, item.withSubscriptionMetadata(current))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Subscription save failed (group=$id)", e)
                toastError(R.string.toast_failure)
            }
        }
    }
}
