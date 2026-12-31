package com.aristavpn.app.core.sni

import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.util.Utils

object SniBypassEligibility {
    private val supportedProtocols = setOf(
        EConfigType.VMESS,
        EConfigType.VLESS,
        EConfigType.TROJAN,
        EConfigType.SHADOWSOCKS
    )

    private val supportedNetworks = setOf(
        "tcp",
        "ws",
        "httpupgrade",
        "grpc",
        "h2",
        "http",
        "xhttp"
    )

    fun isCompatible(profile: ProfileItem, fragmentEnabled: Boolean = false): Boolean {
        if (fragmentEnabled || profile.configType !in supportedProtocols) return false
        val port = profile.serverPort?.toIntOrNull() ?: return false
        if (port !in 1..65535) return false
        if (!profile.security.equals("tls", ignoreCase = true)) return false
        if (!profile.flow.isNullOrBlank()) return false
        if (!profile.echConfigList.isNullOrBlank()) return false
        if (!profile.browserDialerMode.isNullOrBlank()) return false
        if (!profile.finalMask.isNullOrBlank()) return false

        val network = profile.network?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "tcp"
        if (network !in supportedNetworks) return false

        val serverName = profile.sni
            ?.takeIf { it.isNotBlank() }
            ?.substringBefore(',')
            ?: profile.host
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore(',')
            ?: profile.server

        return isValidServerName(serverName)
    }

    fun isValidServerName(value: String?): Boolean {
        val trimmed = value?.trim() ?: return false
        if (trimmed.endsWith('.')) return false
        val host = trimmed.lowercase()
        if (host.isEmpty() || host.length > 253 || Utils.isPureIpAddress(host)) return false

        return host.split('.').all { label ->
            label.isNotEmpty() &&
                label.length <= 63 &&
                label.first() != '-' &&
                label.last() != '-' &&
                label.all { character ->
                    character in 'a'..'z' || character in '0'..'9' || character == '-'
                }
        }
    }
}
