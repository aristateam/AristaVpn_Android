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

    private inline fun <T> startupStep(name: String, block: () -> T): T {
        DiagnosticLogger.record("APP_STARTUP", "step started name=$name")
        return try {
            block().also {
                DiagnosticLogger.record("APP_STARTUP", "step completed name=$name")
            }
        } catch (error: Throwable) {
            DiagnosticLogger.failure("APP_STARTUP", "step failed name=$name", error)
            throw error
        }
    }

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        DiagnosticLogger.initialize(this)
        DiagnosticLogger.record("APP_STARTUP", "Application.onCreate entered process=${android.os.Process.myPid()}")
        startupStep("MMKV.initialize") { MmkvManager.initialize(this) }
        startupStep("AppLocaleManager.initialize") { AppLocaleManager.initialize(this) }

        // Initialize WorkManager with the custom configuration.
        startupStep("WorkManager.initialize") { WorkManager.initialize(this, workManagerConfiguration) }
        startupStep("SettingsManager.initApp") { SettingsManager.initApp(this) }
        startupStep("AristaPanelSubscriptions.ensureInstalled") { AristaPanelSubscriptions.ensureInstalled(this) }
        startupStep("SubscriptionUpdater.sync") { SubscriptionUpdater.sync(this) }
        startupStep("SubscriptionUpdater.clearLegacySelectedCycle") { SubscriptionUpdater.clearLegacySelectedCycle(this) }

        // Initialize theme state from MMKV.
        startupStep("ThemeManager.refresh") { ThemeManager.refresh() }
        DiagnosticLogger.record("APP_STARTUP", "Application.onCreate completed")
    }
}
