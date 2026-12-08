package com.folzy.sonar.features.settings

import com.folzy.sonar.core.providers.ServiceAccount
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SoundCloudReloginTest {
    @Test
    fun signalRightAfterSubscribingIsNotLost() = runTest {
        // как `reloginNeeded` ядра: без replay, один слот буфера
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val received = mutableListOf<Unit>()

        val job = collectNow(signals) { received += it }
        assertTrue(signals.tryEmit(Unit), "подписчик уже есть — до первого прохода цикла")
        runCurrent()

        assertEquals(1, received.size)
        job.cancel()
    }

    @Test
    fun bannerStaysWhileSameTokenIsConnected() {
        assertFalse(reloginResolved(ServiceAccount(name = "a"), currentToken = "stale", staleToken = "stale"))
    }

    @Test
    fun bannerClearsWhenSignedInWithNewToken() {
        assertTrue(reloginResolved(ServiceAccount(name = "a"), currentToken = "fresh", staleToken = "stale"))
    }

    @Test
    fun bannerClearsWhenDisconnected() {
        assertTrue(reloginResolved(null, currentToken = null, staleToken = "stale"))
    }

    @Test
    fun bannerStaysWhenThereWasNoTokenAndNothingChanged() {
        assertFalse(reloginResolved(ServiceAccount(name = "a"), currentToken = null, staleToken = null))
    }
}
