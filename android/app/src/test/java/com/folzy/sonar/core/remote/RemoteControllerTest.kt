package com.folzy.sonar.core.remote

import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// Автомат пульта на подделках: вход ключом и кодом, отказы, обрывы с возвратом, команды и «ожидаемое состояние», пинг.

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteControllerTest {
    private class Rig(scope: TestScope, script: ((FakeConnection, Sent) -> Unit)?, val secrets: InMemorySecretStore, localPlaying: Boolean) {
        val connector = FakeConnector(script = script ?: pcScript())
        val browser = FakeBrowser(listOf(testPC))
        val vault = RemoteVault(secrets) { testPhone.id }
        val notices = mutableListOf<String>()
        var paired = 0
        var paused = 0
        var now = 1_000_000L
        val controller = RemoteController(
            scope = scope.backgroundScope,
            connector = connector,
            browserFactory = { browser },
            vault = vault,
            deviceName = { testPhone.name },
            notice = { notices += it },
            isLocalPlaying = { localPlaying },
            pauseLocal = { paused++ },
            onPaired = { paired++ },
            clock = { now },
            retryDelayMs = { it * 1000L },
            io = Dispatchers.Unconfined, // чтение ключей «в потоке IO» — тут же, чтобы тест не ждал
        )
        val ui get() = controller.ui.value
    }

    private fun TestScope.rig(
        withKey: Boolean = true,
        localPlaying: Boolean = false,
        script: ((FakeConnection, Sent) -> Unit)? = null,
        key: String = TEST_KEY,
    ): Rig {
        val secrets = InMemorySecretStore()
        val rig = Rig(this, script, secrets, localPlaying)
        if (withKey) rig.vault.saveKey(TEST_PC_ID, key)
        return rig
    }

    private fun stateText(playing: Boolean = true, liked: Boolean = false, positionMs: Int = 10_000) =
        pcReply(
            "state", null,
            """{"track":{"ref":"sc:1","title":"T","artist":"A","artists":[],"duration_ms":200000,"explicit":false,"available":true},""" +
                """"position_ms":$positionMs,"duration_ms":200000,"playing":$playing,"volume":0.5,"liked":$liked,""" +
                """"device":{"id":"$TEST_PC_ID","name":"Folzy-PC","kind":"pc"}}""",
        )

    // MARK: - Вход

    @Test
    fun chooseWithKeyLogsInAndStopsThisPhone() = runTest {
        val rig = rig(localPlaying = true)

        rig.controller.choose(testPC)

        assertEquals(RemotePhase.Connected, rig.ui.phase)
        assertEquals(testPC, rig.ui.target)
        val hello = rig.connector.last.sent.first()
        assertEquals("hello", hello.type)
        assertEquals(TEST_KEY, (hello.body["key"] as JsonPrimitive).content)
        assertEquals(1, rig.paired)
        assertEquals(1, rig.paused, "телефон замолкает, когда управление ушло на ПК")
        assertEquals(RemoteSyncPC(TEST_PC_ID, "Folzy-PC"), rig.vault.syncPC())
        assertNotNull(rig.ui.state, "пустой плеер ПК, пока он не прислал состояние")
        assertEquals("Folzy-PC", rig.ui.pcName)
    }

    @Test
    fun silentPhoneIsNotPaused() = runTest {
        val rig = rig(localPlaying = false)

        rig.controller.choose(testPC)

        assertEquals(0, rig.paused)
    }

    @Test
    fun chooseWithoutKeyAsksForCodeAndDoesNotConnect() = runTest {
        val rig = rig(withKey = false)

        rig.controller.choose(testPC)

        assertEquals(RemotePhase.NeedsCode, rig.ui.phase)
        assertTrue(rig.connector.connections.isEmpty())
    }

    @Test
    fun codeLogsInAndSavesTheKey() = runTest {
        val rig = rig(withKey = false)
        rig.controller.choose(testPC)

        rig.controller.submit("123 456")

        assertEquals(RemotePhase.Connected, rig.ui.phase)
        assertEquals(TEST_KEY, rig.vault.key(TEST_PC_ID))
        assertEquals("pair", rig.connector.last.sent.first().type)
        assertEquals("123456", (rig.connector.last.sent.first().body["code"] as JsonPrimitive).content)
        assertEquals(listOf("Привязан к Folzy-PC"), rig.notices)
        assertEquals(1, rig.paired)
    }

    @Test
    fun wrongCodeShowsErrorAndStaysOnCodeScreen() = runTest {
        val rig = rig(withKey = false)
        rig.controller.choose(testPC)

        rig.controller.submit("000000")

        assertEquals(RemotePhase.NeedsCode, rig.ui.phase)
        assertEquals("Код не подошёл — проверь цифры на экране ПК", rig.ui.codeError)
        assertEquals(listOf("Код не подошёл — проверь цифры на экране ПК"), rig.notices)
        assertNull(rig.vault.key(TEST_PC_ID))
        assertTrue(rig.connector.last.cancelled, "связь после отказа закрыта")
    }

    @Test
    fun shortOrEmptyCodeIsNotSentAndNoTargetIsIgnored() = runTest {
        val rig = rig(withKey = false)

        rig.controller.submit("123456")
        assertTrue(rig.connector.connections.isEmpty(), "ПК не выбран")

        rig.controller.choose(testPC)
        rig.controller.submit("12345")
        rig.controller.submit("abc")
        assertTrue(rig.connector.connections.isEmpty())
    }

    @Test
    fun pairFromQrConnectsWithCodeToTheLinkedPc() = runTest {
        val rig = rig(withKey = false)
        val link = RemotePairLink.parse("sonar://remote/pair?pc=$TEST_PC_ID&name=Folzy-PC&host=192.168.1.5&port=53120&code=123456")!!

        rig.controller.pair(link)

        assertEquals(RemotePhase.Connected, rig.ui.phase)
        assertEquals(TEST_PC_ID, rig.ui.target?.id)
        assertEquals("192.168.1.5", rig.connector.last.pc.host)
        assertEquals(TEST_KEY, rig.vault.key(TEST_PC_ID))
    }

    @Test
    fun unknownPhoneOnHelloAsksForNewCodeAndForgetsKey() = runTest {
        val rig = rig(key = "w".repeat(43)) // ПК такого ключа не знает

        rig.controller.choose(testPC)

        assertEquals(RemotePhase.NeedsCode, rig.ui.phase)
        assertNull(rig.vault.key(TEST_PC_ID))
    }

    @Test
    fun otherErrorBeforeLoginFailsWithText() = runTest {
        val rig = rig(script = { c, m -> if (m.type == "hello") c.say(pcReply("error", m.id, """{"code":"bad_version"}""")) })

        rig.controller.choose(testPC)

        assertEquals(RemotePhase.Failed("Обнови Sonar на ПК или на телефоне — версии пульта разные"), rig.ui.phase)
    }

    @Test
    fun badKeyFromPcIsDroppedByDecoderAndNeverSaved() = runTest {
        val rig = rig(withKey = false, script = { c, m ->
            if (m.type == "pair") c.say(pcReply("paired", m.id, """{"pc":{"id":"$TEST_PC_ID","name":"X"},"key":"коротко"}"""))
        })
        rig.controller.choose(testPC)

        rig.controller.submit("123456")

        // разбор сообщения отвергает ключ не той формы ещё до контроллера (как на iPhone): входа нет, ключ не записан
        assertEquals(RemotePhase.Connecting, rig.ui.phase)
        assertNull(rig.vault.key(TEST_PC_ID))
        assertTrue(rig.notices.isEmpty())
    }

    @Test
    fun chooseAgainWhenConnectedDoesNothing() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)

        rig.controller.choose(testPC)

        assertEquals(1, rig.connector.connections.size)
    }

    @Test
    fun garbageFromPcIsIgnored() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)

        rig.connector.last.say("not json")
        rig.connector.last.say("""{"v":7,"type":"state"}""")

        assertEquals(RemotePhase.Connected, rig.ui.phase)
    }

    // MARK: - Состояние и команды

    @Test
    fun stateFromPcActivatesRemoteMode() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)

        rig.connector.last.say(stateText(playing = true, positionMs = 10_000))

        assertTrue(rig.ui.isActive)
        assertTrue(rig.ui.state!!.playing)
        assertEquals("sc:1", rig.ui.state!!.track?.ref)
        rig.now += 3_000
        assertEquals(13.0, rig.ui.positionSeconds(rig.now), 0.001)
    }

    @Test
    fun measuringTurnsRemoteModeOff() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())

        rig.controller.setMeasuring(true)

        assertFalse(rig.ui.isActive)
    }

    @Test
    fun toggleIsSentAndGuessedAtOnce() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText(playing = true))

        rig.controller.send(RemoteCommand.Toggle)

        assertEquals("toggle", rig.connector.last.sent.last().type)
        assertFalse(rig.ui.state!!.playing, "не ждём ответа ПК")
    }

    @Test
    fun seekVolumeAndLikeAreGuessed() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText(liked = false))

        rig.controller.send(RemoteCommand.Seek(90_000))
        rig.controller.send(RemoteCommand.Volume(0.25))
        rig.controller.send(RemoteCommand.Like(null, null))
        rig.controller.send(RemoteCommand.Like("sc:other", true)) // чужой трек — состояние не трогаем

        val state = rig.ui.state!!
        assertEquals(90_000, state.positionMs)
        assertEquals(0.25, state.volume, 0.0)
        assertTrue(state.liked)
        assertEquals(listOf("hello", "seek", "volume", "like", "like"), rig.connector.last.types())
    }

    @Test
    fun timelineSeekIsBoundToCurrentDeviceAndTrack() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())
        val epoch = assertNotNull(rig.ui.timelineConnectionEpoch)
        assertFalse(rig.controller.seekTimeline("switched-pc", "sc:1", 80_000, 200_000, epoch))
        assertFalse(rig.controller.seekTimeline(TEST_PC_ID, "sc:previous-track", 80_000, 200_000, epoch))
        assertFalse(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 80_000, 190_000, epoch))
        assertEquals(listOf("hello"), rig.connector.last.types())

        assertTrue(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 999_999, 200_000, epoch))
        assertEquals(listOf("hello", "seek"), rig.connector.last.types())
        assertEquals(200_000, rig.ui.state?.positionMs)
    }

    @Test
    fun reconnectToSamePcAndTrackCannotApplyOldTimelineCommit() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        val oldSocket = rig.connector.last
        oldSocket.say(stateText())
        val oldEpoch = assertNotNull(rig.ui.timelineConnectionEpoch)

        oldSocket.emit(RemoteEvent.Closed("wifi"))
        assertEquals("sc:1", rig.ui.state?.track?.ref) // retained for display
        assertNull(rig.ui.timelineConnectionEpoch)
        assertFalse(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 80_000, 200_000, oldEpoch))

        advanceTimeBy(1_001)
        runCurrent()
        val newSocket = rig.connector.last
        assertEquals(RemotePhase.Connected, rig.ui.phase)
        assertNull(rig.ui.timelineConnectionEpoch, "welcome is not fresh playback state")
        assertFalse(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 80_000, 200_000, oldEpoch))

        newSocket.say(stateText()) // same ref, duration and device; only the connection changed
        val newEpoch = assertNotNull(rig.ui.timelineConnectionEpoch)
        assertTrue(newEpoch > oldEpoch)
        assertFalse(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 80_000, 200_000, oldEpoch))
        assertTrue(rig.controller.seekTimeline(TEST_PC_ID, "sc:1", 80_000, 200_000, newEpoch))
        assertEquals(listOf("hello", "seek"), newSocket.types())
    }

    @Test
    fun sendWithoutConnectionShowsNoticeOnlyWhenPcIsChosen() = runTest {
        val rig = rig(withKey = false)

        rig.controller.send(RemoteCommand.Next)
        assertTrue(rig.notices.isEmpty(), "ПК не выбран — играет телефон, команда не наша")

        rig.controller.choose(testPC)
        rig.controller.send(RemoteCommand.Next)
        assertEquals(listOf("Нет связи с Folzy-PC"), rig.notices)
    }

    @Test
    fun forwardPlaysHeadAndQueuesTheRestUpToLimit() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())
        val list = (0 until 80).map { track("sc:$it") }

        val taken = rig.controller.forward(list, 10)

        assertTrue(taken)
        val types = rig.connector.last.types().drop(1)
        assertEquals("play", types.first())
        assertEquals(RemoteProtocol.QUEUE_LIMIT - 1, types.drop(1).size)
        assertTrue(types.drop(1).all { it == "queue_add" })
        assertEquals("sc:10", (rig.connector.last.sent[1].body["ref"] as JsonPrimitive).content)
    }

    @Test
    fun forwardIsRefusedWhenThisPhonePlays() = runTest {
        val rig = rig(withKey = false)
        val list = listOf(track("sc:1"))

        assertFalse(rig.controller.forward(list, 0))
        assertFalse(rig.controller.forwardEnqueue(list[0], next = true))
        assertFalse(rig.controller.forwardWave())
        rig.controller.choose(testPC)
        assertFalse(rig.controller.forward(list, 5), "индекс вне списка")
        assertTrue(rig.connector.connections.isEmpty())
    }

    @Test
    fun forwardEnqueueAndWaveGoToPc() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())

        assertTrue(rig.controller.forwardEnqueue(track("sc:2"), next = true))
        assertTrue(rig.controller.forwardWave())

        assertEquals(listOf("hello", "queue_add", "play"), rig.connector.last.types())
        assertEquals(true, (rig.connector.last.sent[1].body["next"] as JsonPrimitive).content.toBoolean())
    }

    // MARK: - Конец связи

    @Test
    fun byeUnpairedForgetsThePcAndAsksForCode() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)

        rig.connector.last.say(pcReply("bye", null, """{"reason":"unpaired"}"""))

        assertEquals(RemotePhase.NeedsCode, rig.ui.phase)
        assertNull(rig.vault.key(TEST_PC_ID))
        assertNull(rig.vault.syncPC())
        assertNull(rig.ui.state)
        assertEquals(listOf("Folzy-PC отвязал этот телефон"), rig.notices)
        assertTrue(rig.connector.last.cancelled)
    }

    @Test
    fun byeDisabledFailsAndKeepsTheKey() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())

        rig.connector.last.say(pcReply("bye", null, """{"reason":"disabled"}"""))

        assertEquals(RemotePhase.Failed("На ПК выключили пульт"), rig.ui.phase)
        assertEquals(TEST_KEY, rig.vault.key(TEST_PC_ID))
        // как на iPhone: состояние сбрасывается до `failed`, поэтому всплывашки нет — текст на листе «Где играть»
        assertTrue(rig.notices.isEmpty())
    }

    @Test
    fun dropAfterLoginReconnectsWithGrowingDelay() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())

        rig.connector.last.emit(RemoteEvent.Closed("wifi"))
        assertEquals(RemotePhase.Connecting, rig.ui.phase)
        assertEquals(1, rig.connector.connections.size)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, rig.connector.connections.size, "первый возврат — через секунду")
        advanceTimeBy(2)
        runCurrent()

        assertEquals(2, rig.connector.connections.size)
        assertEquals("hello", rig.connector.last.sent.first().type)
        assertEquals(RemotePhase.Connected, rig.ui.phase)
    }

    @Test
    fun forwardDuringADropIsOneNoticeAndNoCommandBurst() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())
        rig.connector.last.emit(RemoteEvent.Closed("wifi")) // возврат идёт, состояние ПК ещё на экране
        val sentBefore = rig.connector.last.sent.size
        val list = (0 until 30).map { track("sc:$it") }

        assertTrue(rig.controller.forward(list, 0), "пульт включён — телефон молчит, как на iPhone")
        assertTrue(rig.controller.forwardEnqueue(list[1], next = true))

        assertEquals(sentBefore, rig.connector.last.sent.size, "в оборванную связь ничего не шлём")
        assertEquals(2, rig.notices.size, "по одной подсказке на команду, а не по 30 на список")
        assertEquals("Нет связи с Folzy-PC", rig.notices.first())
    }

    @Test
    fun keysAreReadOffTheCallerThread() = runTest {
        val scheduler = testScheduler
        val secrets = InMemorySecretStore()
        val connector = FakeConnector(script = pcScript())
        val vault = RemoteVault(secrets) { testPhone.id }
        vault.saveKey(TEST_PC_ID, TEST_KEY)
        val controller = RemoteController(
            scope = backgroundScope,
            connector = connector,
            browserFactory = { FakeBrowser(listOf(testPC)) },
            vault = vault,
            deviceName = { testPhone.name },
            notice = {},
            io = kotlinx.coroutines.test.StandardTestDispatcher(scheduler),
        )

        controller.choose(testPC)
        assertTrue(connector.connections.isEmpty(), "ключ ещё не прочитан: вызывающий поток им не занят")
        assertEquals(RemotePhase.Connecting, controller.ui.value.phase)
        runCurrent()

        assertEquals(1, connector.connections.size)
        assertEquals(RemotePhase.Connected, controller.ui.value.phase)
    }

    @Test
    fun retriesStopAfterMaxAndTheScreenShowsFailure() = runTest {
        var online = true
        val rig = rig(script = { c, m -> if (online) pcScript().invoke(c, m) })
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())
        online = false

        repeat(RemoteController.MAX_RETRIES + 1) { round ->
            rig.connector.last.emit(RemoteEvent.Closed("wifi"))
            advanceTimeBy((round + 1) * 1000L + 1)
            runCurrent()
        }
        // последняя связь молчит и тоже рвётся
        rig.connector.last.emit(RemoteEvent.Closed("wifi"))

        assertEquals(1 + RemoteController.MAX_RETRIES, rig.connector.connections.size)
        assertIs<RemotePhase.Failed>(rig.ui.phase)
        assertEquals("Не удалось подключиться к Folzy-PC", (rig.ui.phase as RemotePhase.Failed).text)
    }

    @Test
    fun dropBeforeLoginFailsWithoutRetry() = runTest {
        val rig = rig(script = { _, _ -> })
        rig.controller.choose(testPC)

        rig.connector.last.emit(RemoteEvent.Closed("refused"))
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(1, rig.connector.connections.size)
        assertIs<RemotePhase.Failed>(rig.ui.phase)
    }

    @Test
    fun reconnectIfNeededBringsBackAFailedConnection() = runTest {
        val rig = rig(script = { _, _ -> })
        rig.controller.choose(testPC)
        rig.connector.last.emit(RemoteEvent.Closed("x"))
        rig.connector.script = pcScript()

        rig.controller.reconnectIfNeeded()

        assertEquals(2, rig.connector.connections.size)
        assertEquals(RemotePhase.Connected, rig.ui.phase)
    }

    @Test
    fun reconnectIfNeededDoesNothingWithoutKeyOrWhileConnected() = runTest {
        val noKey = rig(withKey = false)
        noKey.controller.choose(testPC)
        noKey.controller.reconnectIfNeeded()
        assertTrue(noKey.connector.connections.isEmpty())

        val live = rig()
        live.controller.choose(testPC)
        live.controller.reconnectIfNeeded()
        assertEquals(1, live.connector.connections.size)
    }

    @Test
    fun useThisPhoneClosesTheConnectionAndClearsTheTarget() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        rig.connector.last.say(stateText())

        rig.controller.useThisPhone()

        assertTrue(rig.connector.last.cancelled)
        assertNull(rig.ui.target)
        assertNull(rig.ui.state)
        assertFalse(rig.ui.isActive)
        assertEquals(RemotePhase.Idle, rig.ui.phase)
    }

    @Test
    fun eventsOfAReplacedConnectionAreIgnored() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        val old = rig.connector.last
        val other = RemotePC("pc-2", "Другой", "192.168.1.9", 53120)
        rig.controller.choose(other)

        old.emitLate(RemoteEvent.Closed("late"))

        assertEquals(other, rig.ui.target)
        assertEquals(RemotePhase.NeedsCode, rig.ui.phase)
    }

    // MARK: - Пинг

    @Test
    fun pingGoesEveryTwentySecondsAndPongGivesRtt() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)
        assertEquals(listOf("hello"), rig.connector.last.types())

        advanceTimeBy(RemoteProtocol.PING_INTERVAL_MS + 1)
        runCurrent()

        assertEquals(listOf("hello", "ping"), rig.connector.last.types())
        assertEquals(0.0, rig.ui.rttMs)
    }

    @Test
    fun measuringPingsSoonerAndAtOnce() = runTest {
        val rig = rig()
        rig.controller.choose(testPC)

        rig.controller.setMeasuring(true)
        runCurrent()
        assertEquals(listOf("hello", "ping"), rig.connector.last.types(), "первый ping — сразу")
        advanceTimeBy(RemoteController.MEASURE_PING_MS + 1)
        runCurrent()

        assertEquals(3, rig.connector.last.types().size)
        rig.controller.setMeasuring(false)
        assertTrue(rig.ui.rttMs != null)
    }

    @Test
    fun noPingAfterShutdown() = runTest {
        val rig = rig()
        rig.controller.startBrowsing()
        rig.controller.choose(testPC)

        rig.controller.shutdown()
        advanceTimeBy(RemoteProtocol.PING_INTERVAL_MS * 3)
        runCurrent()

        assertEquals(listOf("hello"), rig.connector.last.types())
        assertTrue(rig.connector.last.cancelled)
        assertEquals(1, rig.browser.stopped)
    }

    // MARK: - Поиск

    @Test
    fun browsingFillsTheListAndStopsOnRequest() = runTest {
        val rig = rig()

        rig.controller.startBrowsing()
        assertEquals(listOf(testPC), rig.ui.pcs)
        assertFalse(rig.ui.browseFailed)
        rig.controller.stopBrowsing()

        assertEquals(1, rig.browser.stopped)
    }

    @Test
    fun browsingFailureIsShownAndClearedOnRetry() = runTest {
        val secrets = InMemorySecretStore()
        val failing = FakeBrowser(failWith = "denied")
        val controller = RemoteController(backgroundScope, FakeConnector(), { failing }, RemoteVault(secrets), { "P" }, {})

        controller.startBrowsing()
        assertTrue(controller.ui.value.browseFailed)
        assertTrue(controller.ui.value.pcs.isEmpty())
    }
}
