package com.aristavpn.app.handler

import android.content.Context
import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.entities.SubscriptionItem

internal object AristaPanelSubscriptions {
    private const val UPDATE_INTERVAL_MINUTES = 30L
    private const val INSTALLED_KEY = "aristapanel_subscription_catalog_v1_installed"
    private const val PORT_SUBSCRIPTIONS_REMOVED_KEY = "aristapanel_port_subscriptions_removed_v1"
    private const val ALL_PROTOCOL_SUBSCRIPTIONS_REMOVED_KEY = "aristapanel_all_protocol_subscriptions_removed_v1"
    private const val ANONYMOUS_SUBSCRIPTION_INSTALLED_KEY = "anonymous_subscription_v1_installed"

    private data class SeedSubscription(
        val id: String,
        val remarks: String,
        val url: String,
    )

    private val catalog = listOf(
        SeedSubscription("aristapanel_telegram_vless", "Telegram VLESS", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/telegram/vless.txt"),
        SeedSubscription("aristapanel_telegram_vmess", "Telegram VMess", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/telegram/vmess.txt"),
        SeedSubscription("aristapanel_telegram_ss", "Telegram Shadowsocks", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/telegram/ss.txt"),
        SeedSubscription("aristapanel_telegram_trojan", "Telegram Trojan", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/telegram/trojan.txt"),
        SeedSubscription("aristapanel_telegram_hysteria2", "Telegram Hysteria2", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/telegram/hysteria2.txt"),
        SeedSubscription("aristapanel_github_vless", "GitHub VLESS", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/github/vless.txt"),
        SeedSubscription("aristapanel_github_vmess", "GitHub VMess", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/github/vmess.txt"),
        SeedSubscription("aristapanel_github_ss", "GitHub Shadowsocks", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/github/ss.txt"),
        SeedSubscription("aristapanel_github_trojan", "GitHub Trojan", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/github/trojan.txt"),
        SeedSubscription("aristapanel_github_hysteria2", "GitHub Hysteria2", "https://github.com/aristateam/AristaPanel/raw/refs/heads/main/Security.txt/github/hysteria2.txt"),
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

        if (!MmkvManager.decodeSettingsBool(ANONYMOUS_SUBSCRIPTION_INSTALLED_KEY, false)) {
            val subscriptionId = "aristapanel_anonymous"
            if (MmkvManager.decodeSubscription(subscriptionId) == null) {
                MmkvManager.encodeSubscription(
                    subscriptionId,
                    SubscriptionItem(
                        remarks = "Anonymous",
                        url = "https://raw.githubusercontent.com/4n0nymou3/l-link-configuration-toolkit/main/subscription/sub.txt",
                        enabled = true,
                        autoUpdate = true,
                        updateInterval = 30L,
                    )
                )
            }
            MmkvManager.encodeSettings(ANONYMOUS_SUBSCRIPTION_INSTALLED_KEY, true)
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
                // Keep user preferences and subscription metadata; migrate only the source URL.
                existing.url = seed.url
                MmkvManager.encodeSubscription(seed.id, existing)
            }
        }
        MmkvManager.encodeSettings(INSTALLED_KEY, true)
    }
}
