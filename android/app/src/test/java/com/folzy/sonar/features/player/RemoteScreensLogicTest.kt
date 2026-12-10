package com.folzy.sonar.features.player

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.remote.PCTransferState
import com.folzy.sonar.core.remote.RemotePC
import com.folzy.sonar.core.remote.RemotePhase
import com.folzy.sonar.core.remote.RemoteState
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.core.remote.RemoteUiState
import com.folzy.sonar.core.sync.SyncStatus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Что показывают «Где играть», карточки синка и файлов с ПК и экран пульта — без Compose.
class RemoteScreensLogicTest {
    private val office = RemotePC("pc-1", "Офис", "192.168.0.5", 7000)
    private val home = RemotePC("pc-2", "Дом", "192.168.0.6", 7000)
    private fun track(ref: String) = Track(ref = ref, title = ref, artist = "a")

    @Test
    fun statusTextFollowsPhase() {
        assertEquals("", DevicePickerLogic.statusText(RemotePhase.Idle))
        assertEquals("Подключаюсь…", DevicePickerLogic.statusText(RemotePhase.Connecting))
        assertEquals("Нужен код с экрана ПК", DevicePickerLogic.statusText(RemotePhase.NeedsCode))
        assertEquals("Играет здесь", DevicePickerLogic.statusText(RemotePhase.Connected))
        assertEquals("ПК не ответил", DevicePickerLogic.statusText(RemotePhase.Failed("ПК не ответил")))
    }

    @Test
    fun scannedQrTargetComesFirstWhenSearchDidNotFindIt() {
        assertEquals(listOf(office, home), DevicePickerLogic.computers(office, listOf(home)))
        assertEquals(listOf(home, office), DevicePickerLogic.computers(office, listOf(home, office)))
        assertEquals(listOf(home), DevicePickerLogic.computers(null, listOf(home)))
    }

    @Test
    fun phoneRowIsSelectedUntilPcChosen() {
        val none = DevicePickerLogic.phoneRow(RemoteUiState())
        assertTrue(none.selected)
        assertEquals("Играет здесь", none.subtitle)
        val chosen = DevicePickerLogic.phoneRow(RemoteUiState(target = office))
        assertFalse(chosen.selected)
        assertNull(chosen.subtitle)
    }

    @Test
    fun pcRowShowsStatusOnlyForChosenPc() {
        val connecting = RemoteUiState(target = office, phase = RemotePhase.Connecting)
        val row = DevicePickerLogic.pcRow(office, connecting)
        assertTrue(row.busy)
        assertFalse(row.selected)
        assertEquals("Подключаюсь…", row.subtitle)
        val other = DevicePickerLogic.pcRow(home, connecting)
        assertFalse(other.busy)
        assertNull(other.subtitle)
        val connected = DevicePickerLogic.pcRow(office, RemoteUiState(target = office, phase = RemotePhase.Connected))
        assertTrue(connected.selected)
        assertFalse(connected.busy)
    }

    @Test
    fun idleChosenPcHasNoEmptySubtitle() {
        assertNull(DevicePickerLogic.pcRow(office, RemoteUiState(target = office, phase = RemotePhase.Idle)).subtitle)
    }

    @Test
    fun hintDependsOnBrowseFailure() {
        assertTrue(DevicePickerLogic.hint(browseFailed = true).contains("локальной сети"))
        assertTrue(DevicePickerLogic.hint(browseFailed = false).startsWith("Ищу Sonar"))
        assertTrue(DevicePickerLogic.hint(browseFailed = false, localNetworkDenied = true).startsWith("Нет доступа к локальной сети"))
    }

    @Test
    fun codeEntryOnlyWhenChosenPcAsksForCode() {
        assertTrue(DevicePickerLogic.showsCodeEntry(RemoteUiState(target = office, phase = RemotePhase.NeedsCode)))
        assertFalse(DevicePickerLogic.showsCodeEntry(RemoteUiState(target = null, phase = RemotePhase.NeedsCode)))
        assertFalse(DevicePickerLogic.showsCodeEntry(RemoteUiState(target = office, phase = RemotePhase.Connected)))
    }

