package com.folzy.sonar.core.account

import com.folzy.sonar.core.dm.DMSwitch
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.ShareLinks
import com.folzy.sonar.core.share.ShareWho
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class SessionHooksTest {
    private class FakeCredentials : CredentialSwitch {
        val calls = mutableListOf<String>()

        override fun start() {
            calls += "start"
        }

        override fun signedIn() {
            calls += "signedIn"
        }

        override fun signedOut() {
            calls += "signedOut"
        }
    }

    private class FakeSync : SyncSwitch {
        val calls = mutableListOf<String>()

        override fun start() {
            calls += "start"
        }

        override fun stopAndForget() {
            calls += "stopAndForget"
        }
    }

    private class FakeDm : DMSwitch {
        val calls = mutableListOf<String>()

        override fun start() {
            calls += "start"
        }

        override fun stopAndForget() {
            calls += "stopAndForget"
        }
    }

    private val user = AccountUser(id = "u1", login = "folzy", username = "folzy", displayName = "Folzy")
    private val credentials = FakeCredentials()
    private val sync = FakeSync()
    private val dm = FakeDm()
    private var paused = AtomicInteger()
    private val lyricsResets = AtomicInteger()
    private val playbackResets = AtomicInteger()
    private val playbackAdopts = AtomicInteger()
    private val hooks = SessionHooks(
        deviceId = { "device-1" },
        send = {},
        credentials = credentials,
        stopPlayback = { paused.incrementAndGet() },
        sync = sync,
        resetLyrics = { lyricsResets.incrementAndGet() },
        dm = dm,
        resetPlayback = { playbackResets.incrementAndGet() },
        adoptPlayback = { playbackAdopts.incrementAndGet() },
    )

    @Before
    fun clean() {
        NowPushGate.sender = null
        NowPushGate.deviceId = null
    }

    @After
    fun cleanAfter() = clean()

    @Test
    fun newSignInSetsSenderAndStartsCredentialSync() {
        hooks.handle(SessionEvent.SignedIn(user))

        assertNotNull(NowPushGate.sender)
        assertEquals("device-1", NowPushGate.deviceId)
        assertEquals(listOf("start", "signedIn"), credentials.calls)
    }

    @Test
    fun restoredSessionStartsSyncWithoutResettingIt() {
        hooks.handle(SessionEvent.SignedIn(user, restored = true))

        assertNotNull(NowPushGate.sender)
        assertEquals("device-1", NowPushGate.deviceId)
        assertEquals(listOf("start"), credentials.calls)
    }

    @Test
    fun signOutClearsSenderAndStopsSync() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedOut())

        assertNull(NowPushGate.sender)
        assertNull(NowPushGate.deviceId)
        assertEquals("signedOut", credentials.calls.last())
        assertEquals(0, paused.get())
    }

    @Test
    fun signOutForgetsShareCodes() = runBlocking {
        val track = Track(ref = "sc:247755542", title = "Star Shopping", artist = "Lil Peep")
        val who = ShareWho("u1")
        var calls = 0
        ShareLinks.shared.quick(track, "ru", { calls++; "aB3dE9z" }, who)
        ShareLinks.shared.quick(track, "ru", { calls++; "aB3dE9z" }, who)
        assertEquals(1, calls)

        hooks.handle(SessionEvent.SignedOut())

        ShareLinks.shared.quick(track, "ru", { calls++; "aB3dE9z" }, who)
        assertEquals(2, calls)
    }

    @Test
    fun signOutAndBanForgetQueueButSignInDoesNot() {
        hooks.handle(SessionEvent.SignedIn(user))
        assertEquals(0, playbackResets.get())

        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedOut(BanInfo.of(null, "спам")))

        assertEquals(2, playbackResets.get())
    }

    @Test
    fun signInFromLocalKeepsQueueAndRewritesSnapshot() {
        hooks.handle(SessionEvent.SignedIn(user))

        assertEquals(0, playbackResets.get())
        assertEquals(1, playbackAdopts.get())
    }

    @Test
    fun restoredSessionAtLaunchNeitherErasesNorRewrites() {
        hooks.handle(SessionEvent.SignedIn(user, restored = true))

        assertEquals(0, playbackResets.get())
        assertEquals(0, playbackAdopts.get())
    }

    @Test
    fun switchingFromOneAccountToAnotherErasesQueue() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedIn(user.copy(id = "u2", login = "friend")))

        assertEquals(1, playbackResets.get())
        assertEquals(1, playbackAdopts.get(), "переписали только вход из «без аккаунта»")
    }

    @Test
    fun signingInAgainAsSameAccountKeepsQueue() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedIn(user))

        assertEquals(0, playbackResets.get())
    }

    @Test
    fun signInAfterSignOutAdoptsWhatWasPlayedWithoutAccount() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedIn(user.copy(id = "u2", login = "friend")))

        assertEquals(1, playbackResets.get(), "стёрли только на выходе")
        assertEquals(2, playbackAdopts.get())
    }

    @Test
    fun signOutAndBanResetLyricsButSignInDoesNot() {
        hooks.handle(SessionEvent.SignedIn(user))
        assertEquals(0, lyricsResets.get())

        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedOut(BanInfo.of(null, "спам")))

        assertEquals(2, lyricsResets.get())
    }

    @Test
    fun banStopsPlaybackAndClearsEverything() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedOut(BanInfo.of(null, "спам")))

        assertNull(NowPushGate.sender)
        assertNull(NowPushGate.deviceId)
        assertEquals(1, paused.get())
    }

    @Test
    fun signInAndRestoredSessionStartLibrarySync() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedIn(user, restored = true))

        assertEquals(listOf("start", "start"), sync.calls)
    }

    @Test
    fun signOutAndBanStopLibrarySyncAndForgetIt() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedOut(BanInfo.of(null, "спам")))

        assertEquals(listOf("start", "stopAndForget", "stopAndForget"), sync.calls)
    }

    @Test
    fun directMessagesStartOnSignInAndRestoreAndForgetOnSignOutAndBan() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedIn(user, restored = true))
        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedOut(BanInfo.of(null, "спам")))

        assertEquals(listOf("start", "start", "stopAndForget", "stopAndForget"), dm.calls)
    }

    @Test
    fun secondSignInAfterSignOutWorksAgain() {
        hooks.handle(SessionEvent.SignedIn(user))
        hooks.handle(SessionEvent.SignedOut())
        hooks.handle(SessionEvent.SignedIn(user))

        assertNotNull(NowPushGate.sender)
        assertEquals(listOf("start", "signedIn", "signedOut", "start", "signedIn"), credentials.calls)
    }

    @Test
    fun nowPushSenderSendsStateToPlayerStateEndpoint() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse(code = 204))
            val send = SessionHooks.nowPushSender(client(server))

            runBlocking { send(NowPush.state(null, "device-1", 0L)) }

            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("PUT", request.method)
            assertEquals("/api/player/state", request.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun nowPushSenderKeepsStatusForRetryRules() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse(code = 502))
            server.enqueue(MockResponse(code = 401))
            val send = SessionHooks.nowPushSender(client(server))
            val state = NowPush.state(null, "device-1", 0L)

            val gateway = runCatching { runBlocking { send(state) } }.exceptionOrNull()
            val revoked = runCatching { runBlocking { send(state) } }.exceptionOrNull()

            assertTrue(gateway is NowPushHttpError && gateway.status == 502)
            assertTrue(NowPusher.retryable(gateway))
            assertTrue(revoked is NowPushHttpError && revoked.status == 401)
            assertTrue(!NowPusher.retryable(revoked))
        } finally {
            server.close()
        }
    }

    private fun client(server: MockWebServer) =
        ApiClient(SessionVault(InMemorySecretStore()), baseUrl = { server.url("/api").toString().removeSuffix("/") })
}
