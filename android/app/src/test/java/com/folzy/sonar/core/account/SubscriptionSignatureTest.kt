package com.folzy.sonar.core.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Вектор сгенерирован `server/sonar/subsign.py` (seed 32×0x07): тот же в тестах iPhone и ПК. */
class SubscriptionSignatureTest {
    private val key = "6kpsY-KcUgq-9VB7Ey7F-ZVHdq6-vnuSQh7qaRRG0iw"
    private val iat = 1_796_000_000_123L
    private val signed = ServerSubscription(
        deep = true, plan = "echo", until = 1_796_000_000_000L, via = "own", limits = true, dev = false, iat = iat,
        sig = "MkzCe3U7v4SbIhxIuk-4wPw4Wes3p2xUY_fm5nfbes156JomYn9kXsWv7JFQ20YhhKIr8zUt2xOL4jxQfwDGCQ",
    )
    private val devSub = ServerSubscription(
        deep = false, limits = true, dev = true, iat = iat,
        sig = "4nUM3RUqhy_vx6j5Cu_aCuRBWmqnI2yiFD0wBDm3D2LWPAqeXKiS2hjKFN5CfURIny2BvcXyxXVrhTqKlDRJBQ",
    )

    private fun user(id: String, sub: ServerSubscription?) =
        AccountUser(id = id, login = "ann", username = "ann", displayName = "Ann", subscription = sub)

    @Test
    fun messageMatchesServer() {
        assertEquals("sonar-sub1|u1|1|echo|1796000000000|own|1|0|1796000000123", SubscriptionSignature.message("u1", signed))
    }

    @Test
    fun validSignatureIsAcceptedEditedOrForeignIsNot() {
        assertTrue(SubscriptionSignature.isValid("u1", signed, key))
        assertFalse(SubscriptionSignature.isValid("u2", signed, key))
        assertFalse(SubscriptionSignature.isValid("u1", signed.copy(until = 59_000_000_000_000L), key))
        assertFalse(SubscriptionSignature.isValid("u1", signed.copy(dev = true), key))
        assertFalse(SubscriptionSignature.isValid("u1", signed.copy(limits = false), key))
        assertFalse(SubscriptionSignature.isValid("u1", signed.copy(sig = null), key))
    }

    @Test
    fun withoutValidSignatureDeepIsClosedAndLimitsOn() {
        assertEquals(signed, SubscriptionSignature.verified(user("u1", signed), key))
        for (bad in listOf(signed.copy(plan = "fleet"), null)) {
            val server = SubscriptionSignature.verified(user("u1", bad), key)
            val sub = SonarDeep.subscriptionOf(null, server)
            assertFalse(sub.deep)
            assertTrue(sub.enforced && !sub.deep)
        }
        assertNull(SubscriptionSignature.verified(null, key))
    }

    @Test
    fun devComesOnlyFromSignedFlag() {
        val sub = SonarDeep.subscriptionOf(null, SubscriptionSignature.verified(user("u2", devSub), key))
        assertEquals(SonarDeep.Tier.Dev, sub.tier)
        // ник «folzy» у вошедшего аккаунта Dev не даёт
        assertEquals(SonarDeep.Tier.Free, SonarDeep.subscriptionOf("folzy", SubscriptionSignature.verified(user("u9", null), key)).tier)
    }
}
