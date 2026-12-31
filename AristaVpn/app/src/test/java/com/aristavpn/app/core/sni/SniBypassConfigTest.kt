package com.aristavpn.app.core.sni

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SniBypassConfigTest {
    @Test
    fun collectsOnlyMainProxyOutbounds() {
        val config = """
            {
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "vless",
                  "settings": {"vnext": [{"address": "edge.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {"serverName": "edge.example.com"}
                  }
                },
                {
                  "tag": "proxy-proxy-1-node-a",
                  "protocol": "vmess",
                  "settings": {"vnext": [{"address": "node-a.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "ws",
                    "security": "tls",
                    "tlsSettings": {"serverName": "node-a.example.com"}
                  }
                },
                {
                  "tag": "proxy-proxy-unrelated",
                  "protocol": "vless",
                  "settings": {"vnext": [{"address": "unrelated.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {"serverName": "unrelated.example.com"}
                  }
                },
                {
                  "tag": "proxy-routing-1",
                  "protocol": "trojan",
                  "settings": {"servers": [{"address": "routing.example.com"}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {"serverName": "routing.example.com"}
                  }
                }
              ]
            }
        """.trimIndent()

        assertEquals(
            listOf("proxy", "proxy-proxy-1-node-a"),
            SniBypassConfig.collectEligibleOutboundTags(config, "proxy")
        )
    }

    @Test
    fun usesDomainEndpointWhenTlsServerNameIsImplicit() {
        val config = """
            {
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "trojan",
                  "settings": {"servers": [{"address": "implicit.example.com"}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {}
                  }
                }
              ]
            }
        """.trimIndent()

        assertEquals(
            listOf("proxy"),
            SniBypassConfig.collectEligibleOutboundTags(config, "proxy")
        )
    }

    @Test
    fun excludesUnsupportedOrChainedOutbounds() {
        val config = """
            {
              "outbounds": [
                {
                  "tag": "proxy-proxy-1-reality",
                  "protocol": "vless",
                  "settings": {"vnext": [{"address": "reality.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "reality",
                    "realitySettings": {"serverName": "reality.example.com"}
                  }
                },
                {
                  "tag": "proxy-proxy-2-udp",
                  "protocol": "vless",
                  "settings": {"vnext": [{"address": "udp.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "quic",
                    "security": "tls",
                    "tlsSettings": {"serverName": "udp.example.com"}
                  }
                },
                {
                  "tag": "proxy-proxy-3-chained",
                  "protocol": "vless",
                  "settings": {"vnext": [{"address": "chain.example.com", "users": [{}]}]},
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {"serverName": "chain.example.com"},
                    "sockopt": {"dialerProxy": "proxy-proxy-1-node"}
                  }
                }
              ]
            }
        """.trimIndent()

        assertEquals(emptyList<String>(), SniBypassConfig.collectEligibleOutboundTags(config, "proxy"))
    }
}
