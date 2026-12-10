package com.folzy.sonar.features.player

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class LocalNetworkPermissionTest {
    @Test
    fun asksOnlyOnAndroid17WithoutTheGrant() {
        assertTrue(mustAskLocalNetwork(sdk = 37, granted = false))
        assertTrue(mustAskLocalNetwork(sdk = 38, granted = false))
        assertFalse(mustAskLocalNetwork(sdk = 37, granted = true))
        assertFalse(mustAskLocalNetwork(sdk = 36, granted = false))
    }
}
