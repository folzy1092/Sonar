package com.folzy.sonar.core.remote

import com.folzy.sonar.core.sync.MemorySyncServer
import com.folzy.sonar.core.sync.StoreDevice
import com.folzy.sonar.core.sync.StubTransport
import com.folzy.sonar.core.sync.SyncError
import com.folzy.sonar.core.sync.SyncPullReply
import com.folzy.sonar.core.sync.SyncService
import com.folzy.sonar.core.sync.SyncTransport
import com.folzy.sonar.core.sync.testTrack
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

// SyncService с ПК по Wi‑Fi вместо сервера: метка стороны, закрытие связи после обмена, остановка при отвязке, «целиком» — только серверу.

@OptIn(ExperimentalCoroutinesApi::class)
class SyncServiceLanTest {
    private class LanStub(var failure: Exception? = null, private val ends: Boolean = false) : StubTransport() {
        var closed = 0
        var pulls = 0

        override val target: String = "lan:pc-1"
        override val sendsPlays: Boolean = false

        override suspend fun pull(since: Long): SyncPullReply {
            pulls++
            failure?.let { throw it }
            return super.pull(since)
        }

        override fun close() {
            closed++
        }

        override fun endsSyncing(error: Exception): Boolean = ends && error is RemoteSyncError.Refused
    }

    private fun TestScope.service(device: StoreDevice, transport: () -> SyncTransport?) = SyncService(
        scope = backgroundScope,
        makeEngine = { device.engine },
        transport = transport,
        attach = { onChange -> device.library.onChange = onChange },
        detach = { device.library.onChange = null },
    )

    @Test
    fun exchangeWithPcMarksTheSideAndClosesTheLink() = runTest {
        val lan = LanStub()
        val service = service(StoreDevice("phone")) { lan }

        service.start()
        runCurrent()

        assertEquals("lan:pc-1", service.status.value.target)
        assertNotNull(service.status.value.lastSyncAt)
        assertNull(service.status.value.lastError)
        assertTrue(lan.closed >= 1, "связь с ПК не висит между обменами")
    }

    @Test
    fun serverExchangeKeepsServerTag() = runTest {
        val service = service(StoreDevice("phone")) { MemorySyncServer() }

        service.start()
        runCurrent()

        assertEquals("server", service.status.value.target)
    }

    @Test
    fun failedExchangeStillClosesTheLinkAndKeepsLoopRunning() = runTest {
        val lan = LanStub(failure = RemoteSyncError.Timeout)
        val service = service(StoreDevice("phone")) { lan }

        service.start()
        runCurrent()

        assertEquals(RemoteSyncError.Timeout.message, service.status.value.lastError)
        assertTrue(lan.closed >= 1)
        assertTrue(service.isRunning, "ПК пропал на минуту — цикл ждёт следующего круга")
    }

    @Test
    fun unpairedPcStopsTheLoop() = runTest {
        val lan = LanStub(failure = RemoteSyncError.Refused("not_paired"), ends = true)
        val service = service(StoreDevice("phone")) { lan }

        service.start()
        runCurrent()

        assertFalse(service.isRunning)
        assertEquals(1, lan.pulls, "после отвязки больше не стучимся")
        assertTrue(lan.closed >= 1)
    }

    @Test
    fun likeReachesAnotherSideAfterSwitchingFromPcToServer() = runTest {
        val device = StoreDevice("phone")
        val server = MemorySyncServer()
        var useServer = false
        val service = service(device) { if (useServer) server else LanStub() }
        service.start()
        runCurrent()
        assertEquals("lan:pc-1", service.status.value.target)

        useServer = true
        device.tick()
        device.library.toggleLike(testTrack(3))
        service.syncNow()

        assertEquals("server", service.status.value.target)
        assertNotNull(server.value("like", "sc:3"))
    }

    @Test
    fun wholeSendAndTakeAreRefusedOnPcAndLinkIsClosed() = runTest {
        val lan = LanStub()
        val service = service(StoreDevice("phone")) { lan }
        service.start()
        runCurrent()
        val before = lan.closed

        assertFalse(service.syncWhole(SyncService.Whole.SEND))
        assertFalse(service.syncWhole(SyncService.Whole.TAKE))

        assertEquals(SyncError.SnapshotUnsupported.message, service.status.value.lastError)
        assertEquals(before + 2, lan.closed)
    }

    @Test
    fun noTransportMeansNothingToDo() = runTest {
        val service = service(StoreDevice("phone")) { null }

        service.start()
        runCurrent()

        assertFalse(service.isRunning)
        assertNull(service.status.value.target)
    }
}
