package com.folzy.sonar.core.account

import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Режим «Тестировать как бесплатный пользователь» и основание доступа — те же случаи, что ПК `lib/access.test.ts`
 * и iPhone `DeepAccessTests`. Dev-вектор подписи — из `SubscriptionSignatureTest` (seed 32×0x07, аккаунт u2).
 */
class DeepAccessTest {
    private val key = "6kpsY-KcUgq-9VB7Ey7F-ZVHdq6-vnuSQh7qaRRG0iw"
    private val devSub = ServerSubscription(
        deep = false, limits = true, dev = true, iat = 1_796_000_000_123L,
        sig = "4nUM3RUqhy_vx6j5Cu_aCuRBWmqnI2yiFD0wBDm3D2LWPAqeXKiS2hjKFN5CfURIny2BvcXyxXVrhTqKlDRJBQ",
    )
    private val dev = AccountUser(id = "u2", login = "f", username = "f", displayName = "F", subscription = devSub)
    private val forged = dev.copy(subscription = devSub.copy(sig = "AAAA"))

    private fun sub(tier: SonarDeep.Tier, enforced: Boolean, seat: Boolean = false): SonarDeep.Subscription {
        val deep = tier != SonarDeep.Tier.Free
        return SonarDeep.Subscription(tier, deep = deep, unlimited = deep, plan = if (deep) "echo" else null, seat = seat, enforced = enforced)
    }

    @Before
    fun setUp() {
        FreeTestMode.signingKey = key
        FreeTestMode.disable()
    }

    @After
    fun tearDown() {
        FreeTestMode.disable()
        FreeTestMode.signingKey = SubscriptionSignature.PUBLIC_KEY
        FreeTestMode.notice = {}
    }

    @Test
    fun basisForEveryRole() {
        for (enforced in listOf(false, true)) {
            assertEquals(DeepAccess.Basis.Guest, DeepAccess.basis(sub(SonarDeep.Tier.Free, enforced), signedIn = false, testFree = false))
            assertEquals(
                if (enforced) DeepAccess.Basis.Free else DeepAccess.Basis.PaymentsOff,
                DeepAccess.basis(sub(SonarDeep.Tier.Free, enforced), signedIn = true, testFree = false),
            )
            assertEquals(DeepAccess.Basis.Paid, DeepAccess.basis(sub(SonarDeep.Tier.Deep, enforced), signedIn = true, testFree = false))
            assertEquals(DeepAccess.Basis.Seat, DeepAccess.basis(sub(SonarDeep.Tier.Deep, enforced, seat = true), signedIn = true, testFree = false))
            assertEquals(DeepAccess.Basis.Dev, DeepAccess.basis(sub(SonarDeep.Tier.Dev, enforced), signedIn = true, testFree = false))
            assertEquals(DeepAccess.Basis.TestFree, DeepAccess.basis(sub(SonarDeep.Tier.Dev, enforced), signedIn = true, testFree = true))
            // не Dev — флаг режима ничего не меняет
            assertEquals(DeepAccess.Basis.Paid, DeepAccess.basis(sub(SonarDeep.Tier.Deep, enforced), signedIn = true, testFree = true))
        }
    }

    @Test
    fun freeTestLocksEvenWithPaymentsOff() {
        val real = sub(SonarDeep.Tier.Dev, enforced = false)
        val eff = DeepAccess.effective(real, signedIn = true, testFree = true)
        assertEquals(SonarDeep.Tier.Free, eff.tier)
        assertTrue(DeepAccess.locked(eff))
        val quotas = DeepAccess.quotasOn(eff, testing = true)
        assertFalse(DeepAccess.canCreatePlaylist(5, eff, quotas))
        assertTrue(DeepAccess.canCreatePlaylist(4, eff, quotas))
        assertEquals(2000, DeepAccess.importCap(2500, eff, quotas))
        assertEquals(real, DeepAccess.effective(real, signedIn = true, testFree = false))
        assertFalse(DeepAccess.locked(real))
        assertTrue(DeepAccess.paymentsOpen(sub(SonarDeep.Tier.Free, false), signedIn = false))
        assertFalse(DeepAccess.paymentsOpen(sub(SonarDeep.Tier.Free, false), signedIn = true))
    }

