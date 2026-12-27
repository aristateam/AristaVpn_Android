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

    @Test
    fun selectsTheServerWithTheLowestSuccessfulRealDelay() {
        assertEquals(
            "fastest",
            resolveBestTestedServer(
                serverGuids = listOf("slow", "invalid", "untested", "fastest"),
                delayForGuid = { guid ->
                    when (guid) {
                        "slow" -> 180L
                        "invalid" -> -1L
                        "untested" -> 0L
                        "fastest" -> 42L
                        else -> null
                    }
                },
            ),
        )
    }

    @Test
    fun returnsNoBestServerWhenThereIsNoSuccessfulRealDelay() {
        assertEquals(
            null,
            resolveBestTestedServer(
                serverGuids = listOf("invalid", "untested"),
                delayForGuid = { guid -> if (guid == "invalid") -1L else 0L },
            ),
        )
    }
    @Test
    fun disabledSubscriptionIsNotEligibleForAutomaticScheduling() {
        assertEquals(
            false,
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-a",
                autoUpdate = true,
                url = "https://example.invalid/sub",
                enabled = false,
            ),
        )
    }

}
