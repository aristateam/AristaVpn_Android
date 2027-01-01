package com.aristavpn.app.handler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionUpdaterScopeTest {

    @Test
    fun schedulesAutoUpdateForEveryEnabledSubscription() {
        assertTrue(
            shouldScheduleSubscriptionAutoUpdate(
                enabled = true,
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun doesNotRequireTheSubscriptionToBeSelected() {
        assertTrue(
            shouldScheduleSubscriptionAutoUpdate(
                enabled = true,
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun rejectsDisabledSubscriptions() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                enabled = false,
                autoUpdate = true,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun respectsTheAutoUpdateSetting() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                enabled = true,
                autoUpdate = false,
                url = "https://example.com/subscription.txt",
            )
        )
    }

    @Test
    fun rejectsSubscriptionsWithoutAUrl() {
        assertFalse(
            shouldScheduleSubscriptionAutoUpdate(
                enabled = true,
                autoUpdate = true,
                url = "",
            )
        )
    }
}