    @Test
    fun codeIsCleanedAndSubmittedOnlyWhenComplete() {
        assertEquals("123", DevicePickerLogic.cleanCode("1 2-3"))
        assertEquals("123456", DevicePickerLogic.cleanCode("123456789"))
        assertNull(DevicePickerLogic.autoSubmit("12345"))
        assertEquals("123456", DevicePickerLogic.autoSubmit("123 456"))
        assertFalse(DevicePickerLogic.canSubmit("12345"))
        assertTrue(DevicePickerLogic.canSubmit("123456"))
        assertFalse(DevicePickerLogic.canSubmit("123456", RemotePhase.Connecting), "идёт вход — «Привязать» неактивна")
        assertTrue(DevicePickerLogic.canSubmit("123456", RemotePhase.NeedsCode))
    }

    @Test
    fun syncCardOnlyForPcThatSyncsNow() {
        val pc = RemoteSyncPC("pc-1", "Офис")
        assertEquals(pc, DevicePickerLogic.syncCardPc(pc, "pc-1"))
        assertNull(DevicePickerLogic.syncCardPc(pc, "pc-2"))
        assertNull(DevicePickerLogic.syncCardPc(pc, null))
        assertNull(DevicePickerLogic.syncCardPc(null, "pc-1"))
    }

    @Test
    fun filesCardNeedsKeyAndNetwork() {
        val pc = RemoteSyncPC("pc-1", "Офис")
        assertEquals(pc, DevicePickerLogic.filesCardPc(pc, hasKey = true, offline = false))
        assertNull(DevicePickerLogic.filesCardPc(pc, hasKey = false, offline = false))
        assertNull(DevicePickerLogic.filesCardPc(pc, hasKey = true, offline = true))
        assertNull(DevicePickerLogic.filesCardPc(null, hasKey = true, offline = false))
    }

    @Test
    fun syncCardStatusPrefersSyncingThenErrorThenTime() {
        val pc = RemoteSyncPC("pc-1", "Офис")
        assertEquals("Синхронизация с Офис", SyncCardLogic.title(pc))
        assertEquals("Синхронизирую…", SyncCardLogic.status(SyncStatus(syncing = true, lastError = "x"), 0))
        assertEquals("Нет связи с Офис", SyncCardLogic.status(SyncStatus(lastError = "Нет связи с Офис"), 0))
        assertEquals("Ещё не синхронизировались", SyncCardLogic.status(SyncStatus(), 0))
        assertEquals("Синхронизировано только что", SyncCardLogic.status(SyncStatus(lastSyncAt = 1_000), 1_500))
        assertEquals("Синхронизировано 5 мин назад", SyncCardLogic.status(SyncStatus(lastSyncAt = 0), 300_000))
    }

    @Test
    fun syncCardErrorColorOnlyWhenNotRunning() {
        assertTrue(SyncCardLogic.isError(SyncStatus(lastError = "x")))
        assertFalse(SyncCardLogic.isError(SyncStatus(syncing = true, lastError = "x")))
        assertFalse(SyncCardLogic.isError(SyncStatus()))
    }

    @Test
    fun filesCardStatusCountsFromOne() {
        assertEquals("Смотрю, что скачано на ПК…", PCFilesCardLogic.status(PCTransferState(running = true)))
        assertEquals("Забираю 1 из 3…", PCFilesCardLogic.status(PCTransferState(running = true, done = 0, total = 3)))
        assertEquals("Забираю 3 из 3…", PCFilesCardLogic.status(PCTransferState(running = true, done = 3, total = 3)))
    }

    @Test
    fun filesCardStatusAfterRun() {
        assertEquals("", PCFilesCardLogic.status(PCTransferState()))
        assertEquals("Всё скачанное с ПК уже здесь", PCFilesCardLogic.status(PCTransferState(lastCount = 0)))
        assertEquals("Забрано треков: 4", PCFilesCardLogic.status(PCTransferState(lastCount = 4)))
        assertEquals("ПК не ответил", PCFilesCardLogic.status(PCTransferState(lastError = "ПК не ответил", lastCount = 4)))
        assertTrue(PCFilesCardLogic.isError(PCTransferState(lastError = "e")))
        assertFalse(PCFilesCardLogic.isError(PCTransferState(running = true, lastError = "e")))
    }

