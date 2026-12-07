package org.iz.navigation.integration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DreselPackagePolicyTest {
    @Test fun normalInstallEnablesDreselAndTheSeparateOnlineQaInstallNeedsItsFlag() {
        assertTrue(dreselEnabledForPackage("org.iz.navigation", false))
        assertFalse(dreselEnabledForPackage("org.iz.navigation.qaosmyon20261127", false))
        assertTrue(dreselEnabledForPackage("org.iz.navigation.qaosmyon20261127", true))
        assertFalse(dreselEnabledForPackage("org.iz.navigation.batterycheck", true))
    }
}
