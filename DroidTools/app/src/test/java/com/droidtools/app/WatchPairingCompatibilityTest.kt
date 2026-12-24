package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchPairingCompatibilityTest {
    @Test
    fun blocksIos1878BecausePairBackStopsAt1871() {
        val result = WatchPairingCompatibility.assess("iPhone12,8", "18.7.8")
        assertEquals(WatchPairingCompatibility.Status.UNSUPPORTED_IOS_VERSION, result.status)
    }

    @Test
    fun allowsOnlyFurtherExperimentalReviewWithinPublishedRange() {
        val result = WatchPairingCompatibility.assess("iPhone12,8", "18.7.1")
        assertEquals(WatchPairingCompatibility.Status.READY_FOR_EXPERIMENTAL_REVIEW, result.status)
    }

    @Test
    fun blocksUnexpectedDevice() {
        val result = WatchPairingCompatibility.assess("iPhone15,2", "18.6.2")
        assertEquals(WatchPairingCompatibility.Status.UNSUPPORTED_DEVICE, result.status)
    }

    @Test
    fun requiresDetectedDeviceModel() {
        val result = WatchPairingCompatibility.assess(null, "18.6.2")
        assertEquals(WatchPairingCompatibility.Status.DEVICE_UNKNOWN, result.status)
    }

    @Test
    fun reportsUnknownVersion() {
        val result = WatchPairingCompatibility.assess("iPhone12,8", null)
        assertEquals(WatchPairingCompatibility.Status.IOS_VERSION_UNKNOWN, result.status)
    }
}
