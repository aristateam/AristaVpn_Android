package com.aristavpn.app.core.sni

import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SniBypassEligibilityTest {
    @Test
    fun acceptsTlsTcpVlessWithDomainSni() {
        val profile = ProfileItem.create(EConfigType.VLESS).apply {
            server = "192.0.2.10"
            serverPort = "443"
            security = "tls"
            network = "tcp"
            sni = "edge.example.com"
        }
        assertTrue(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsReality() {
        val profile = compatibleProfile().apply { security = "reality" }
        assertFalse(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsUdpTransport() {
        val profile = compatibleProfile().apply { network = "kcp" }
        assertFalse(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsMissingSniOnIpEndpoint() {
        val profile = compatibleProfile().apply {
            server = "192.0.2.10"
            sni = null
            host = null
        }
        assertFalse(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsEchAndVisionFlow() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            echConfigList = "encoded-ech-config"
        }))
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            flow = "xtls-rprx-vision"
        }))
    }

    @Test
    fun rejectsInvalidPort() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            serverPort = "70000"
        }))
    }

    @Test
    fun rejectsWhenExistingFragmentModeIsEnabled() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile(), fragmentEnabled = true))
    }

    private fun compatibleProfile() = ProfileItem.create(EConfigType.VLESS).apply {
        server = "edge.example.com"
        serverPort = "443"
        security = "tls"
        network = "tcp"
    }
}
