package com.aristavpn.app.ui.mobile.main

import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.compose.runtime.Composable
import com.aristavpn.app.AppConfig
import com.aristavpn.app.R
import com.aristavpn.app.core.LauncherManager
import com.aristavpn.app.dto.SubscriptionUpdateMessage
import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.enums.PermissionType
import com.aristavpn.app.extension.toast
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsChangeManager
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.helper.MessageHelper
import com.aristavpn.app.helper.QRCodeScanContract
import com.aristavpn.app.ui.mobile.AboutActivity
import com.aristavpn.app.ui.mobile.LogcatActivity
import com.aristavpn.app.ui.mobile.PerAppProxyActivity
import com.aristavpn.app.ui.mobile.RoutingSettingActivity
import com.aristavpn.app.ui.mobile.SettingsActivity
import com.aristavpn.app.ui.mobile.SubSettingActivity
import com.aristavpn.app.ui.mobile.UserAssetActivity
import com.aristavpn.app.ui.mobile.base.HelperBaseComponentActivity
import com.aristavpn.app.ui.mobile.main.component.MainDestination
import com.aristavpn.app.ui.mobile.main.component.MainScreen
import com.aristavpn.app.ui.mobile.server.ProfileEditorResult
import com.aristavpn.app.ui.mobile.server.ServerCustomConfigActivity
import com.aristavpn.app.ui.mobile.server.ServerGroupActivity
import com.aristavpn.app.ui.mobile.server.ServerHttpActivity
import com.aristavpn.app.ui.mobile.server.ServerHysteria2Activity
import com.aristavpn.app.ui.mobile.server.ServerMasqueActivity
import com.aristavpn.app.ui.mobile.server.ServerProxyChainActivity
import com.aristavpn.app.ui.mobile.server.ServerShadowsocksActivity
import com.aristavpn.app.ui.mobile.server.ServerSocksActivity
import com.aristavpn.app.ui.mobile.server.ServerTrojanActivity
import com.aristavpn.app.ui.mobile.server.ServerVlessActivity
import com.aristavpn.app.ui.mobile.server.ServerVmessActivity
import com.aristavpn.app.ui.mobile.server.ServerWireguardActivity
import com.aristavpn.app.util.LogUtil
import com.aristavpn.app.vm.MainViewModel

open class MainActivity : HelperBaseComponentActivity() {

    protected val mainViewModel: MainViewModel by viewModels {
        MainViewModel.Factory(application)
    }

    private val qrScanner = registerForActivityResult(QRCodeScanContract()) { text ->
        if (text != null) mainViewModel.onAction(MainAction.ImportBatchConfig(text))
    }

