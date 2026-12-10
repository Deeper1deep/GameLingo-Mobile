package com.gamelingo.mobile.core.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkMonitorTest {

    @Test fun `online requires both internet and validated capabilities`() {
        assertTrue(NetworkMonitor.isValidatedInternet(hasInternetCapability = true, hasValidatedCapability = true))
        // Captive portal / dead uplink: claims internet, never validated.
        assertFalse(NetworkMonitor.isValidatedInternet(hasInternetCapability = true, hasValidatedCapability = false))
        assertFalse(NetworkMonitor.isValidatedInternet(hasInternetCapability = false, hasValidatedCapability = true))
        assertFalse(NetworkMonitor.isValidatedInternet(hasInternetCapability = false, hasValidatedCapability = false))
    }
}
