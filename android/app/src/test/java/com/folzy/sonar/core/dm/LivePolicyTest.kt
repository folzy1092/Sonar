package com.folzy.sonar.core.dm

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Когда держать сокет, а когда опрашивать, и сколько ждать после обрыва. */
class LivePolicyTest {
    private fun step(
        shouldConnect: Boolean = true,
        socketOpen: Boolean = false,
        now: Long = 1_000,
        retryAt: Long = 0,
        rejected: Boolean = false,
    ) = LivePolicy.step(shouldConnect, socketOpen, now, retryAt, rejected)

    @Test
    fun offlineOrSignedOutClosesAndDoesNotPoll() {
        assertEquals(LiveStep.DISCONNECT, step(shouldConnect = false))
        assertEquals(LiveStep.DISCONNECT, step(shouldConnect = false, socketOpen = true))
    }

    @Test
    fun openSocketIsLeftAlone() {
        assertEquals(LiveStep.KEEP, step(socketOpen = true))
    }

    @Test
    fun noSocketPollsAndConnects() {
        assertEquals(LiveStep.POLL_AND_CONNECT, step())
        assertEquals(LiveStep.POLL_AND_CONNECT, step(now = 5_000, retryAt = 5_000))
    }

    @Test
    fun pauseAfterFailureOnlyPolls() {
        assertEquals(LiveStep.POLL, step(now = 4_999, retryAt = 5_000))
    }

    @Test
    fun rejectedSessionNeverReconnects() {
        assertEquals(LiveStep.POLL, step(now = 10_000_000, rejected = true))
    }

    @Test
    fun backoffDoublesFrom2To60Seconds() {
        assertEquals(0, LivePolicy.backoffMs(0))
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L), (1..6).map(LivePolicy::backoffMs))
        assertEquals(60_000L, LivePolicy.backoffMs(40))
    }

    @Test
    fun endpointFromApiBase() {
        assertEquals("wss://try-sonar.ru/api/live", LivePolicy.endpoint("https://try-sonar.ru/api"))
        assertEquals("ws://10.0.2.2:8080/api/live", LivePolicy.endpoint("http://10.0.2.2:8080/api"))
        assertEquals("wss://try-sonar.ru/live", LivePolicy.endpoint("https://try-sonar.ru"))
        assertNull(LivePolicy.endpoint("ftp://x"))
        assertNull(LivePolicy.endpoint("не адрес"))
    }
}
