package com.aristavpn.app.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SubscriptionUpdateScopeTest {

    @Test
    fun selectedOnlyRequestKeepsOnlyTheCurrentlySelectedSubscription() {
        assertEquals(
            listOf("subscription-b"),
            resolveSubscriptionUpdateTargets(
                requestedSubIds = listOf("subscription-a", "subscription-b", "subscription-c"),
                currentlySelectedId = "subscription-b",
                selectedOnly = true,
            ),
        )
    }

    @Test
    fun selectedOnlyRequestIsRejectedWhenSelectionChangedBeforeExecution() {
        assertEquals(
            emptyList<String>(),
            resolveSubscriptionUpdateTargets(
                requestedSubIds = listOf("subscription-a"),
                currentlySelectedId = "subscription-b",
                selectedOnly = true,
            ),
        )
    }

    @Test
    fun automaticUpdateRequestsCanStillTargetTheirOwnSubscriptions() {
        assertEquals(
            listOf("subscription-a", "subscription-b"),
            resolveSubscriptionUpdateTargets(
                requestedSubIds = listOf("subscription-a", "subscription-b", "subscription-a"),
                currentlySelectedId = "subscription-c",
                selectedOnly = false,
            ),
        )
    }
}
