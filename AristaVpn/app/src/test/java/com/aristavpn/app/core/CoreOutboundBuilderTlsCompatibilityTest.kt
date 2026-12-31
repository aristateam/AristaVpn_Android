package com.aristavpn.app.core

import com.google.gson.JsonParser
import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

class CoreOutboundBuilderTlsCompatibilityTest {

    @Test
    fun tlsSettingsOmitRemovedAllowInsecureAndKeepModernVerificationFields() {
        val profile = ProfileItem.create(EConfigType.VMESS).apply {
            server = "vmess.example.com"
            security = AppConfig.TLS
            insecure = true // legacy share-link metadata must not become an Xray TLS option
            verifyPeerCertByName = "vmess.example.com"
            pinnedCA256 = "0123456789abcdef"
            finalMask = "{}" // avoid applying the optional global fragment setting
        }
        val stream = com.aristavpn.app.dto.V2rayConfig.OutboundBean.StreamSettingsBean()

        CoreOutboundBuilder.populateTlsSettings(stream, profile, null)

        val tls = JsonParser.parseString(JsonUtil.toJson(stream))
            .asJsonObject.getAsJsonObject("tlsSettings")
        assertFalse(tls.has("allowInsecure"))
        assertEquals("vmess.example.com", tls.get("verifyPeerCertByName").asString)
        assertEquals("0123456789abcdef", tls.get("pinnedPeerCertSha256").asString)
    }

    @Test
    fun trojanOutboundForcesTlsEvenWhenStoredProfileSaysNone() {
        val profile = ProfileItem.create(EConfigType.TROJAN).apply {
            server = "trojan.example.com"
            serverPort = "443"
            password = "password"
            security = "none"
            finalMask = "{}"
        }

        val outbound = requireNotNull(CoreOutboundBuilder.toOutboundTrojan(profile))

        assertEquals(AppConfig.TLS, outbound.streamSettings?.security)
        assertNotNull(outbound.streamSettings?.tlsSettings)
    }

    @Test
    fun hysteria2OutboundForcesTlsEvenWhenStoredProfileSaysNone() {
        val profile = ProfileItem.create(EConfigType.HYSTERIA2).apply {
            server = "hysteria.example.com"
            serverPort = "443"
            password = "password"
            security = "none"
            finalMask = "{}"
        }

        val outbound = requireNotNull(CoreOutboundBuilder.toOutboundHysteria2(profile))

        assertEquals(AppConfig.TLS, outbound.streamSettings?.security)
        assertNotNull(outbound.streamSettings?.tlsSettings)
    }
}
