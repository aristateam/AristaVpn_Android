package com.aristavpn.app.handler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionUpdaterScopeTest {

    @Test
    fun schedulesAutoUpdateForTheSelectedSubscription() {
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
    fun rejectsAutoUpdateForANonSelectedSubscription() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "subscription-b",
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun rejectsSchedulingWhenThereIsNoSelectedSubscription() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                subscriptionId = "subscription-a",
                selectedSubscriptionId = "",
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun respectsTheAutoUpdateSetting() {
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