    @Test
    fun realFreeQuotasWaitForOwner() {
        assertFalse(DeepAccess.FREE_QUOTAS_LIVE)
        val free = sub(SonarDeep.Tier.Free, enforced = true)
        val quotas = DeepAccess.quotasOn(free, testing = false)
        assertFalse(quotas)
        assertTrue(DeepAccess.canCreatePlaylist(6, free, quotas))
        assertEquals(2500, DeepAccess.importCap(2500, free, quotas))
        assertTrue(DeepAccess.locked(free))
        assertTrue(DeepAccess.quotasOn(free, testing = false, live = true))
        assertFalse(DeepAccess.quotasOn(sub(SonarDeep.Tier.Deep, enforced = true), testing = false, live = true))
    }

    @Test
    fun realFreeCreatesPastFiveDevInTestDoesNot() {
        // настоящий Free при limits=true: без пользователя в `mine` подставляем расчёт прав руками, как `roomForPlaylist`
        val free = sub(SonarDeep.Tier.Free, enforced = true)
        val devTest = DeepAccess.effective(sub(SonarDeep.Tier.Dev, enforced = true), signedIn = true, testFree = true)
        assertTrue(DeepAccess.canCreatePlaylist(7, free, DeepAccess.quotasOn(free, testing = false)))
        assertFalse(DeepAccess.canCreatePlaylist(7, devTest, DeepAccess.quotasOn(devTest, testing = true)))
    }

    @Test
    fun onlyVerifiedDevEnablesAndEverySwitchResets() {
        assertFalse(FreeTestMode.enable(forged))
        assertFalse(FreeTestMode.enable(null))
        assertTrue(FreeTestMode.enable(dev))
        assertTrue(FreeTestMode.activeFor("u2"))
        assertFalse(FreeTestMode.activeFor("u3"))
        FreeTestMode.sync(dev)
        assertTrue(FreeTestMode.activeFor("u2"))
        FreeTestMode.sync(AccountUser(id = "u3", login = "x", username = "x", displayName = "X"))
        assertNull(FreeTestMode.owner.value)
        assertTrue(FreeTestMode.enable(dev))
        FreeTestMode.sync(null)
        assertNull(FreeTestMode.owner.value)
        assertTrue(FreeTestMode.enable(dev))
        FreeTestMode.sync(forged)
        assertNull(FreeTestMode.owner.value)
    }

    @Test
    fun effectiveMineFollowsTheMode() {
        // проверка подписи в `mine` — боевым ключом, поэтому здесь чистая часть: настоящий Dev и режим
        val real = SonarDeep.subscriptionOf(null, SubscriptionSignature.verified(dev, key))
        assertEquals(SonarDeep.Tier.Dev, real.tier)
        assertTrue(DeepAccess.locked(DeepAccess.effective(real, signedIn = true, testFree = true)))
        assertFalse(DeepAccess.locked(DeepAccess.effective(real, signedIn = true, testFree = false)))
    }

    @Test
    fun playlistStoreRefusesOverLimitAndKeepsExisting() {
        val dir = Files.createTempDirectory("deep-access").toFile()
        try {
            val store = PlaylistStore(File(dir, "collections.json"), writer = { it.run() })
            repeat(7) { store.create("p$it") }
            var shown: String? = null
            store.roomFor = { count -> (count < DeepAccess.FREE_PLAYLISTS).also { if (!it) shown = "limit" } }
            assertNull(store.create("лишний"))
            assertEquals("limit", shown)
            assertEquals(7, store.playlists.value.size)
            store.roomFor = { true }
            assertTrue(store.create("ещё") != null)
        } finally {
            dir.deleteRecursively()
        }
    }
}
