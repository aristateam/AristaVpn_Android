package com.aristavpn.app.core

import com.google.gson.JsonParser
import com.aristavpn.app.dto.V2rayConfig
import com.aristavpn.app.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class CoreOutboundBuilderTlsCompatibilityTest {

    @Test
    fun tlsSettingsExposeOnlyCurrentXrayCertificateVerificationFields() {
        val settings = V2rayConfig.OutboundBean.StreamSettingsBean.TlsSettingsBean(
            serverName = "vmess.example.com",
            verifyPeerCertByName = "vmess.example.com",
            pinnedPeerCertSha256 = "0123456789abcdef"
        )

        val tls = JsonParser.parseString(JsonUtil.toJson(settings)).asJsonObject

        assertFalse(tls.has("allowInsecure"))
        assertEquals("vmess.example.com", tls.get("verifyPeerCertByName").asString)
        assertEquals("0123456789abcdef", tls.get("pinnedPeerCertSha256").asString)
    }
}
