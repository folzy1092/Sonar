package com.folzy.sonar.features.settings

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SoundCloudLoginAttemptTest {
    @Test
    fun validTokenIsAcceptedOnce() {
        val attempt = SoundCloudLoginAttempt(stale = null)
        assertTrue(attempt.isWaiting)
        assertTrue(attempt.accept("2-1-new"))
        assertEquals(SoundCloudLoginAttempt.State.Accepted, attempt.state)
        assertFalse(attempt.isWaiting)
    }

    @Test
    fun staleTokenIsRejectedAndNewOneStillAccepted() {
        val attempt = SoundCloudLoginAttempt(stale = "old")
        assertFalse(attempt.accept("old"))
        assertTrue(attempt.isWaiting)
        assertTrue(attempt.accept("new"))
    }

    @Test
    fun emptyOrNullTokenIsRejected() {
        val attempt = SoundCloudLoginAttempt(stale = null)
        assertFalse(attempt.accept(""))
        assertFalse(attempt.accept(null))
        assertTrue(attempt.isWaiting)
    }

    @Test
    fun lateTokenAfterCancelIsRejected() {
        val attempt = SoundCloudLoginAttempt(stale = null)
        attempt.cancel()
        assertEquals(SoundCloudLoginAttempt.State.Cancelled, attempt.state)
        assertFalse(attempt.accept("late"))
    }

    @Test
    fun cancelOfOldAttemptDoesNotAffectNewOne() {
        val old = SoundCloudLoginAttempt(stale = "old")
        val fresh = SoundCloudLoginAttempt(stale = "old")
        old.cancel()
        assertFalse(old.accept("new"))
        assertTrue(fresh.isWaiting)
        assertTrue(fresh.accept("new"))
    }

    @Test
    fun repeatedCallbackAfterSuccessIsRejected() {
        val attempt = SoundCloudLoginAttempt(stale = null)
        assertTrue(attempt.accept("same"))
        assertFalse(attempt.accept("same"))
        assertFalse(attempt.accept("other"))
    }

    @Test
    fun cancelDoesNotUndoAcceptedAttempt() {
        val attempt = SoundCloudLoginAttempt(stale = null)
        assertTrue(attempt.accept("t"))
        attempt.cancel()
        assertEquals(SoundCloudLoginAttempt.State.Accepted, attempt.state)
    }

    @Test
    fun storeAndAppLinkHostsAreBlocked() {
        listOf(
            "https://play.google.com/store/apps/details?id=com.soundcloud.android",
            "https://market.android.com/details?id=x",
            "https://soundcloud.app.goo.gl/abc",
            "https://app.goo.gl/abc",
            "https://soundcloud.page.link/abc",
            "https://soundcloud.app.link/abc",
            "https://app.link/abc",
            "https://soundcloud.onelink.me/abc",
            "https://PLAY.google.com/x",
        ).forEach { assertTrue(SoundCloudLoginRules.blocked(it), it) }
    }

    @Test
    fun nonWebSchemesAreBlocked() {
        listOf("intent://x#Intent;end", "market://details?id=x", "file:///sdcard/x", "soundcloud://sign-in")
            .forEach { assertTrue(SoundCloudLoginRules.blocked(it), it) }
        assertTrue(SoundCloudLoginRules.blocked(null, "soundcloud.com"))
    }

    @Test
    fun loginAndSocialHostsAreNotBlocked() {
        listOf(
            "https://soundcloud.com/signin",
            "https://m.soundcloud.com/signin",
            "https://accounts.google.com/o/oauth2/auth",
            "https://appleid.apple.com/auth",
            "https://www.facebook.com/login",
            "https://notplay.google.com.evil.example/x",
            "https://myapp.link.example/x",
            "https://google.com/play.google.com",
        ).forEach { assertFalse(SoundCloudLoginRules.blocked(it), it) }
    }
}