    private val startPreparationHandler = Handler(Looper.getMainLooper())
    private var pendingStartReceiver: BroadcastReceiver? = null
    private var pendingStartTimeout: Runnable? = null

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) prepareSelectedSubscriptionThenStart()
        }

    private val profileEditorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val action = data.getStringExtra(ProfileEditorResult.EXTRA_ACTION)
                ?: return@registerForActivityResult
            if (action != ProfileEditorResult.ACTION_SAVED &&
                action != ProfileEditorResult.ACTION_DELETED
            ) return@registerForActivityResult
            val restartService = data.getBooleanExtra(
                ProfileEditorResult.EXTRA_RESTART_SERVICE, false
            )
            val selectedProfileSaved = action == ProfileEditorResult.ACTION_SAVED &&
                    data.getStringExtra(ProfileEditorResult.EXTRA_GUID) == mainViewModel.uiState.value.selectedGuid
            mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService || selectedProfileSaved) LauncherManager.restartService(this)
        }

    protected val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val restartService = SettingsChangeManager.consumeRestartService()
            val refreshGroups = SettingsChangeManager.consumeSetupGroupTab()
            mainViewModel.refreshUiSettings()
            if (refreshGroups) mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService) LauncherManager.restartService(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mainViewModel.onAction(MainAction.Initialize)

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
        handleRefreshIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRefreshIntent(intent)
    }

    private fun handleRefreshIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(AppConfig.EXTRA_REFRESH_AFTER_IMPORT, false) == true) {
            intent.removeExtra(AppConfig.EXTRA_REFRESH_AFTER_IMPORT)
            mainViewModel.onAction(MainAction.RefreshGroups)
        }
    }

    @Composable
    override fun ScreenContent() {
        BackHandler { moveTaskToBack(false) }
        MainContent(mainViewModel, ::handleMainAction, ::navigateTo)
    }

    @Composable
    protected open fun MainContent(
        mainViewModel: MainViewModel,
        onAction: (MainAction) -> Unit,
        onNavigate: (MainDestination) -> Unit
    ) {
        MainScreen(mainViewModel, onAction, onNavigate)
    }

    private fun handleMainAction(action: MainAction) {
        when (action) {
            MainAction.ToggleService -> handleFabAction()
            MainAction.TestCurrentServer -> handleLayoutTestClick()
            MainAction.ImportQRcode -> qrScanner.launch(Unit)
            MainAction.ImportConfigLocal -> importConfigLocal()
            is MainAction.ImportManually -> importManually(action.type)
            MainAction.RestartService -> LauncherManager.restartServiceOrStart(this, ::requestServiceStart)
            MainAction.LocateSelectedServer -> mainViewModel.triggerLocateSelectedServer()
            MainAction.Exit -> {
                LauncherManager.stopService(this)
                finishAndRemoveTask()
            }

            is MainAction.SelectGroup -> {
                // A subscription selection is a hard stop boundary: cancel pending starts,
                // proxy tests, and the VPN service before changing the selected group.
                cancelPendingStartPreparation()
                mainViewModel.cancelAllPing()
                LauncherManager.stopService(this)
                mainViewModel.onAction(action)
            }
            is MainAction.SelectServer -> setSelectServer(action.guid)
            is MainAction.EditServer -> editServer(action.guid, action.profile)
            else -> mainViewModel.onAction(action)
        }
    }

    private fun navigateTo(destination: MainDestination) {
        val intent = when (destination) {
            MainDestination.Subscriptions -> Intent(this, SubSettingActivity::class.java)
            MainDestination.PerAppProxy -> Intent(this, PerAppProxyActivity::class.java)
            MainDestination.Routing -> Intent(this, RoutingSettingActivity::class.java)
            MainDestination.UserAssets -> Intent(this, UserAssetActivity::class.java)
            MainDestination.Settings -> Intent(this, SettingsActivity::class.java)
            MainDestination.Logcat -> Intent(this, LogcatActivity::class.java)
            MainDestination.About -> Intent(this, AboutActivity::class.java)
        }
        settingsActivityLauncher.launch(intent)
    }

    private fun handleFabAction() {
        if (mainViewModel.uiState.value.isRunning) {
            mainViewModel.stopSelectedSubscriptionCycle()
            LauncherManager.stopService(this)
        } else {
            requestServiceStart()
        }
    }

    private fun requestServiceStart() {
        if (!SettingsManager.isVpnMode()) {
            prepareSelectedSubscriptionThenStart()
            return
        }
        val intent = VpnService.prepare(this)
        if (intent == null) prepareSelectedSubscriptionThenStart()
        else requestVpnPermission.launch(intent)
    }

    private fun prepareSelectedSubscriptionThenStart() {
        if (pendingStartReceiver != null) return

        val subscriptionId = mainViewModel.uiState.value.selectedGroupId
        if (subscriptionId.isBlank()) {
            startV2Ray()
            return
        }

        val subscription = MmkvManager.decodeSubscription(subscriptionId)
        if (subscription == null || !subscription.enabled || subscription.url.isBlank()) {
            toast(R.string.toast_config_file_invalid)
            return
        }

        val requestId = java.util.UUID.randomUUID().toString()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                val receivedIntent = intent ?: return
                if (receivedIntent.getStringExtra(MessageHelper.EXTRA_REQUEST_ID) != requestId ||
                    receivedIntent.getStringExtra("content") != subscriptionId
                ) return

                cancelPendingStartPreparation()
                if (mainViewModel.uiState.value.selectedGroupId != subscriptionId) return

                val guids = MmkvManager.decodeServerList(subscriptionId)
                val available = guids.filter { guid ->
                    MmkvManager.decodeServerConfig(guid) != null &&
                        (MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L) >= 0L
                }
                val bestGuid = available.mapNotNull { guid ->
                    val delay = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                    if (delay > 0L) guid to delay else null
                }.minByOrNull { it.second }?.first ?: available.firstOrNull()

                if (bestGuid.isNullOrBlank()) {
                    toast(R.string.toast_config_file_invalid)
                    return
                }

                MmkvManager.setSelectServer(bestGuid)
                mainViewModel.refreshSelectedGuid()
                startV2Ray()
                mainViewModel.startSelectedSubscriptionCycle(subscriptionId)
            }
        }

        pendingStartReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val timeout = Runnable {
            cancelPendingStartPreparation()
            toast(R.string.toast_failure)
        }
        pendingStartTimeout = timeout
        // Initial subscription refresh plus Real Delay can exceed 15 minutes on
        // large subscriptions or slow networks; retain a longer safety timeout.
        startPreparationHandler.postDelayed(timeout, 30 * 60 * 1000L)

        val dispatched = MessageHelper.sendMsg2SubscriptionServiceChecked(
            this,
            SubscriptionUpdateMessage(
                key = AppConfig.MSG_SUB_UPDATE_START,
                forcedUpdate = false,
                subIds = listOf(subscriptionId),
                requestId = requestId,
                selectedOnly = true
            )
        )
        if (!dispatched) {
            cancelPendingStartPreparation()
            toast(R.string.toast_failure)
        }
    }

    private fun cancelPendingStartPreparation() {
        pendingStartTimeout?.let(startPreparationHandler::removeCallbacks)
        pendingStartTimeout = null
        pendingStartReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        pendingStartReceiver = null
    }

    private fun handleLayoutTestClick() {
        if (mainViewModel.uiState.value.isRunning) {
            mainViewModel.testCurrentServerRealPing()
        }
    }

    private fun startV2Ray() {
        if (mainViewModel.uiState.value.selectedGuid.isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        ) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        LauncherManager.startService(this)
    }

    private fun importManually(createConfigType: Int) {
        val intent = when (createConfigType) {
            EConfigType.POLICYGROUP.value -> Intent(this, ServerGroupActivity::class.java)
            EConfigType.PROXYCHAIN.value -> Intent(this, ServerProxyChainActivity::class.java)
            EConfigType.VMESS.value -> Intent(this, ServerVmessActivity::class.java)
            EConfigType.VLESS.value -> Intent(this, ServerVlessActivity::class.java)
            EConfigType.SHADOWSOCKS.value -> Intent(this, ServerShadowsocksActivity::class.java)
            EConfigType.SOCKS.value -> Intent(this, ServerSocksActivity::class.java)
            EConfigType.HTTP.value -> Intent(this, ServerHttpActivity::class.java)
            EConfigType.TROJAN.value -> Intent(this, ServerTrojanActivity::class.java)
            EConfigType.WIREGUARD.value -> Intent(this, ServerWireguardActivity::class.java)
            EConfigType.HYSTERIA2.value -> Intent(this, ServerHysteria2Activity::class.java)
            EConfigType.MASQUE.value -> Intent(this, ServerMasqueActivity::class.java)
            else -> Intent(this, ServerHttpActivity::class.java).apply {
                putExtra("createConfigType", createConfigType)
            }
        }.apply {
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun importConfigLocal() {
        launchFileChooser { uri ->
            if (uri == null) return@launchFileChooser
            try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    mainViewModel.onAction(MainAction.ImportBatchConfig(reader.readText()))
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
            }
        }
    }

    private fun editServer(guid: String, profile: ProfileItem) {
        val activityClass = when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND -> ServerCustomConfigActivity::class.java
            EConfigType.POLICYGROUP -> ServerGroupActivity::class.java
            EConfigType.PROXYCHAIN -> ServerProxyChainActivity::class.java
            EConfigType.VMESS -> ServerVmessActivity::class.java
            EConfigType.VLESS -> ServerVlessActivity::class.java
            EConfigType.SHADOWSOCKS -> ServerShadowsocksActivity::class.java
            EConfigType.SOCKS -> ServerSocksActivity::class.java
            EConfigType.HTTP -> ServerHttpActivity::class.java
            EConfigType.TROJAN -> ServerTrojanActivity::class.java
            EConfigType.WIREGUARD -> ServerWireguardActivity::class.java
            EConfigType.HYSTERIA2 -> ServerHysteria2Activity::class.java
            EConfigType.MASQUE -> ServerMasqueActivity::class.java
            else -> ServerHttpActivity::class.java
        }
        val intent = Intent(this, activityClass).apply {
            putExtra("guid", guid)
            putExtra("isRunning", mainViewModel.uiState.value.isRunning)
            putExtra("createConfigType", profile.configType.value)
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun setSelectServer(guid: String) {
        val selected = mainViewModel.uiState.value.selectedGuid
        if (guid != selected) {
            mainViewModel.updateSelectedGuid(guid)
            LauncherManager.restartService(this)
        }
    }

    override fun onDestroy() {
        cancelPendingStartPreparation()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
