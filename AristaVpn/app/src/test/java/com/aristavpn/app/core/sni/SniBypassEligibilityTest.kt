package com.aristavpn.app.core.sni

import com.aristavpn.app.dto.entities.ProfileEntry
import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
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
    fun standaloneProfileDoesNotSelectOtherUnsubscribedProfiles() {
        val selected = compatibleProfile()
        val other = compatibleProfile()
        val entries = listOf(
            ProfileEntry("selected", selected),
            ProfileEntry("other", other)
        )

        val candidates = SniBypassEligibility.selectSubscriptionCandidates("selected", selected, entries)

        assertEquals(listOf("selected"), candidates.map { it.guid })
    }

    @Test
    fun selectsOnlyProfilesFromTheSelectedSubscription() {
        val selected = compatibleProfile().apply { subscriptionId = "sub-a" }
        val sameSubscription = compatibleProfile().apply { subscriptionId = "sub-a" }
        val otherSubscription = compatibleProfile().apply { subscriptionId = "sub-b" }
        val entries = listOf(
            ProfileEntry("selected", selected),
            ProfileEntry("same", sameSubscription),
            ProfileEntry("other", otherSubscription)
        )

        val candidates = SniBypassEligibility.selectSubscriptionCandidates("selected", selected, entries)

        assertEquals(listOf("selected", "same"), candidates.map { it.guid })
    }

    @Test
    fun fallsBackToDomainEndpointWhenTransportHostIsNotAValidSni() {
        val profile = compatibleProfile().apply {
            server = "edge.example.com"
            host = "192.0.2.20"
            sni = null
        }
        assertTrue(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun acceptsGrpcAuthorityAsSni() {
        val profile = compatibleProfile().apply {
            server = "192.0.2.10"
            network = "grpc"
            authority = "grpc.example.com"
        }
        assertTrue(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsCommaSeparatedExplicitSniBecauseXrayUsesItVerbatim() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            sni = "one.example.com,two.example.com"
        }))
    }

    @Test
    fun rejectsExplicitSniWithSurroundingWhitespace() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            sni = " edge.example.com "
        }))
    }

    @Test
    fun rejectsNonAsciiSniThatTheTcpParserCannotValidate() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            sni = "tést.example"
        }))
    }

    @Test
    fun usesTheFirstHostForHttpAndH2Transports() {
        val h2 = compatibleProfile().apply {
            network = "h2"
            host = "one.example.com, two.example.com"
        }
        val tcpHttp = compatibleProfile().apply {
            network = "tcp"
            headerType = "http"
            host = "one.example.com, two.example.com"
        }
        assertTrue(SniBypassEligibility.isCompatible(h2))
        assertTrue(SniBypassEligibility.isCompatible(tcpHttp))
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
    fun rejectsProfilesWithExplicitProxyChains() {
        val profile = compatibleProfile().apply {
            proxyChainProfileList = listOf("upstream")
        }
        assertFalse(SniBypassEligibility.isCompatible(profile))
    }

    @Test
    fun rejectsBrowserDialerAndFinalMaskProfiles() {
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            browserDialerMode = "okhttp"
        }))
        assertFalse(SniBypassEligibility.isCompatible(compatibleProfile().apply {
            finalMask = "{\"udp\":[]}"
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
