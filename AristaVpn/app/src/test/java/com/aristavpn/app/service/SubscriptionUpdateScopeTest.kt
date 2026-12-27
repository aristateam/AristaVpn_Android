package com.aristavpn.app.service

import com.aristavpn.app.dto.SubscriptionUpdateResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
    fun failedSubscriptionUpdateDoesNotEnterRealDelayPipeline() {
        assertFalse(
            hasSuccessfulSubscriptionUpdate(
                updateRequested = true,
                result = SubscriptionUpdateResult(configCount = 0, successCount = 0, failureCount = 1),
            )
        )
    }

    @Test
    fun skippedSubscriptionUpdateDoesNotCountAsFreshSuccess() {
        assertFalse(
            hasSuccessfulSubscriptionUpdate(
                updateRequested = false,
                result = SubscriptionUpdateResult(configCount = 12, successCount = 1),
            )
        )
    }

    @Test
    fun successfulSubscriptionUpdateRequiresParsedConfigs() {
        assertTrue(
            hasSuccessfulSubscriptionUpdate(
                updateRequested = true,
                result = SubscriptionUpdateResult(configCount = 12, successCount = 1),
            )
        )
        assertFalse(
            hasSuccessfulSubscriptionUpdate(
                updateRequested = true,
                result = SubscriptionUpdateResult(configCount = 0, successCount = 1),
            )
        )
    }

    @Test
    fun fastestNodeUsesOnlyPositiveResultsFromThisSubscriptionBatch() {
        assertEquals(
            "node-fast",
            selectFastestSuccessfulServer(
                subscriptionGuids = listOf("node-slow", "node-failed", "node-fast"),
                batchResults = mapOf(
                    "node-slow" to 240L,
                    "node-failed" to -1L,
                    "node-fast" to 80L,
                    "other-subscription-node" to 1L,
                ),
            ),
        )
    }

    @Test
    fun fastestNodeIsNullWhenBatchHasNoSuccessfulResults() {
        assertEquals(
            null,
            selectFastestSuccessfulServer(
                subscriptionGuids = listOf("node-failed", "node-zero"),
                batchResults = mapOf("node-failed" to -1L, "node-zero" to 0L),
            ),
        )
    }

    @Test
    fun sortingUsesBatchResultsAndKeepsFailedNodesAtTheEnd() {
        assertEquals(
            listOf("fast", "slow", "failed", "not-tested"),
            sortServerGuidsByBatchResults(
                subscriptionGuids = listOf("slow", "failed", "fast", "not-tested"),
                batchResults = mapOf("slow" to 200L, "failed" to -1L, "fast" to 50L),
            ),
        )
    }

}
