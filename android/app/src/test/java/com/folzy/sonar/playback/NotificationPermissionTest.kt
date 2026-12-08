package com.folzy.sonar.playback

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class NotificationPermissionTest {
    @Test
    fun asksOnceOnApi33WhenNotGranted() {
        assertTrue(shouldRequestNotifications(sdkInt = 33, granted = false, alreadyAsked = false))
    }

    @Test
    fun doesNotAskAgainAfterRefusal() {
        assertFalse(shouldRequestNotifications(sdkInt = 34, granted = false, alreadyAsked = true))
    }

    @Test
    fun doesNotAskWhenGrantedOrOldSystem() {
        assertFalse(shouldRequestNotifications(sdkInt = 34, granted = true, alreadyAsked = false))
        assertFalse(shouldRequestNotifications(sdkInt = 32, granted = false, alreadyAsked = false))
    }
}
