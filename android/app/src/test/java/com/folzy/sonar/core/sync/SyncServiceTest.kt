package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import org.junit.Test

// Служба синка на виртуальном времени: вход запускает цикл, лайк с другого устройства доезжает, свой — уходит после паузы,
// выход останавливает и забывает. Интервалы настоящие, как на iPhone (120 с / 4 с / 15 с).

@OptIn(ExperimentalCoroutinesApi::class)
class SyncServiceTest {
    private val server = MemorySyncServer()
    private val other = StoreDevice("other")

    private class Phone(
        scope: CoroutineScope,
        val device: StoreDevice,
        val transport: () -> SyncTransport?,
        engine: () -> SyncEngine = { device.engine },
    ) {
        var engines = 0
        val service = SyncService(
            scope = scope,
            makeEngine = { engines++; engine() },
            transport = transport,
            attach = { onChange ->
                device.library.onChange = onChange
                device.playlists.onChange = onChange
            },
            detach = {
                device.library.onChange = null
                device.playlists.onChange = null
            },
        )
    }

    private fun TestScope.phone(
        transport: () -> SyncTransport? = { server },
    ) = Phone(backgroundScope, StoreDevice("phone"), transport)

    @Test
    fun startPullsLikeFromAnotherDeviceIntoLibrary() = runTest {
        other.library.toggleLike(testTrack(1))
        other.sync(server)
        val phone = phone()

        phone.service.start()
        runCurrent()

        assertEquals(listOf("sc:1"), phone.device.likedRefs())
        assertTrue(phone.service.isRunning)
        assertNotNull(phone.service.status.value.lastSyncAt)
    }

    @Test
    fun localLikeReachesServerAfterThePause() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()

        phone.device.tick()
        phone.device.library.toggleLike(testTrack(7))
        advanceTimeBy(SyncService.DEBOUNCE_MS - 1)
        runCurrent()
        assertNull(server.value("like", "sc:7"), "до паузы не отправляем")
        advanceTimeBy(2)
        runCurrent()

