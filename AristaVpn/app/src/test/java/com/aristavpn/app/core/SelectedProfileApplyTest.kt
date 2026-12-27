package com.aristavpn.app.core

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SelectedProfileApplyTest {

    @Test
    fun startsWhenCoreIsStoppedEvenIfTheBestProfileIsAlreadySelected() {
        assertTrue(
            shouldApplySelectedProfile(
                coreRunning = false,
                runningProfileMatchesSelection = true,
            )
        )
    }

    @Test
    fun doesNotRestartWhenTheSameProfileIsAlreadyRunning() {
        assertFalse(
            shouldApplySelectedProfile(
                coreRunning = true,
                runningProfileMatchesSelection = true,
            )
        )
    }

    @Test
    fun restartsWhenTheRunningProfileDiffersFromTheBestProfile() {
        assertTrue(
            shouldApplySelectedProfile(
                coreRunning = true,
                runningProfileMatchesSelection = false,
            )
        )
    }
}
