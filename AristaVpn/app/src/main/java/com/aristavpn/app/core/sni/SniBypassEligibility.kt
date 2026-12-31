package com.aristavpn.app.core.sni

import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.entities.ProfileEntry
import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.extension.isComplexType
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

    fun selectSubscriptionCandidates(
        selectedGuid: String,
        selected: ProfileItem,
        allEntries: List<ProfileEntry>
    ): List<ProfileEntry> {
        if (selected.subscriptionId.isBlank()) {
            return listOf(ProfileEntry(selectedGuid, selected))
        }
        return allEntries.asSequence()
            .filter { it.profile.subscriptionId == selected.subscriptionId }
            .filter { !it.profile.configType.isComplexType() }
            .distinctBy { it.guid }
            .toList()
    }

    fun isCompatible(profile: ProfileItem, fragmentEnabled: Boolean = false): Boolean {
        if (fragmentEnabled || profile.configType !in supportedProtocols) return false
        val port = profile.serverPort?.toIntOrNull() ?: return false
        if (port !in 1..65535) return false
        if (!profile.security.equals("tls", ignoreCase = true)) return false
        if (!profile.flow.isNullOrBlank()) return false
        if (!profile.echConfigList.isNullOrBlank()) return false
        if (!profile.browserDialerMode.isNullOrBlank()) return false
        if (!profile.proxyChainProfileList.isNullOrEmpty()) return false
        if (!profile.finalMask.isNullOrBlank()) return false

        val network = profile.network?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "tcp"
        if (network !in supportedNetworks) return false

        val explicitSni = profile.sni?.takeIf { it.isNotEmpty() }
        if (explicitSni != null) return isValidServerName(explicitSni)

        val transportSni = when {
            network == "grpc" -> profile.authority
            network == "h2" || network == "http" ||
                (network == "tcp" && profile.headerType == AppConfig.HEADER_TYPE_HTTP) ->
                profile.host
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.firstOrNull { it.isNotEmpty() }
            else -> profile.host
        }
        val derivedSni = transportSni
            ?.takeIf { it.isNotBlank() }
            ?.takeIf { isValidServerName(it) }
        return isValidServerName(derivedSni ?: profile.server)
    }

    fun isValidServerName(value: String?): Boolean {
        val host = value ?: return false
        if (host.isEmpty() || host.length > 253 || host != host.trim() ||
            host.endsWith('.') || Utils.isPureIpAddress(host)
        ) return false
        if (!host.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-'
            }
        ) return false

        return host.split('.').all { label ->
            label.isNotEmpty() &&
                label.length <= 63 &&
                label.first() != '-' &&
                label.last() != '-'
        }
    }
}