    @Test
    fun filesProgressMixesDoneFilesAndCurrentShare() {
        assertEquals(0f, PCFilesCardLogic.progress(PCTransferState(running = true, total = 0)))
        assertEquals(0.5f, PCFilesCardLogic.progress(PCTransferState(running = true, done = 1, total = 4, fileProgress = 1.0)))
        assertEquals(1f, PCFilesCardLogic.progress(PCTransferState(running = true, done = 4, total = 4, fileProgress = 0.5)))
        assertTrue(PCFilesCardLogic.showsProgress(PCTransferState(running = true, total = 2)))
        assertFalse(PCFilesCardLogic.showsProgress(PCTransferState(running = true, total = 0)))
        assertFalse(PCFilesCardLogic.showsProgress(PCTransferState(running = false, total = 2)))
    }

    private fun playing(positionMs: Int, durationMs: Int, playing: Boolean = true) = RemoteUiState(
        target = office,
        phase = RemotePhase.Connected,
        state = RemoteState(track = track("t"), positionMs = positionMs, durationMs = durationMs, playing = playing),
        receivedAtMs = 10_000,
    )

    @Test
    fun positionAdvancesWithOwnClockWhilePlaying() {
        val ui = playing(positionMs = 30_000, durationMs = 200_000)
        assertEquals(30_000L, RemotePlayerLogic.positionMs(ui, nowMs = 10_000))
        assertEquals(35_000L, RemotePlayerLogic.positionMs(ui, nowMs = 15_000))
        assertEquals(0.175f, RemotePlayerLogic.fraction(ui, nowMs = 15_000), 0.0001f)
    }

    @Test
    fun positionStandsOnPauseAndStopsAtTheEnd() {
        assertEquals(30_000L, RemotePlayerLogic.positionMs(playing(30_000, 200_000, playing = false), nowMs = 99_000))
        assertEquals(200_000L, RemotePlayerLogic.positionMs(playing(190_000, 200_000), nowMs = 99_000))
        assertEquals(1f, RemotePlayerLogic.fraction(playing(190_000, 200_000), nowMs = 99_000))
    }

    @Test
    fun fractionWithoutDurationIsZero() {
        assertEquals(0f, RemotePlayerLogic.fraction(playing(5_000, 0), nowMs = 12_000))
        assertEquals(0f, RemotePlayerLogic.fraction(RemoteUiState(), nowMs = 12_000))
    }

    @Test
    fun upNextTitleUsesContextName() {
        assertEquals("Далее", RemotePlayerLogic.upNextTitle(null))
        assertEquals("Далее", RemotePlayerLogic.upNextTitle(RemoteState(contextTitle = "")))
        assertEquals("Далее · Любимые", RemotePlayerLogic.upNextTitle(RemoteState(contextTitle = "Любимые")))
    }

    @Test
    fun waveButtonOnlyForEmptyQueue() {
        assertTrue(RemotePlayerLogic.showsWave(null))
        assertTrue(RemotePlayerLogic.showsWave(RemoteState()))
        assertFalse(RemotePlayerLogic.showsWave(RemoteState(queue = listOf(track("a")))))
    }

    @Test
    fun progressRowNeedsTrackAndControlsNeedConnection() {
        assertFalse(RemotePlayerLogic.showsProgress(RemoteState()))
        assertTrue(RemotePlayerLogic.showsProgress(RemoteState(track = track("a"))))
        assertTrue(RemotePlayerLogic.controlsEnabled(playing(0, 1)))
        assertFalse(RemotePlayerLogic.controlsEnabled(playing(0, 1).copy(phase = RemotePhase.Connecting)))
    }

    @Test
    fun chipNamesThePc() {
        assertEquals("Играет на Офис", RemotePlayerLogic.playingOn(playing(0, 1)))
    }
}
