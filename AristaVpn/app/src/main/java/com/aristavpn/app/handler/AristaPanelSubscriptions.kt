package com.aristavpn.app.handler

import com.aristavpn.app.dto.entities.SubscriptionItem

/**
 * Built-in AristaPanel subscription catalog.
 *
 * Stable IDs make initialization idempotent: existing user edits and custom subscriptions
 * are preserved, while newly added catalog entries are added on the next app launch.
 */
internal object AristaPanelSubscriptions {
    private const val UPDATE_INTERVAL_MINUTES = 30L
    private const val INSTALLED_KEY = "aristapanel_subscription_catalog_v1_installed"

    private data class SeedSubscription(
        val id: String,
        val remarks: String,
        val url: String,
    )

    private val catalog = listOf(
        SeedSubscription("aristapanel_telegram_vless", "Telegram VLESS", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/vless/ALL.txt"),
        SeedSubscription("aristapanel_telegram_vmess", "Telegram VMess", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/vmess/ALL.txt"),
        SeedSubscription("aristapanel_telegram_ss", "Telegram Shadowsocks", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/ss/ALL.txt"),
        SeedSubscription("aristapanel_telegram_trojan", "Telegram Trojan", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/trojan/ALL.txt"),
        SeedSubscription("aristapanel_telegram_hysteria2", "Telegram Hysteria2", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/hysteria2/ALL.txt"),
        SeedSubscription("aristapanel_telegram_all", "Telegram All Protocols", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/telegram/ALL/ALL.txt"),
        SeedSubscription("aristapanel_github_vless", "GitHub VLESS", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/vless/ALL.txt"),
        SeedSubscription("aristapanel_github_vmess", "GitHub VMess", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/vmess/ALL.txt"),
        SeedSubscription("aristapanel_github_ss", "GitHub Shadowsocks", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/ss/ALL.txt"),
        SeedSubscription("aristapanel_github_trojan", "GitHub Trojan", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/trojan/ALL.txt"),
        SeedSubscription("aristapanel_github_hysteria2", "GitHub Hysteria2", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/hysteria2/ALL.txt"),
        SeedSubscription("aristapanel_github_all", "GitHub All Protocols", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/configs.txt/github/ALL/ALL.txt"),
        SeedSubscription("aristapanel_telegram_80", "Telegram Port 80", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_80.txt"),
        SeedSubscription("aristapanel_telegram_443", "Telegram Port 443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_443.txt"),
        SeedSubscription("aristapanel_telegram_8080", "Telegram Port 8080", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_8080.txt"),
        SeedSubscription("aristapanel_telegram_8443", "Telegram Port 8443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_8443.txt"),
        SeedSubscription("aristapanel_telegram_8880", "Telegram Port 8880", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_8880.txt"),
        SeedSubscription("aristapanel_telegram_2052", "Telegram Port 2052", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2052.txt"),
        SeedSubscription("aristapanel_telegram_2053", "Telegram Port 2053", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2053.txt"),
        SeedSubscription("aristapanel_telegram_2083", "Telegram Port 2083", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2083.txt"),
        SeedSubscription("aristapanel_telegram_2086", "Telegram Port 2086", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2086.txt"),
        SeedSubscription("aristapanel_telegram_2087", "Telegram Port 2087", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2087.txt"),
        SeedSubscription("aristapanel_telegram_2095", "Telegram Port 2095", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2095.txt"),
        SeedSubscription("aristapanel_telegram_2096", "Telegram Port 2096", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_2096.txt"),
        SeedSubscription("aristapanel_telegram_9443", "Telegram Port 9443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/port_9443.txt"),
        SeedSubscription("aristapanel_telegram_otherports", "Telegram Other Ports", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/telegram/other_ports.txt"),
        SeedSubscription("aristapanel_github_80", "GitHub Port 80", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_80.txt"),
        SeedSubscription("aristapanel_github_443", "GitHub Port 443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_443.txt"),
        SeedSubscription("aristapanel_github_8080", "GitHub Port 8080", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_8080.txt"),
        SeedSubscription("aristapanel_github_8443", "GitHub Port 8443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_8443.txt"),
        SeedSubscription("aristapanel_github_8880", "GitHub Port 8880", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_8880.txt"),
        SeedSubscription("aristapanel_github_2052", "GitHub Port 2052", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2052.txt"),
        SeedSubscription("aristapanel_github_2053", "GitHub Port 2053", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2053.txt"),
        SeedSubscription("aristapanel_github_2083", "GitHub Port 2083", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2083.txt"),
        SeedSubscription("aristapanel_github_2086", "GitHub Port 2086", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2086.txt"),
        SeedSubscription("aristapanel_github_2087", "GitHub Port 2087", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2087.txt"),
        SeedSubscription("aristapanel_github_2095", "GitHub Port 2095", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2095.txt"),
        SeedSubscription("aristapanel_github_2096", "GitHub Port 2096", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_2096.txt"),
        SeedSubscription("aristapanel_github_9443", "GitHub Port 9443", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/port_9443.txt"),
        SeedSubscription("aristapanel_github_otherports", "GitHub Other Ports", "https://raw.githubusercontent.com/aristateam/AristaPanel/refs/heads/main/port.txt/github/other_ports.txt"),
    )

    fun ensureInstalled() {
        if (MmkvManager.decodeSettingsBool(INSTALLED_KEY, false)) return

        catalog.forEach { seed ->
            if (MmkvManager.decodeSubscription(seed.id) == null) {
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
            }
        }
        MmkvManager.encodeSettings(INSTALLED_KEY, true)
    }
}
