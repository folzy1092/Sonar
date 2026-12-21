package com.folzy.sonar.core.update

import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.*

class InstalledBuildGateTest {
    private var time = 1700000000000L
    private var tick = 0L
    private var receipt = false
    private fun gate(on: Boolean = true) = InstalledBuildGate(on, 42, receipt, { receipt = it }, { tick }, { time })
    private val paid get() = BuildAccessReply("android", 42, "android-build-42", true, "entitled", "beta", time + 40_000, "release")
    private val public get() = paid.copy(reason = "public", channel = "release", until = null)
    private val deny get() = paid.copy(allowed = false, channel = null, reason = "access_denied", until = null)
    @Test fun pendingPairOrSettingsLinkCannotRunAfterAnotherLogin() {
        val link = PendingSessionAction(1, "pending-intent")
        assertNull(link.forSession(2))
        assertEquals("pending-intent", link.forSession(1))
    }
    @Test fun onlyOfficialAccountOriginCanMakeRuntimeDecisions() {
        assertEquals(InstalledBuildGate.OFFICIAL_API, InstalledBuildGate.trustedApi("https://try-sonar.ru/api"))
        for (addr in listOf(null, "http://try-sonar.ru/api", "https://other.invalid/api", "https://try-sonar.ru/other"))
            assertNull(InstalledBuildGate.trustedApi(addr))
    }
    @Test fun unknownAndForeignIdentitiesNeverGrantButLegacyBuildsStillStartOffline() {
        assertTrue(gate(false).permits())
        val g = gate()
        for (r in listOf(public.copy(platform = "ios"), public.copy(tag = "android-build-41"), public.copy(build = 41),
                public.copy(fallback = "beta"), public.copy(channel = "beta"), paid.copy(channel = null), paid.copy(until = null))) {
            g.accept(g.begin(), true, r); assertFalse(g.permits()); assertFalse(receipt)
        }
    }
    @Test fun publicPromotionOfTheSameBinarySurvivesSignOutAndOfflineRestart() {
        val g = gate()
        g.accept(g.begin(), false, deny); assertFalse(g.permits())
        g.accept(g.begin(), false, public); assertTrue(receipt)
        g.invalidate(); g.fail(g.begin()); assertTrue(g.permits()); assertTrue(gate().permits())
        g.accept(g.begin(), false, deny); assertFalse(receipt); assertFalse(gate().permits())
    }
    @Test fun alreadyInstalledSubscriberLosesAccessAtDeadlineWithoutRestartOrNetwork() {
        val g = gate()
        g.accept(g.begin(), true, paid); assertTrue(g.permits()); assertFalse(receipt)
        val lease = assertIs<BuildAccessState.Private>(g.state.value)
        val check = g.begin()
        tick = 39_999; time -= 120_000
        g.fail(check); assertTrue(g.permits())
        tick++; g.expire(lease); assertFalse(g.permits()); assertEquals(BuildAccessState.Offline, g.state.value)
        assertFalse(gate().permits())
    }
    @Test fun logoutAndOverlappingRequestsCannotResurrectPrivateGrant() {
        val g = gate()
        val a = g.begin()
        g.invalidate(); g.accept(a, true, paid); assertFalse(g.permits())
        val b = g.begin(); val c = g.begin()
        g.accept(c, true, deny); g.accept(b, true, paid); assertFalse(g.permits())
        g.accept(g.begin(), false, paid); assertFalse(g.permits())
        g.accept(g.begin(), true, paid.copy(channel = "dev")); assertTrue(g.permits())
        g.invalidate(); assertFalse(g.permits()); assertFalse(receipt)
    }
    @Test fun lateRefreshNeverExtendsServerGrantAndOldTimerCannotRevokeNewLease() {
        val g = gate()
        g.accept(g.begin(), true, paid); val old = assertIs<BuildAccessState.Private>(g.state.value)
        tick += 35_000; time += 35_000; g.accept(g.begin(), true, paid.copy(until = time + 1_000_000))
        tick += 10_000; g.expire(old); assertTrue(g.permits())
        val req = g.begin(); tick += InstalledBuildGate.MAX_LEASE_MS
        g.accept(req, true, paid.copy(until = time + 1_000_000)); assertFalse(g.permits())
    }
    @Test fun offlineLeaseRequiresTransportFailureAndNeverOutlivesServerDeadline() {
        val g = gate()
        g.accept(g.begin(), true, paid.copy(offlineUntil = time + 50_000))
        val check = g.begin()
        tick = 40_000; time += 40_000
        assertFalse(g.permits(), "online confirmation expired")
        g.fail(check); assertTrue(g.permits())
        time += 10_000
        assertFalse(g.permits(), "known access expiry must also survive a forward wall-clock change")
    }
    @Test fun repeatedNetworkFailureAndClockRollbackNeverExtendOfflineHour() {
        val g = gate()
        g.accept(g.begin(), true, paid.copy(offlineUntil = time + 8_000_000))
        tick = 300_001; time -= 120_000
        assertFalse(g.permits())
        g.fail(g.begin()); assertTrue(g.permits())
        tick = InstalledBuildGate.MAX_OFFLINE_MS - 1
        g.fail(g.begin()); assertTrue(g.permits())
        tick++
        g.fail(g.begin()); assertFalse(g.permits())
    }
    @Test fun refusalMalformedReplyAndSessionBoundaryDiscardCachedOfflineGrant() {
        val g = gate()
        val lease = paid.copy(offlineUntil = time + 50_000)
        for (lose in listOf<(InstalledBuildGate) -> Unit>(
            { it.accept(it.begin(), true, deny) },
            { it.accept(it.begin(), true, lease.copy(platform = "ios")) },
            { it.reject(it.begin()) },
            { it.invalidate() },
        )) {
            g.accept(g.begin(), true, lease)
            g.fail(g.begin()); assertTrue(g.permits())
            lose(g)
            g.fail(g.begin()); assertFalse(g.permits())
        }
    }
    @Test fun checksExactServerWireSchemaAndDoesNotUseChannelSelectorForEntitlement() {
        val value = Json.decodeFromString(BuildAccessReply.serializer(), """{"platform":"android","build":42,"tag":"android-build-42","allowed":true,"reason":"entitled","channel":"release","valid_until_ms":1700000040000,"fallback_channel":"release"}""")
        val g = gate(); g.accept(g.begin(), true, value); assertTrue(g.permits()); assertFalse(receipt)
        g.accept(g.begin(), true, deny); assertFalse(g.permits())
    }
}
