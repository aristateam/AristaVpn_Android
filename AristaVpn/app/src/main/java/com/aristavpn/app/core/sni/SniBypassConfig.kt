package com.aristavpn.app.core.sni

import com.google.gson.JsonArray
import com.google.gson.JsonParser

object SniBypassConfig {
    private val supportedProtocols = setOf("vmess", "vless", "trojan", "shadowsocks")
    private val supportedNetworks = setOf("tcp", "ws", "httpupgrade", "grpc", "h2", "http", "xhttp")

    fun collectEligibleOutboundTags(configContent: String, primaryTag: String): List<String> {
        val root = runCatching { JsonParser.parseString(configContent) }.getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return emptyList()
        val outbounds = root.get("outbounds")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return emptyList()

        val tags = linkedSetOf<String>()
        outbounds.forEach { element ->
            val outbound = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val tag = outbound.stringValue("tag")?.takeIf { it.isNotBlank() } ?: return@forEach
            val primaryMemberTagPattern = Regex("^${Regex.escape(primaryTag)}-${Regex.escape(primaryTag)}-[1-9][0-9]*-.*$")
            if (tag != primaryTag && !primaryMemberTagPattern.matches(tag)) return@forEach
            val protocol = outbound.stringValue("protocol")?.lowercase() ?: return@forEach
            if (protocol !in supportedProtocols) return@forEach
            val settings = outbound.get("settings")?.takeIf { it.isJsonObject }?.asJsonObject
            if (settings?.hasFlow() == true) return@forEach

            val stream = outbound.get("streamSettings")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?: return@forEach
            val network = stream.stringValue("network")?.lowercase() ?: "tcp"
            if (network !in supportedNetworks) return@forEach
            if (!stream.stringValue("security").equals("tls", ignoreCase = true)) return@forEach
            if (stream.get("finalmask")?.isJsonNull == false) return@forEach
            val sockopt = stream.get("sockopt")?.takeIf { it.isJsonObject }?.asJsonObject
            if (!sockopt?.stringValue("dialerProxy").isNullOrBlank()) return@forEach

            val tls = stream.get("tlsSettings")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?: return@forEach
            if (!tls.stringValue("echConfigList").isNullOrBlank()) return@forEach
            val serverName = tls.stringValue("serverName")
                ?.takeIf { it.isNotBlank() }
                ?: outbound.serverAddress(protocol)
            if (SniBypassEligibility.isValidServerName(serverName)) {
                tags.add(tag)
            }
        }
        return tags.toList()
    }

    fun encodeTagsJson(tags: List<String>): String {
        val array = JsonArray()
        tags.forEach { array.add(it) }
        return array.toString()
    }

    private fun com.google.gson.JsonObject.serverAddress(protocol: String): String? {
        val settings = get("settings")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val listName = if (protocol == "vmess" || protocol == "vless") "vnext" else "servers"
        return settings.get(listName)
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?.firstOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.stringValue("address")
    }

    private fun com.google.gson.JsonObject.hasFlow(): Boolean {
        if (!stringValue("flow").isNullOrBlank()) return true
        val vnext = get("vnext")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        return vnext.any { server ->
            val users = server.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.get("users")
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
                ?: return@any false
            users.any { user ->
                user.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.stringValue("flow")
                    ?.isNotBlank() == true
            }
        }
    }

    private fun com.google.gson.JsonObject.stringValue(name: String): String? =
        get(name)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
}
