package com.aristavpn.app.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreTestServiceScopeTest {

    @Test
    fun rejectsRequestsWithoutASelectedSubscription() {
        assertEquals(
            emptyList<String>(),
            resolveRealPingTestGuids(
                subscriptionId = "",
                requestedGuids = listOf("server-a", "server-b"),
                subscriptionGuids = listOf("server-a", "server-b"),
            ),
        )
    }

    @Test
    fun defaultsToAllServersWithinTheSelectedSubscriptionOnly() {
        assertEquals(
            listOf("server-a", "server-b"),
            resolveRealPingTestGuids(
                subscriptionId = "subscription-a",
                requestedGuids = emptyList(),
                subscriptionGuids = listOf("server-a", "server-b"),
            ),
        )
    }

    @Test
    fun filtersRequestedServersToTheSelectedSubscription() {
        assertEquals(
            listOf("server-a"),
            resolveRealPingTestGuids(
                subscriptionId = "subscription-a",
                requestedGuids = listOf("server-a", "server-from-b"),
                subscriptionGuids = listOf("server-a", "server-b"),
            ),
        )
    }
}
