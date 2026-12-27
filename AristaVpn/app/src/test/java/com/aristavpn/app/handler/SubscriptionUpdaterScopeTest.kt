package com.aristavpn.app.handler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionUpdaterScopeTest {

    @Test
    fun schedulesAutoUpdateForSelectedSubscription() {
        assertTrue(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-a",
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun schedulesAutoUpdateForNonSelectedSubscription() {
        assertTrue(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-b",
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun doesNotRequireASelectedSubscription() {
        assertTrue(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "",
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun respectsDisabledAutoUpdate() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-a",
                autoUpdate = false,
                url = "https://example.com/subscription.txt",
            )
        )
    }


    @Test
    fun selectedCycleRunsConfiguredPostUpdateActions() {
        assertTrue(shouldRunSelectedSubscriptionPostUpdateActions(
            selectedOnly = true,
            autoTestAfterUpdate = true
        ))
    }

    @Test
    fun standardSubscriptionUpdatesDoNotRunRealDelayBatch() {
        assertFalse(shouldRunSelectedSubscriptionPostUpdateActions(
            selectedOnly = false,
            autoTestAfterUpdate = true
        ))
    }

    @Test
    fun selectedCycleRespectsDisabledAutoTestSetting() {
        assertFalse(shouldRunSelectedSubscriptionPostUpdateActions(
            selectedOnly = true,
            autoTestAfterUpdate = false
        ))
    }

    @Test
    fun rejectsSubscriptionsWithoutAUrl() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-a",
                autoUpdate = true,
                url = "",
            )
        )
    }
}
