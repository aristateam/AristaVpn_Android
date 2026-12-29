package com.aristavpn.app.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AllProfilesPingScopeTest {

    @Test
    fun includesProfilesFromEverySubscriptionAndRemovesDuplicates() {
        assertEquals(
            listOf("default-a", "subscription-a", "subscription-b"),
            resolveAllProfilePingGuids(
                listOf("default-a", "subscription-a", "default-a", "", "subscription-b")
            )
        )
    }

    @Test
    fun returnsEmptyListWhenNoProfilesExist() {
        assertEquals(emptyList<String>(), resolveAllProfilePingGuids(listOf("", "  ")))
    }
}
