package com.aristavpn.app.handler

import android.content.Context
import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.entities.SubscriptionItem

internal object AristaPanelSubscriptions {
    private const val UPDATE_INTERVAL_MINUTES = 30L
    private const val INSTALLED_KEY = "aristapanel_subscription_catalog_v1_installed"
    private const val PORT_SUBSCRIPTIONS_REMOVED_KEY = "aristapanel_port_subscriptions_removed_v1"
    private const val ALL_PROTOCOL_SUBSCRIPTIONS_REMOVED_KEY = "aristapanel_all_protocol_subscriptions_removed_v1"
    private const val CUSTOM_JSON_MIGRATION_KEY = "aristapanel_custom_json_subscriptions_v1_installed"

    private data class SeedSubscription(
        val id: String,
        val remarks: String,
        val url: String,
    )

    private val catalog = listOf(
        SeedSubscription("aristapanel_custom_telegram_all", "Telegram ALL", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/All.json"),
        SeedSubscription("aristapanel_custom_telegram_vless", "Telegram VLESS", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/vless.json"),
        SeedSubscription("aristapanel_custom_telegram_vmess", "Telegram VMess", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/vmess.json"),
        SeedSubscription("aristapanel_custom_telegram_trojan", "Telegram Trojan", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/trojan.json"),
        SeedSubscription("aristapanel_custom_telegram_ss", "Telegram Shadowsocks", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/ss.json"),
        SeedSubscription("aristapanel_custom_telegram_hysteria2", "Telegram Hysteria2", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/telegram/hysteria2.json"),
        SeedSubscription("aristapanel_custom_github_all", "GitHub ALL", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/All.json"),
        SeedSubscription("aristapanel_custom_github_vless", "GitHub VLESS", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/vless.json"),
        SeedSubscription("aristapanel_custom_github_vmess", "GitHub VMess", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/vmess.json"),
        SeedSubscription("aristapanel_custom_github_trojan", "GitHub Trojan", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/trojan.json"),
        SeedSubscription("aristapanel_custom_github_ss", "GitHub Shadowsocks", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/ss.json"),
        SeedSubscription("aristapanel_custom_github_hysteria2", "GitHub Hysteria2", "https://raw.githubusercontent.com/aristateam/AristaPanel/main/Custom.json/github/hysteria2.json"),
    )

    private val legacySubscriptionIds = listOf(
        "aristapanel_anonymous",
        "aristapanel_telegram_all",
        "aristapanel_github_all",
        "aristapanel_telegram_vless",
        "aristapanel_telegram_vmess",
        "aristapanel_telegram_ss",
        "aristapanel_telegram_trojan",
        "aristapanel_telegram_hysteria2",
        "aristapanel_github_vless",
        "aristapanel_github_vmess",
        "aristapanel_github_ss",
        "aristapanel_github_trojan",
        "aristapanel_github_hysteria2",
    )

    private val removedPortSubscriptionIds = buildList {
        val ports = listOf(
            "80", "443", "8080", "8443", "8880", "2052", "2053",
            "2083", "2086", "2087", "2095", "2096", "9443", "otherports"
        )
        listOf("telegram", "github").forEach { source ->
            ports.forEach { port ->
                add("aristapanel_${source}_${port}")
            }
        }
    }

    fun ensureInstalled(context: Context) {
        if (!MmkvManager.decodeSettingsBool(PORT_SUBSCRIPTIONS_REMOVED_KEY, false)) {
            val selectedSubscriptionId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()

            removedPortSubscriptionIds.forEach { subscriptionId ->
                SubscriptionUpdater.cancelOne(context, subscriptionId)
                MmkvManager.removeSubscription(subscriptionId)
            }

            if (selectedSubscriptionId in removedPortSubscriptionIds) {
                MmkvManager.encodeSettings(AppConfig.CACHE_SUBSCRIPTION_ID, "")
            }

            MmkvManager.encodeSettings(PORT_SUBSCRIPTIONS_REMOVED_KEY, true)
        }

        if (!MmkvManager.decodeSettingsBool(ALL_PROTOCOL_SUBSCRIPTIONS_REMOVED_KEY, false)) {
            val allProtocolSubscriptionIds = listOf(
                "aristapanel_telegram_all",
                "aristapanel_github_all",
            )
            val selectedSubscriptionId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()

            allProtocolSubscriptionIds.forEach { subscriptionId ->
                SubscriptionUpdater.cancelOne(context, subscriptionId)
                MmkvManager.removeSubscription(subscriptionId)
            }

            if (selectedSubscriptionId in allProtocolSubscriptionIds) {
                MmkvManager.encodeSettings(AppConfig.CACHE_SUBSCRIPTION_ID, "")
            }

            MmkvManager.encodeSettings(ALL_PROTOCOL_SUBSCRIPTIONS_REMOVED_KEY, true)
        }

        if (!MmkvManager.decodeSettingsBool(CUSTOM_JSON_MIGRATION_KEY, false)) {
            val selectedSubscriptionId =
                MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()

            legacySubscriptionIds.forEach { subscriptionId ->
                SubscriptionUpdater.cancelOne(context, subscriptionId)
                MmkvManager.removeSubscription(subscriptionId)
            }

            if (selectedSubscriptionId.isBlank() || selectedSubscriptionId in legacySubscriptionIds) {
                MmkvManager.encodeSettings(
                    AppConfig.CACHE_SUBSCRIPTION_ID,
                    "aristapanel_custom_telegram_all"
                )
            }

            MmkvManager.encodeSettings(CUSTOM_JSON_MIGRATION_KEY, true)
        }

        catalog.forEach { seed ->
            val existing = MmkvManager.decodeSubscription(seed.id)
            if (existing == null) {
                MmkvManager.encodeSubscription(
                    seed.id,
                    SubscriptionItem(
                        remarks = seed.remarks,
                        url = seed.url,
                        enabled = true,
                        autoUpdate = true,
                        updateInterval = UPDATE_INTERVAL_MINUTES,
                    )
                )
            } else if (existing.url != seed.url) {
                existing.url = seed.url
                MmkvManager.encodeSubscription(seed.id, existing)
            }
        }
        MmkvManager.decodeSubscriptions().forEach { subCache ->
            val subscription = subCache.subscription
            if (subscription.url.isNotBlank() &&
                (!subscription.enabled || !subscription.autoUpdate || subscription.updateInterval != UPDATE_INTERVAL_MINUTES)
            ) {
                MmkvManager.encodeSubscription(
                    subCache.guid,
                    subscription.copy(
                        enabled = true,
                        autoUpdate = true,
                        updateInterval = UPDATE_INTERVAL_MINUTES,
                    )
                )
            }
        }
        MmkvManager.encodeSettings(INSTALLED_KEY, true)
    }
}
