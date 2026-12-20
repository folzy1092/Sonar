package com.folzy.sonar.features.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SoundCloudSignInNavigationTest {
    private fun decide(host: String, main: Boolean = true, scheme: String = "https") =
        SoundCloudSignInNavigation.decide(scheme, host, main)

    @Test fun googleAccountNavigationShowsExplanationBeforeCredentials() {
        for (host in listOf("accounts.google.com", "Accounts.GOOGLE.com.", "device.accounts.google.com")) {
            assertEquals(SignInNavigation.GoogleUnavailable, decide(host))
        }
    }

    @Test fun nestedAccountFrameDoesNotReplaceSoundCloudPage() {
        assertEquals(SignInNavigation.Block, decide("accounts.google.com", main = false))
    }

    @Test fun directSoundCloudLoginAndOrdinaryGoogleResourcesStayUnchanged() {
        for (host in listOf("soundcloud.com", "secure.soundcloud.com", "a-v2.sndcdn.com", "fonts.googleapis.com", "www.google.com", "accounts.google.com.example.org", "notaccounts.google.com")) {
            assertEquals(SignInNavigation.Allow, decide(host), host)
        }
    }

    @Test fun previouslyBlockedLinksStayBlocked() {
        assertEquals(SignInNavigation.Block, decide("play.google.com"))
        assertEquals(SignInNavigation.Block, decide("accounts.google.com", scheme = "intent"))
    }

    @Test fun otherServicesKeepTheirExistingNavigationPolicy() {
        assertFalse(SoundCloudLoginRules.blocked("https", "accounts.google.com"))
    }
}