        assertNotNull(server.value("like", "sc:7"))
    }

    @Test
    fun retryOnlyPublishesLocalChangesAndPreservesLastFullExchange() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        val last = assertNotNull(phone.service.status.value.lastSyncAt)
        other.library.toggleLike(testTrack(2))
        other.sync(server)
        phone.device.tick()
        phone.device.library.toggleLike(testTrack(5))
        runCurrent()
        assertEquals(1, phone.service.status.value.libraryPending)
        assertTrue(phone.service.retry(SyncEngine.PendingGroup.Library))
        assertEquals(0, phone.service.status.value.libraryPending)
        assertNotNull(server.value("like", "sc:5"))
        assertEquals(listOf("sc:5"), phone.device.likedRefs())
        assertEquals(last, phone.service.status.value.lastSyncAt)
        phone.service.stopAndForget()
        assertFalse(phone.service.retry(SyncEngine.PendingGroup.Library))
        assertEquals(SyncStatus(), phone.service.status.value)
    }

    @Test
    fun manyQuickEditsGoOutTogether() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        val pushesBefore = server.pushCalls

        for (id in 1..5) {
            phone.device.tick()
            phone.device.library.toggleLike(testTrack(id))
            advanceTimeBy(500)
            runCurrent()
        }
        advanceTimeBy(SyncService.DEBOUNCE_MS + 1)
        runCurrent()

        assertEquals(pushesBefore + 1, server.pushCalls)
        assertEquals(5, (1..5).count { server.value("like", "sc:$it") != null })
    }

    @Test
    fun loopPicksUpRemoteLikeEveryInterval() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()

        other.library.toggleLike(testTrack(3))
        other.sync(server)
        advanceTimeBy(SyncService.INTERVAL_MS + 1)
        runCurrent()

        assertEquals(listOf("sc:3"), phone.device.likedRefs())
    }

    @Test
    fun appliedFromServerIsNotSentBack() = runTest {
        other.library.toggleLike(testTrack(1))
        other.sync(server)
        val phone = phone()
        phone.service.start()
        runCurrent()
        val pushesBefore = server.pushCalls

        advanceTimeBy(SyncService.DEBOUNCE_MS * 3)
        runCurrent()

        assertEquals(pushesBefore, server.pushCalls)
        assertEquals(0, phone.service.pending)
    }

    @Test
    fun startWithoutSessionDoesNothing() = runTest {
        val phone = phone(transport = { null })

        phone.service.start()
        runCurrent()

        assertFalse(phone.service.isRunning)
        assertEquals(0, phone.engines)
        assertNull(phone.device.library.onChange)
    }

    @Test
    fun startTwiceKeepsOneLoopAndOneEngine() = runTest {
        val phone = phone()

        phone.service.start()
        phone.service.start()
        runCurrent()

        assertEquals(1, phone.engines)
        assertTrue(phone.service.isRunning)
    }

    @Test
    fun stopAndForgetStopsTheLoopAndDetaches() = runTest {
        other.library.toggleLike(testTrack(1))
        other.sync(server)
        val phone = phone()
        phone.service.start()
        runCurrent()

        phone.service.stopAndForget()
        other.library.toggleLike(testTrack(2))
        other.sync(server)
        advanceTimeBy(SyncService.INTERVAL_MS * 2)
        runCurrent()

        assertFalse(phone.service.isRunning)
        assertEquals(listOf("sc:1"), phone.device.likedRefs(), "после выхода чужие лайки не приходят")
        assertNull(phone.device.library.onChange)
        assertNull(phone.device.playlists.onChange)
        assertEquals(0, phone.service.pending)
    }

    @Test
    fun editAfterSignOutIsNotSent() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        phone.service.stopAndForget()
        val pushesBefore = server.pushCalls

        phone.device.tick()
        phone.device.library.toggleLike(testTrack(5))
        advanceTimeBy(SyncService.DEBOUNCE_MS * 2)
        runCurrent()

        assertEquals(pushesBefore, server.pushCalls)
        assertNull(server.value("like", "sc:5"))
    }

    @Test
    fun signOutForgetsJournalSoNextAccountMergesCleanly() = runTest {
        val phone = phone()
        phone.device.library.toggleLike(testTrack(1))
        phone.service.start()
        runCurrent()
        phone.service.stopAndForget()

        val second = MemorySyncServer()
        // сброшенный движок мёртв: новый вход — новый движок на тех же хранилищах и файле журнала
        val again = Phone(backgroundScope, phone.device, { second }, engine = phone.device::freshEngine)
        again.service.start()
        runCurrent()

        // журнал забыт: лайк уходит новому аккаунту целиком, а не «как уже отправленный»
        assertNotNull(second.value("like", "sc:1"))
    }

    @Test
    fun exchangeFinishingAfterSignOutDoesNotShowSyncedJustNow() = runTest {
        val inPull = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var hold = false
        val gate = object : StubTransport() {
            override suspend fun pull(since: Long): SyncPullReply {
                if (hold) {
                    inPull.complete(Unit)
                    release.await()
                }
                return super.pull(since)
            }
        }
        val phone = phone(transport = { gate })
        phone.service.start()
        runCurrent()
        hold = true

        val exchange = async { phone.service.syncNow() }
        runCurrent()
        assertTrue(inPull.isCompleted, "обмен дошёл до pull и ждёт")
        phone.service.stopAndForget() // выход из аккаунта посреди обмена
        release.complete(Unit)
        runCurrent()
        exchange.await()

        assertNull(phone.service.status.value.lastSyncAt, "после выхода «синхронизировано» не показываем")
        assertNull(phone.service.status.value.lastReport)
        assertFalse(phone.service.status.value.syncing)
    }

    @Test
    fun syncNowReportsFailureAndRecovers() = runTest {
        var down = false
        val phone = phone(transport = { if (down) DownTransport() else server })
        phone.service.start()
        runCurrent()

        down = true
        val failed = phone.service.syncNow()
        down = false
        val recovered = phone.service.syncNow()

        assertFalse(failed)
        assertTrue(recovered)
        assertNull(phone.service.status.value.lastError)
    }

    @Test
    fun failedExchangeLeavesAnError() = runTest {
        val phone = phone(transport = { DownTransport() })
        phone.service.start()
        runCurrent()

        assertEquals("Не удалось синхронизировать. Попробуй ещё раз.", phone.service.status.value.lastError)
        assertFalse(phone.service.status.value.syncing)
    }

    @Test
    fun syncNowWithoutEngineIsHarmless() = runTest {
        val phone = phone()

        assertTrue(phone.service.syncNow())
        assertEquals(0, phone.engines)
    }

    @Test
    fun becomingActiveExchangesRightAway() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        other.library.toggleLike(testTrack(4))
        other.sync(server)

        phone.service.appBecameActive()
        runCurrent()

        assertEquals(listOf("sc:4"), phone.device.likedRefs())
    }

    @Test
    fun becomingActiveStartsSyncThatWasMissed() = runTest {
        var session = false
        val phone = phone(transport = { if (session) server else null })
        phone.service.start()
        session = true

        phone.service.appBecameActive()
        runCurrent()

        assertTrue(phone.service.isRunning)
    }

    @Test
    fun leavingSendsPendingWithoutWaitingForThePause() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        phone.device.tick()
        phone.device.library.toggleLike(testTrack(8))
        runCurrent() // сверка с журналом прошла, до отправки ещё ждать

        phone.service.appWillLeave()
        runCurrent()

        assertNotNull(server.value("like", "sc:8"))
    }

    @Test
    fun leavingWithNothingPendingDoesNotExchange() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        val pushes = server.pushCalls

        phone.service.appWillLeave()
        runCurrent()

        assertEquals(pushes, server.pushCalls)
    }

    @Test
    fun massDeleteIsBlockedByDefaultAndAllowedByWindow() = runTest {
        val phone = phone()
        for (id in 1..60) phone.device.library.toggleLike(testTrack(id))
        phone.service.start()
        runCurrent()
        val refs = phone.device.likedRefs().toSet()

        phone.device.tick()
        phone.device.library.removeLiked(refs)
        assertTrue(phone.service.syncNow())
        assertEquals(60, phone.device.likedRefs().size, "защита вернула пропавшее")

        phone.service.allowMassDelete(60)
        phone.device.tick()
        phone.device.library.removeLiked(refs)
        assertTrue(phone.service.syncNow())
        assertEquals(0, phone.device.likedRefs().size)
        assertEquals(JsonNull, server.value("like", "sc:1"))
    }

    @Test
    fun singleRemovalDoesNotOpenTheWindow() = runTest {
        val phone = phone()
        for (id in 1..60) phone.device.library.toggleLike(testTrack(id))
        phone.service.start()
        runCurrent()

        phone.service.allowMassDelete(1)
        phone.device.tick()
        phone.device.library.removeLiked(phone.device.likedRefs().toSet())
        phone.service.syncNow()

        assertEquals(60, phone.device.likedRefs().size)
    }

    @Test
    fun sendWholePushesEverything() = runTest {
        val phone = phone()
        phone.service.start()
        runCurrent()
        phone.device.library.toggleLike(testTrack(1))
        phone.device.tick()

        assertTrue(phone.service.syncWhole(SyncService.Whole.SEND))

        assertNotNull(server.value("like", "sc:1"))
    }

    @Test
    fun takeWholeBringsServerState() = runTest {
        other.library.toggleLike(testTrack(2))
        other.sync(server)
        val phone = phone(transport = { server })
        phone.service.start()
        runCurrent()
        phone.device.library.removeLiked(setOf("sc:2"))

        assertTrue(phone.service.syncWhole(SyncService.Whole.TAKE))

        assertEquals(listOf("sc:2"), phone.device.likedRefs())
    }

    @Test
    fun lateWholeResponseCannotChangeNewSessionStatus() = runTest {
        for (unauthorized in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val gate = object : StubTransport() {
                override suspend fun snapshotPage(after: Long): SnapshotPage {
                    release.await()
                    if (unauthorized) throw ApiError(401, "unauthorized", "Сеанс завершён")
                    return SnapshotPage(7, emptyList(), 7, false)
                }
            }
            val device = StoreDevice("phone")
            val service = Phone(backgroundScope, device, { gate }, device::freshEngine).service
            service.start()
            runCurrent()
            val old = async { service.syncWhole(SyncService.Whole.TAKE) }
            runCurrent()
            assertTrue(service.status.value.syncing)
            service.stopAndForget()
            service.start()
            runCurrent()
            val fresh = service.status.value
            release.complete(Unit)
            assertFalse(old.await())
            assertEquals(fresh, service.status.value)
            assertTrue(service.syncNow())
            assertNotNull(service.status.value.lastSyncAt)
            service.stopAndForget()
        }
    }

    @Test
    fun syncWholeWithoutEngineFails() = runTest {
        val phone = phone()

        assertFalse(phone.service.syncWhole(SyncService.Whole.SEND))
        assertNotNull(phone.service.status.value.lastError)
    }

    @Test
    fun localEditDuringApplyIsScannedAndSentAfterIt() = runTest {
        val remote = SyncDevice("remote", tempDir())
        remote.likes.fill(1..1)
        remote.sync(server)
        val likes = MapAdapter("like")
        val device = SyncDevice("phone", tempDir(), likes = likes)
        lateinit var service: SyncService
        // «человек лайкнул», пока движок применяет пришедшее: уведомление хранилища падает на isApplying
        likes.accepts = { change ->
            if (change.key == "k1") {
                likes.values["mine"] = jsonOf(7)
                service.noteLocalChange()
            }
            true
        }
        service = SyncService(scope = backgroundScope, makeEngine = { device.engine }, transport = { server })

        service.start()
        runCurrent()
        advanceTimeBy(SyncService.DEBOUNCE_MS + 1)
        runCurrent()

        assertNotNull(server.value("like", "mine"), "правка посреди приёма ушла, не дожидаясь круга цикла")
    }

    @Test
    fun noiseFromStoresDuringApplyDoesNotCauseAnExtraPush() = runTest {
        val id = other.playlists.create("Дорога", (1..3).map(::testTrack))!!
        other.sync(server)
        val phone = phone()
        phone.service.start()
        runCurrent()
        assertNotNull(phone.device.playlists.playlist(id), "плейлист пришёл")
        val pushesBefore = server.pushCalls

        advanceTimeBy(SyncService.DEBOUNCE_MS * 3)
        runCurrent()

        assertEquals(pushesBefore, server.pushCalls, "пришедшее не отправляется обратно")
    }
}
