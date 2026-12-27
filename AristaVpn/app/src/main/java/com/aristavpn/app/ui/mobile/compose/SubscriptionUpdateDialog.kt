package com.aristavpn.app.ui.mobile.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.MmkvManager.rememberMmkvBool
import com.aristavpn.app.handler.SubscriptionUpdater
import com.aristavpn.app.vm.SubscriptionUpdateViewModel

@Composable
private fun CompactSettingsSwitchItem(
    title: String,
    summary: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val alpha = if (enabled) 1f else 0.38f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable { onCheckedChange(!checked) } else Modifier)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!summary.isNullOrEmpty()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
            enabled = enabled,
            modifier = Modifier.scale(0.75f),
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                checkedTrackColor = MaterialTheme.colorScheme.secondary
            )
        )
    }
}

@Composable
fun SubscriptionUpdateDialog(
    updateViewModel: SubscriptionUpdateViewModel = viewModel(),
    selectedGroupId: String,
    onLoadingStateChanged: ((Boolean) -> Unit)? = null,
    onUpdated: () -> Unit = {},
    isRunning: Boolean = false,
    onDisconnect: () -> Unit = {},
    onDismiss: () -> Unit
) {
    var updateSubscription by rememberMmkvBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, true)
    var autoTestAfterUpdateSubscription by rememberMmkvBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, true)
    var autoRemoveInvalidAfterTest by rememberMmkvBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)
    var autoSortAfterTest by rememberMmkvBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)

    var cycleEnabled by remember { mutableStateOf(SubscriptionUpdater.isSelectedCycleEnabled()) }
    val subscriptions = remember { updateViewModel.getUpdatableSubscriptions() }
    val selectedSubscription = subscriptions.firstOrNull { it.guid == selectedGroupId }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.title_sub_update_more),
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column {
                if (subscriptions.isNotEmpty()) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                    ) {
                        items(subscriptions, key = { it.guid }) { subCache ->
                            val isSelected = subCache.guid == selectedGroupId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = subCache.subscription.remarks.ifEmpty { subCache.subscription.url },
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isSelected) MaterialTheme.colorScheme.secondary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                                if (isSelected) {
                                    Text(
                                        text = stringResource(R.string.subscription_cycle_selected),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }

                CompactSettingsSwitchItem(
                    title = stringResource(R.string.title_sub_update),
                    checked = updateSubscription,
                    onCheckedChange = { updateSubscription = it }
                )
                CompactSettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_test_after_update_subscription),
                    summary = stringResource(R.string.summary_pref_auto_test_after_update_subscription),
                    checked = autoTestAfterUpdateSubscription,
                    onCheckedChange = { autoTestAfterUpdateSubscription = it }
                )
                CompactSettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_remove_invalid_after_test),
                    summary = stringResource(R.string.summary_pref_auto_remove_invalid_after_test),
                    checked = autoRemoveInvalidAfterTest,
                    onCheckedChange = { autoRemoveInvalidAfterTest = it }
                )
                CompactSettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_sort_after_test),
                    summary = stringResource(R.string.summary_pref_auto_sort_after_test),
                    checked = autoSortAfterTest,
                    onCheckedChange = { autoSortAfterTest = it }
                )

            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = stringResource(R.string.subscription_cycle_interval),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White),
                        onClick = {
                            MmkvManager.encodeSettings(AppConfig.PREF_UPDATE_SUBSCRIPTION, updateSubscription)
                            MmkvManager.encodeSettings(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, autoTestAfterUpdateSubscription)
                            MmkvManager.encodeSettings(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, autoRemoveInvalidAfterTest)
                            MmkvManager.encodeSettings(AppConfig.PREF_AUTO_SORT_AFTER_TEST, autoSortAfterTest)
                            if (selectedSubscription != null) {
                                updateViewModel.updateSubscriptionsMore(
                                    subIds = listOf(selectedGroupId),
                                    selectedOnly = true,
                                    onUpdated = onUpdated
                                )
                            }
                        },
                        enabled = selectedSubscription != null
                    ) {
                        Text(text = stringResource(R.string.subscription_cycle_update_now))
                    }
                    TextButton(
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                        enabled = selectedSubscription != null,
                        onClick = {
                            if (cycleEnabled) {
                                SubscriptionUpdater.stopSelectedCycle()
                                cycleEnabled = false
                            } else {
                                MmkvManager.encodeSettings(AppConfig.PREF_UPDATE_SUBSCRIPTION, updateSubscription)
                                MmkvManager.encodeSettings(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, autoTestAfterUpdateSubscription)
                                MmkvManager.encodeSettings(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, autoRemoveInvalidAfterTest)
                                MmkvManager.encodeSettings(AppConfig.PREF_AUTO_SORT_AFTER_TEST, autoSortAfterTest)
                                if (isRunning) onDisconnect()
                                SubscriptionUpdater.startSelectedCycle(subId = selectedGroupId)
                                cycleEnabled = SubscriptionUpdater.isSelectedCycleEnabled()
                            }
                        }
                    ) {
                        Text(
                            text = stringResource(
                                if (cycleEnabled) R.string.subscription_cycle_stop
                                else R.string.subscription_cycle_start
                            )
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                Text(text = stringResource(R.string.action_cancel))
            }
        }
    )
}
