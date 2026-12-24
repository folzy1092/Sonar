package com.folzy.sonar.core.telemetry

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendKind
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Когда сводка копится и шлётся (RELEASE_1.0 §Д) — порт `ios/SonarTests/TelemetryLiveTests.swift` ↔ правила `telemetry.svelte.ts`:
// копим только при включённой настройке и входе в аккаунт; выключили — стереть сразу (один раз на переход); офлайн — копим,
// не шлём; 2xx / 400 / 413 / 422 — день стереть, 401 / 429 / 5xx / сеть — оставить.

private class Wire {
    val bodies = mutableListOf<SummaryBody>()
    var failure: ApiError? = null

    suspend fun send(body: SummaryBody) {
        bodies.add(body)
        failure?.let { throw it }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryLiveTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val utc = ZoneId.of("UTC")

    private inner class Env {
        var enabled = true
        var signedIn = true
        var offline = false
        var nowMs = at(13)
        val wire = Wire()
        val file = File(dir.root, "telemetry/daily.json")
        val scope = TestScope(UnconfinedTestDispatcher())
        val enabledChanges = MutableStateFlow(true)
        val readyChanges = MutableStateFlow(false)

        /** Как в приложении: файл прочитан (`start()` делает это в фоне). */
        fun make(): TelemetryLive = makeUnloaded().also { it.loadNow() }

        /** Файл ещё не читали: хуки копят в очередь. */
        fun makeUnloaded(): TelemetryLive = TelemetryLive(
            file = file,
            scope = scope,
            enabled = { enabled },
            signedIn = { signedIn },
            offline = { offline },
            version = "0.6.0",
            send = { wire.send(it) },
            enabledChanges = enabledChanges,
            readyChanges = readyChanges,
            now = { nowMs },
            zone = { utc },
        )
    }

    private fun at(day: Int): Long = ZonedDateTime.of(2026, 12, day, 12, 0, 0, 0, utc).toInstant().toEpochMilli()

    private fun ended(listened: Int = 10_000) =
        DailySummary.TrackInput(mode = "own", ref = "sc:1", listenedMs = listened, durationMs = 200_000, skipped = true)

    private val stat = TransitionStat(kind = "bass", lenSec = 8.0, beatmatch = true, bpmA = 120.0, bpmB = 124.0, keyA = 21, keyB = 3, shift = 0.0)

    @Test
    fun collectsOnlyWhenEnabledAndSignedIn() {
        val env = Env()
        val live = env.make()
        env.enabled = false
        live.mixServed("own")
        assertTrue(live.snapshot.orEmpty().isEmpty(), "настройка выключена — ничего не копим")
        env.enabled = true
        env.signedIn = false
        live.mixEnded(ended())
        live.blendFallback(stat)
        assertTrue(live.snapshot.orEmpty().isEmpty(), "без аккаунта Sonar — ничего не копим")
        env.signedIn = true
        live.mixServed("own")
        assertEquals(1, live.snapshot?.get("2026-12-13")?.modes?.get("own")?.served)
    }

    @Test
    fun offlineStillCollects() {
        val env = Env()
        env.offline = true
        val live = env.make()
        live.mixEnded(ended())
        assertEquals(1, live.snapshot?.get("2026-12-13")?.tracks?.size)
    }

    @Test
    fun saveWritesFileAndNewInstanceReadsIt() {
        val env = Env()
        val live = env.make()
        live.mixServed("own", 3)
        live.saveNow()
        assertTrue(env.file.exists())
        val again = env.make()
        again.mixServed("own")
        assertEquals(4, again.snapshot?.get("2026-12-13")?.modes?.get("own")?.served, "накопленное переживает перезапуск")
    }

    @Test
    fun hooksBeforeTheFileIsReadAreQueuedAndMergedWithoutLoss() {
        val env = Env()
        env.make().apply {
            env.nowMs = at(12)
            mixServed("own", 3)
            blendFallback(stat)
            saveNow()
        }
        env.nowMs = at(12)
        val live = env.makeUnloaded()
        live.mixServed("own", 2)
        live.mixEnded(ended())
        val done = BlendDone("sc:1", "ym:2", BlendKind.BASS, stat)
        live.blendDone(done)
        live.blendRated(done, 1) // и оценка — до чтения: номер записи узнаётся при применении очереди
        assertNull(live.snapshot, "файл не прочитан — накопителя в памяти ещё нет")
        assertFalse(live.isLoaded)
        live.saveNow()
        assertTrue("\"served\":3" in env.file.readText(), "не прочитанное не перезаписывает файл")

        live.loadNow()
        val day = live.snapshot?.get("2026-12-12")
        assertEquals(ModeCount(served = 5, skipped = 1, finished = 0), day?.modes?.get("own"), "и с диска, и из очереди")
        assertEquals(1, day?.tracks?.size)
        assertEquals(listOf(true, false), day?.blend?.map { it.fallback }, "запись с диска — первая, перехода из очереди — следом")
        assertEquals(listOf(null, 1), day?.blend?.map { it.rating }, "оценка дописалась в свою запись, а не в чужую")
    }

    @Test
    fun wipeBeforeTheFileIsReadDropsQueueAndDiskContents() {
        val env = Env()
        env.make().apply {
            mixServed("own", 3)
            saveNow()
        }
        val live = env.makeUnloaded()
        live.mixServed("own")
        live.wipe()
        live.loadNow()
        assertEquals(emptyMap(), live.snapshot, "стёрли до чтения — ни очередь, ни файл не возвращаются")
        assertFalse(env.file.exists())
    }

    @Test
    fun loadPrunesOldDays() {
        val env = Env()
        env.nowMs = at(1)
        env.make().apply {
            mixServed("own")
            saveNow()
        }
        env.nowMs = at(13) // день ушёл за шесть суток
        val live = env.make()
        assertNull(live.snapshot?.get("2026-12-01"))
    }

    @Test
    fun flushBeforeTheFileIsReadReadsItFirst() = runTest {
        val env = Env()
        env.nowMs = at(12)
        env.make().apply {
            mixServed("own")
            saveNow()
        }
        env.nowMs = at(13)
        val live = env.makeUnloaded()
        live.flush()
        assertEquals(listOf("2026-12-12"), env.wire.bodies.map { it.day })
    }

    @Test
    fun savedFileHasNoTitlesAndNullsAreExplicit() {
        val env = Env()
        val live = env.make()
        live.mixEnded(ended())
        live.saveNow()
        val text = env.file.readText()
        assertTrue("\"bpm\":null" in text, text)
        assertFalse("sc:1" in text, "ref трека в файл не попадает")
    }

    @Test
    fun wipeErasesMemoryAndFile() {
        val env = Env()
        val live = env.make()
        live.mixServed("own")
        live.saveNow()
        live.wipe()
        assertEquals(emptyMap(), live.snapshot)
        assertFalse(env.file.exists())
    }

    @Test
    fun turningSettingOffWipesOnceOnTransition() {
        val env = Env()
        val live = env.make()
        live.checkEnabled() // включено: ничего не стираем
        live.mixServed("own")
        live.saveNow()
        assertNotNull(live.snapshot?.get("2026-12-13"))
        env.enabled = false
        live.checkEnabled()
        assertEquals(emptyMap(), live.snapshot, "выключили — стёрто сразу")
        assertFalse(env.file.exists())
        // повторные проверки при выключенной настройке не стирают заново
        env.file.parentFile!!.mkdirs()
        env.file.writeText("{}")
        live.checkEnabled()
        assertTrue(env.file.exists())
        // включили и снова выключили — опять стирается
        env.enabled = true
        live.checkEnabled()
        env.enabled = false
        live.checkEnabled()
        assertFalse(env.file.exists())
    }

    @Test
    fun settingChangeFromTheWatcherWipes() {
        val env = Env()
        val live = env.make()
        live.start() // слежение: первое значение — «включено», стирать нечего
        live.mixServed("own")
        live.saveNow()
        assertTrue(env.file.exists())
        env.enabled = false
        env.enabledChanges.value = false
        assertEquals(emptyMap(), live.snapshot, "синк или экран выключили настройку — накопленное стёрто")
        assertFalse(env.file.exists())
        live.stop()
    }

    @Test
    fun startWithSettingOffWipesWhatIsLeft() {
        val env = Env()
        env.make().apply {
            mixServed("own")
            saveNow()
        }
        env.enabled = false
        env.enabledChanges.value = false
        val live = env.make()
        live.start()
        assertFalse(env.file.exists(), "на запуске настройка выключена — лежащее стирается")
        live.stop()
    }

    @Test
    fun everyTransitionToReadySchedulesFirstSendInThirtySeconds() {
        val env = Env()
        val live = env.make()
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        live.start()
        val clock = env.scope.testScheduler
        env.readyChanges.value = true // вошли / включили настройку / вышли из офлайна
        clock.advanceTimeBy(29_000)
        clock.runCurrent()
        assertTrue(env.wire.bodies.isEmpty(), "раньше ~30 с не шлём")
        clock.advanceTimeBy(2_000)
        clock.runCurrent()
        assertEquals(listOf("2026-12-12"), env.wire.bodies.map { it.day })

        // ушли из «можно слать» до срока — отправка отменена; вернулись — снова через ~30 с
        env.nowMs = at(13)
        live.mixServed("own")
        env.nowMs = at(14)
        env.readyChanges.value = false
        env.readyChanges.value = true
        clock.advanceTimeBy(29_000)
        clock.runCurrent()
        env.readyChanges.value = false
        clock.advanceTimeBy(5_000)
        clock.runCurrent()
        assertEquals(1, env.wire.bodies.size, "перешли в «нельзя» — таймер снят")
        env.readyChanges.value = true
        clock.advanceTimeBy(31_000)
        clock.runCurrent()
        assertEquals(listOf("2026-12-12", "2026-12-13"), env.wire.bodies.map { it.day })
        live.stop()
    }

    @Test
    fun ratingIsAddedToMatchingBlendRecord() {
        val env = Env()
        val live = env.make()
        val done = BlendDone("sc:1", "ym:2", BlendKind.BASS, stat)
        live.blendDone(done)
        live.blendRated(BlendDone("sc:1", "ym:9", BlendKind.BASS), 1)
        assertNull(live.snapshot?.get("2026-12-13")?.blend?.first()?.rating, "чужой переход")
        live.blendRated(done, -1)
        assertEquals(-1, live.snapshot?.get("2026-12-13")?.blend?.first()?.rating)
        assertEquals(false, live.snapshot?.get("2026-12-13")?.blend?.first()?.fallback)
        live.blendFallback(stat)
        assertEquals(true, live.snapshot?.get("2026-12-13")?.blend?.last()?.fallback)
    }

    @Test
    fun flushSendsFinishedDaysAndKeepsToday() = runTest {
        val env = Env()
        val live = env.make()
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        live.mixServed("own")
        live.flush()
        assertEquals(listOf("2026-12-12"), env.wire.bodies.map { it.day })
        assertEquals("0.6.0", env.wire.bodies.first().appVersion)
        assertNull(live.snapshot?.get("2026-12-12"), "принят — стёрт")
        assertNotNull(live.snapshot?.get("2026-12-13"), "сегодняшний — копится дальше")
        live.flush()
        assertEquals(1, env.wire.bodies.size, "второй раз то же не шлём")
    }

    @Test
    fun offlineKeepsDaysAndSendsNothing() = runTest {
        val env = Env()
        val live = env.make()
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        env.offline = true
        live.flush()
        assertTrue(env.wire.bodies.isEmpty())
        assertNotNull(live.snapshot?.get("2026-12-12"))
        env.offline = false
        live.flush()
        assertEquals(1, env.wire.bodies.size)
    }

    @Test
    fun disabledOrSignedOutSendsNothing() = runTest {
        val env = Env()
        val live = env.make()
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        env.signedIn = false
        live.flush()
        env.signedIn = true
        env.enabled = false
        live.flush()
        assertTrue(env.wire.bodies.isEmpty())
    }

    @Test
    fun droppedStatusesEraseTheDay() = runTest {
        for (status in listOf(400, 413, 422)) {
            val env = Env()
            val live = env.make()
            env.nowMs = at(12)
            live.mixServed("own")
            env.nowMs = at(13)
            env.wire.failure = ApiError(status, "x", "x")
            live.flush()
            assertEquals(1, env.wire.bodies.size, "$status")
            assertNull(live.snapshot?.get("2026-12-12"), "$status: сводку выбросили")
        }
    }

    @Test
    fun retryableErrorsKeepTheDay() = runTest {
        val errors = listOf(
            ApiError(429, "too_many", "x"),
            ApiError(500, "http_500", "x"),
            ApiError.network("сбой сети"),
            ApiError.serverOff,
        )
        for (error in errors) {
            val env = Env()
            val live = env.make()
            env.nowMs = at(12)
            live.mixServed("own")
            env.nowMs = at(13)
            env.wire.failure = error
            live.flush()
            assertNotNull(live.snapshot?.get("2026-12-12"), "${error.status}: день остаётся на потом")
        }
    }

    @Test
    fun unauthorizedKeepsTheDay() = runTest {
        // выход из аккаунта делает сам `ApiClient` (стирает сессию, `onSessionEnded`) — здесь день просто остаётся
        val env = Env()
        val live = env.make()
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        env.wire.failure = ApiError(401, "unauthorized", "x")
        live.flush()
        assertNotNull(live.snapshot?.get("2026-12-12"))
        env.wire.failure = ApiError(403, ApiError.BANNED_CODE, "x")
        live.flush()
        assertNotNull(live.snapshot?.get("2026-12-12"), "бан — тоже остаётся")
    }

    @Test
    fun revokeAndReenableOrGoOfflineDuringFirstDayStopsSecondDelivery() = runTest {
        for (revoke in listOf(false, true)) {
            val env = Env()
            var attempts = 0
            lateinit var live: TelemetryLive
            live = TelemetryLive(file = env.file, scope = env.scope, enabled = { env.enabled },
                signedIn = { true }, offline = { env.offline }, version = "1", now = { env.nowMs }, zone = { utc },
                send = {
                    attempts++
                    if (revoke) {
                        env.enabled = false
                        live.wipe()
                        env.enabled = true
                        env.nowMs = at(11)
                        live.mixServed("own")
                        env.nowMs = at(13)
                    } else env.offline = true
                })
            live.loadNow()
            for (day in 11..12) {
                env.nowMs = at(day)
                live.mixServed("own")
            }
            env.nowMs = at(13)
            live.flush()
            assertEquals(1, attempts)
            assertNotNull(live.snapshot?.get(if (revoke) "2026-12-11" else "2026-12-12"))
            live.stop()
        }
    }

    @Test
    fun settingTurnedOffDuringSendLeavesStoreAndDiskAlone() = runTest {
        val env = Env()
        val live = TelemetryLive(
            file = env.file, scope = env.scope, enabled = { env.enabled }, signedIn = { env.signedIn }, offline = { false },
            version = "1", now = { env.nowMs }, zone = { utc },
            send = { env.enabled = false }, // настройку выключили, пока шёл запрос
        )
        env.nowMs = at(12)
        live.mixServed("own")
        env.nowMs = at(13)
        live.flush()
        assertNotNull(live.snapshot?.get("2026-12-12"), "итог отправки не применяется: копить уже нельзя")
        assertFalse(env.file.exists(), "и на диск ничего не пишется")
    }
}
