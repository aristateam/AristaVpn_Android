package com.aristavpn.app

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import com.aristavpn.app.AppConfig.ARISTA_PACKAGE
import com.aristavpn.app.handler.AppLocaleManager
import com.aristavpn.app.handler.AristaPanelSubscriptions
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.handler.SubscriptionUpdater
import com.aristavpn.app.ui.mobile.compose.ThemeManager
import com.aristavpn.app.util.DiagnosticLogger

class AristaVpnApplication : Application() {
    companion object {
        lateinit var application: AristaVpnApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // AppCompat reads the system locale from this context on Android 12 and earlier.
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ARISTA_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        DiagnosticLogger.initialize(this)
        DiagnosticLogger.record("APP", "Application.onCreate entered")
        MmkvManager.initialize(this)
        DiagnosticLogger.record("APP", "MMKV initialized")

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)
        DiagnosticLogger.record("APP", "WorkManager initialized process=${android.os.Process.myPid()}")

        SettingsManager.initApp(this)
        AristaPanelSubscriptions.ensureInstalled(this)
        DiagnosticLogger.record("APP", "Reconciling subscription auto-update schedules")
        SubscriptionUpdater.sync(this)
        SubscriptionUpdater.clearLegacySelectedCycle(this)
        DiagnosticLogger.record("APP", "Legacy independent 15-minute cycle is disabled and cleanup was requested")

        // Initialize theme state from MMKV
        ThemeManager.refresh()
    }
}
