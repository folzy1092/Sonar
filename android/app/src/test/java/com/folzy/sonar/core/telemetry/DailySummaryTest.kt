package com.folzy.sonar.core.telemetry

import com.folzy.sonar.core.account.ApiError
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д) — порт `ios/SonarTests/DailySummaryTests.swift` ↔
// `telemetry.test.ts`, менять — во всех местах: исходы треков, лимиты 500 / 300 / 16, bpm неизвестен — null, тон Camelot,
// дни ≤ 6, тело запроса, выбор дней и вердикты отправки.

private typealias DS = DailySummary

/** Что «отправили»: ошибка — по списку дней. */
private class Outbox {
    val bodies = mutableListOf<SummaryBody>()
    var failOn: Set<String> = emptySet()

    suspend fun send(body: SummaryBody) {
        bodies.add(body)
        if (body.day in failOn) throw ApiError(500, "http_500", "x")
    }
}

class DailySummaryTest {
    private fun input(
        listened: Int,
        duration: Int = 200_000,
        skipped: Boolean = true,
        mode: String = "own",
        ref: String = "sc:1",
        bpm: Double? = null,
        key: Int? = null,
        genre: String? = null,
    ) = DailySummary.TrackInput(mode, ref, listened, duration, skipped, bpm, key, genre)

    private val stat = TransitionStat(kind = "bass", lenSec = 8.0, beatmatch = true, bpmA = 120.0, bpmB = 124.0, keyA = 21, keyB = 3, shift = 1.0)

    private val day = "2026-12-12"

    private fun served(store: TelemetryStore, d: String, mode: String = "own", n: Int = 1) = DS.recordServed(store, d, mode, n)

    // --- исход трека

    @Test
    fun outcomeFinishFromNinetyPercent() {
        assertEquals(TelemetryOutcome.Finish, DS.outcomeOf(180_000, 200_000, skipped = true))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(179_999, 200_000, skipped = true))
    }

    @Test
    fun outcomeSkipUnderThirtySecondsPartialAfter() {
        assertEquals(TelemetryOutcome.Skip, DS.outcomeOf(29_999, 200_000, skipped = true))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(30_000, 200_000, skipped = true))
        assertEquals(TelemetryOutcome.Skip, DS.outcomeOf(-5, 200_000, skipped = true))
    }

    @Test
    fun outcomeSelfChangeCountsFromEightyPercent() {
        // сведение и кроссфейд режут конец: трек сменился сам — дослушан с 80 %
        assertEquals(TelemetryOutcome.Finish, DS.outcomeOf(160_000, 200_000, skipped = false))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(159_999, 200_000, skipped = false))
        // а вручную пропущенный с 80 % — не дослушан
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(160_000, 200_000, skipped = true))
    }

    @Test
    fun outcomeWithoutDurationFinishesFromOneHundredFiftySeconds() {
        assertEquals(TelemetryOutcome.Finish, DS.outcomeOf(150_000, 0, skipped = true))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(149_999, 0, skipped = true))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(10_000, -1, skipped = false))
        assertEquals(TelemetryOutcome.Partial, DS.outcomeOf(10_000, 200_000, skipped = false))
    }

    // --- значения под контракт

    @Test
    fun bpmUnknownIsNullNotZero() {
        assertNull(DS.bpmOrNull(null))
        assertNull(DS.bpmOrNull(0.0))
        assertNull(DS.bpmOrNull(-3.0))
        assertNull(DS.bpmOrNull(0.04), "после округления до 0,1 — 0: неизвестно")
        assertNull(DS.bpmOrNull(401.0))
        assertNull(DS.bpmOrNull(400.06), "округлилось до 400,1 — выше предела")
        assertEquals(400.0, DS.bpmOrNull(400.04), "округление до 0,1 раньше проверки предела")
        assertNull(DS.bpmOrNull(Double.NaN))
        assertEquals(120.5, DS.bpmOrNull(120.46))
        assertEquals(400.0, DS.bpmOrNull(400.0))
    }

    @Test
    fun keyIsCamelot() {
        assertEquals("8A", DS.keyName(21)) // ля минор
        assertEquals("8B", DS.keyName(0)) // до мажор
        assertNull(DS.keyName(null))
        assertNull(DS.keyName(24))
        assertNull(DS.keyName(-1))
        for (k in 0..23) assertNotNull(DS.validKey(DS.keyName(k)), "$k")
        assertNull(DS.validKey("13A"))
        assertNull(DS.validKey("0A"))
        assertNull(DS.validKey("08A"))
        assertNull(DS.validKey("8C"))
        assertNull(DS.validKey("—"))
        assertNull(DS.validKey(null))
    }

    @Test
    fun genreAndIds() {
        assertEquals("hip-hop", DS.genreOrNull("  Hip-Hop "))
        assertNull(DS.genreOrNull("   "))
        assertNull(DS.genreOrNull(null))
        assertEquals(32, DS.genreOrNull("a".repeat(50))?.length)
        assertEquals("own_mood_", DS.cleanId("Own Mood!"))
        assertEquals("other", DS.cleanId(""))
        assertEquals(32, DS.cleanId("x".repeat(40)).length)
        assertTrue(DS.isId("seed"))
        assertFalse(DS.isId("Seed"))
        assertFalse(DS.isId(""))
    }

    @Test
    fun sourceByRefPrefix() {
        assertEquals(TelemetrySource.Sc, DS.sourceOf("sc:123"))
        assertEquals(TelemetrySource.Ym, DS.sourceOf("ym:1:2"))
        assertEquals(TelemetrySource.Yt, DS.sourceOf("yt:abc"))
        assertEquals(TelemetrySource.Sp, DS.sourceOf("sp:abc"))
        assertEquals(TelemetrySource.Local, DS.sourceOf("local:x"))
        assertEquals(TelemetrySource.Other, DS.sourceOf("vk:1"))
        assertEquals(TelemetrySource.Other, DS.sourceOf("pl_xyz"))
        assertEquals(TelemetrySource.Other, DS.sourceOf(null))
    }

    @Test
    fun versionKeepsOnlyAllowedCharacters() {
        assertEquals("0.6.387", DS.cleanVersion("0.6.387"))
        assertEquals("0.6__7_", DS.cleanVersion("0.6 (7)"))
        assertEquals("0", DS.cleanVersion(""))
        assertEquals(32, DS.cleanVersion("1".repeat(40)).length)
    }

    // --- накопитель

    @Test
    fun servedAndTrackCountersByMode() {
        var store: TelemetryStore = emptyMap()
        store = served(store, day, n = 3)
        store = served(store, day, n = -1)
        store = served(store, day, n = -9)
        assertEquals(0, store[day]?.modes?.get("own")?.served, "ниже нуля не уходит")
        store = served(store, day, n = 2)
        store = DS.recordTrackEnd(store, day, input(10_000)).store
        store = DS.recordTrackEnd(store, day, input(190_000)).store
        store = DS.recordTrackEnd(store, day, input(60_000)).store
        val d = store[day]
        assertEquals(ModeCount(served = 2, skipped = 1, finished = 1), d?.modes?.get("own"))
        assertEquals(listOf(TelemetryOutcome.Skip, TelemetryOutcome.Finish, TelemetryOutcome.Partial), d?.tracks?.map { it.outcome })
    }

    @Test
    fun trackEntryHasNoTitlesAndUnknownIsNull() {
        val store = DS.recordTrackEnd(emptyMap(), day, input(10_000, ref = "ym:1:2", bpm = 0.0, key = null, genre = null)).store
        val entry = store.getValue(day).tracks.first()
        assertNull(entry.bpm)
        assertNull(entry.key)
        assertEquals(TelemetrySource.Ym, entry.source)
        val json = TelemetryJson.encodeToString(TrackEntry.serializer(), entry)
        assertTrue("\"bpm\":null" in json, json)
        assertTrue("\"key\":null" in json, json)
        assertTrue("\"genre\":null" in json, json)
        assertFalse("ym:1:2" in json, "ref трека в сводку не попадает")
    }

    @Test
    fun trackLimitKeepsCountersButStopsEntries() {
        var store: TelemetryStore = emptyMap()
        repeat(DS.MAX_TRACKS + 20) { store = DS.recordTrackEnd(store, day, input(10_000)).store }
        assertEquals(500, store[day]?.tracks?.size)
        assertEquals(520, store[day]?.modes?.get("own")?.skipped)
    }

    @Test
    fun modeLimitIsSixteen() {
        var store: TelemetryStore = emptyMap()
        for (i in 0 until 20) store = served(store, day, mode = "m$i")
        assertEquals(16, store[day]?.modes?.size)
        // сверх 16 новый режим и трек не пишутся
        val over = DS.recordTrackEnd(store, day, input(10_000, mode = "m19"))
        assertNull(over.entry)
        assertEquals(0, over.store[day]?.tracks?.size)
        // а существующий — пишется
        assertNotNull(DS.recordTrackEnd(over.store, day, input(10_000, mode = "m3")).entry)
    }

    @Test
    fun blendEntryAndLimits() {
        var store: TelemetryStore = emptyMap()
        val first = DS.recordBlend(store, day, stat, fallback = false)
        store = first.store
        assertEquals(0, first.entry)
        assertEquals(
            BlendEntry(kind = "bass", lenS = 8.0, beatmatch = true, bpmA = 120.0, bpmB = 124.0, keyA = "8A", keyB = "5B", pitchShift = 1.0, rating = null, fallback = false),
            store.getValue(day).blend.first(),
        )
        repeat(400) { store = DS.recordBlend(store, day, stat, fallback = false).store }
        assertEquals(300, store[day]?.blend?.size)
        assertNull(DS.recordBlend(store, day, stat, fallback = false).entry)
    }

    @Test
    fun blendClampsAndFallback() {
        val wild = TransitionStat(kind = "Weird Kind", lenSec = 500.0, beatmatch = false, bpmA = 0.0, bpmB = null, keyA = 99, keyB = null, shift = -30.0)
        val e = DS.blendEntry(wild, fallback = true)
        assertEquals("weird_kind", e.kind)
        assertEquals(120.0, e.lenS)
        assertEquals(-12.0, e.pitchShift)
        assertNull(e.bpmA)
        assertNull(e.keyA)
        assertTrue(e.fallback)
        assertEquals("none", DS.blendEntry(TransitionStat.none, fallback = true).kind)
        val nan = TransitionStat(kind = "x", lenSec = Double.NaN, beatmatch = false, bpmA = null, bpmB = null, keyA = null, keyB = null, shift = Double.POSITIVE_INFINITY)
        assertEquals(0.0, DS.blendEntry(nan, fallback = false).lenS)
        assertEquals(0.0, DS.blendEntry(nan, fallback = false).pitchShift)
    }

    @Test
    fun ratingFillsRecordOnce() {
        val recorded = DS.recordBlend(emptyMap(), day, stat, fallback = false)
        val i = recorded.entry ?: -1
        val rated = DS.rateBlend(recorded.store, day, i, -1)
        assertEquals(-1, rated?.get(day)?.blend?.get(0)?.rating)
        assertNull(DS.rateBlend(recorded.store, day, 5, 1), "записи нет")
        assertNull(DS.rateBlend(recorded.store, "2026-12-11", 0, 1), "дня нет")
        assertNull(DS.rateBlend(recorded.store, day, 0, 3), "оценка только ±1")
    }

    // --- дни

    @Test
    fun ageDaysAndDayKey() {
        assertEquals(1, DS.ageDays("2026-12-12", "2026-12-13"))
        assertEquals(0, DS.ageDays("2026-12-13", "2026-12-13"))
        assertEquals(2, DS.ageDays("2026-11-30", "2026-12-02"))
        assertEquals(1, DS.ageDays("2025-12-31", "2026-01-01"))
        assertNull(DS.ageDays("2026-12-1", "2026-12-13"))
        assertNull(DS.ageDays("2026-13-01", "2026-12-13"))
        assertNull(DS.ageDays("мусор", "2026-12-13"))
        val noon = java.time.ZonedDateTime.of(2026, 3, 5, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals("2026-03-05", DS.dayKey(noon, ZoneId.of("UTC")))
        // локальные сутки, а не UTC: в 23:30 UTC в Токио уже следующая дата
        val late = java.time.ZonedDateTime.of(2026, 3, 5, 23, 30, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals("2026-03-06", DS.dayKey(late, ZoneId.of("Asia/Tokyo")))
    }

    @Test
    fun daysToSendAreFinishedNonEmptyAndNotOlderThanSix() {
        var store: TelemetryStore = emptyMap()
        for (d in listOf("2026-12-13", "2026-12-12", "2026-12-07", "2026-12-06", "2026-12-05", "2026-12-10")) store = served(store, d)
        store = served(store, "2026-12-11", n = 0) // пустая сводка
        assertEquals(listOf("2026-12-07", "2026-12-10", "2026-12-12"), DS.daysToSend(store, "2026-12-13"))
    }

    @Test
    fun pruneDropsOldAndBroken() {
        val store = mapOf("2026-12-13" to DaySummary(), "2026-12-07" to DaySummary(), "2026-12-06" to DaySummary(), "x" to DaySummary())
        assertEquals(setOf("2026-12-13", "2026-12-07"), DS.pruneStore(store, "2026-12-13").keys)
    }

    // --- тело запроса

    @Test
    fun bodyFollowsContract() {
        var store: TelemetryStore = emptyMap()
        store = served(store, day, n = 2)
        store = DS.recordTrackEnd(store, day, input(10_000, ref = "sc:9", bpm = 128.0, key = 21, genre = "House")).store
        store = DS.recordBlend(store, day, stat, fallback = false).store
        val body = assertNotNull(DS.buildBody(day, store.getValue(day), "0.6.0"))
        val json = body.toJson()
        assertEquals(1, json.getValue("v").jsonPrimitive.int)
        assertEquals("android", json.getValue("platform").jsonPrimitive.content)
        assertEquals("0.6.0", json.getValue("app_version").jsonPrimitive.content)
        assertEquals(day, json.getValue("day").jsonPrimitive.content)
        val mix = json.getValue("mix").jsonObject
        val own = mix.getValue("modes").jsonObject.getValue("own").jsonObject
        assertEquals(JsonObject(mapOf("served" to JsonPrimitive(2), "skipped" to JsonPrimitive(1), "finished" to JsonPrimitive(0))), own)
        val track = mix.getValue("tracks").jsonArray.first().jsonObject
        assertEquals(setOf("mode", "outcome", "bpm", "key", "genre", "source"), track.keys)
        assertEquals("house", track.getValue("genre").jsonPrimitive.content)
        assertEquals("8A", track.getValue("key").jsonPrimitive.content)
        assertEquals("skip", track.getValue("outcome").jsonPrimitive.content)
        assertEquals("sc", track.getValue("source").jsonPrimitive.content)
        val blend = json.getValue("blend").jsonArray.first().jsonObject
        assertEquals(setOf("kind", "len_s", "beatmatch", "bpm_a", "bpm_b", "key_a", "key_b", "pitch_shift", "rating", "fallback"), blend.keys)
        assertEquals(JsonNull, blend.getValue("rating"), "не ответили — явный null")
        assertEquals(6, json.size)
    }

    @Test
    fun bodyOmitsEmptyPartsAndEmptyDay() {
        val store = DS.recordBlend(emptyMap(), day, stat, fallback = true).store
        val onlyBlend = assertNotNull(DS.buildBody(day, store.getValue(day), "1"))
        assertNull(onlyBlend.mix)
        assertEquals(1, onlyBlend.blend?.size)
        val json = onlyBlend.toJson()
        assertFalse("mix" in json, "ключа mix нет")
        assertNull(DS.buildBody(day, DaySummary(), "1"))
        assertNull(DS.buildBody("2026-12-1", store.getValue(day), "1"))
    }

    // --- разбор сохранённого

    @Test
    fun storeRoundTripAndGarbage() {
        var store: TelemetryStore = emptyMap()
        store = served(store, day)
        store = DS.recordTrackEnd(store, day, input(10_000, bpm = 100.0, key = 3)).store
        store = DS.recordBlend(store, day, stat, fallback = false).store
        assertEquals(store, DS.parseStore(DS.encodeStore(store)))
        assertEquals(emptyMap(), DS.parseStore(null))
        assertEquals(emptyMap(), DS.parseStore(""))
        assertEquals(emptyMap(), DS.parseStore("не json"))
        assertEquals(emptyMap(), DS.parseStore("[1,2]"))
    }

    @Test
    fun parseDropsBadDaysAndBadEntries() {
        val raw = """
        {"2026-12-12": {"modes": {"own": {"served": 2, "skipped": -4, "finished": 1}, "Bad Mode": {"served": 1, "skipped": 0, "finished": 0}},
                        "tracks": [{"mode": "own", "outcome": "finish", "bpm": 0, "key": "13A", "genre": "  ", "source": "zzz"},
                                   {"mode": "own", "outcome": "wat"}, {"mode": "BAD", "outcome": "skip"}, 5],
                        "blend": [{"kind": "echo", "len_s": 999, "pitch_shift": 50, "rating": 7, "key_a": "8A"}, {"len_s": 3}]},
         "вчера": {"modes": {}}, "2026-12-11": "мусор"}
        """
        val store = DS.parseStore(raw)
        assertEquals(setOf("2026-12-12", "2026-12-11"), store.keys)
        assertEquals(DaySummary(), store["2026-12-11"])
        val d = store.getValue("2026-12-12")
        assertEquals(mapOf("own" to ModeCount(served = 2, skipped = 0, finished = 1)), d.modes)
        assertEquals(listOf(TrackEntry("own", TelemetryOutcome.Finish, null, null, null, TelemetrySource.Other)), d.tracks)
        assertEquals(1, d.blend.size)
        assertEquals(120.0, d.blend.first().lenS)
        assertEquals(12.0, d.blend.first().pitchShift)
        assertNull(d.blend.first().rating)
        assertEquals("8A", d.blend.first().keyA)
    }

    @Test
    fun parseFloorsFractionalCounters() {
        val raw = """{"2026-12-12": {"modes": {"own": {"served": 2.9, "skipped": 1.5, "finished": -0.5}, "m2": {"served": "x"}, "m3": 5}}}"""
        val modes = DS.parseStore(raw).getValue("2026-12-12").modes
        assertEquals(ModeCount(served = 2, skipped = 1, finished = 0), modes["own"])
        assertEquals(ModeCount(), modes["m2"], "не число — 0")
        assertNull(modes["m3"], "не объект — режим выброшен")
    }

    @Test
    fun parseCapsCounts() {
        val big = DaySummary(
            modes = (0 until 20).associate { "m$it" to ModeCount(served = 1) },
            tracks = List(600) { TrackEntry("own", TelemetryOutcome.Skip) },
            blend = List(400) { BlendEntry(kind = "bass", lenS = 1.0) },
        )
        val d = DS.parseStore(DS.encodeStore(mapOf(day to big))).getValue(day)
        assertEquals(16, d.modes.size)
        assertEquals(500, d.tracks.size)
        assertEquals(300, d.blend.size)
    }

    // --- отправка

    @Test
    fun flushSendsOldestFirstAndErasesAcceptedDays() = runTest {
        var store: TelemetryStore = emptyMap()
        for (d in listOf("2026-12-12", "2026-12-10", "2026-12-13")) store = served(store, d)
        val out = Outbox()
        val result = DS.flush(store, "2026-12-13", "0.6.0") { out.send(it) }
        assertEquals(listOf("2026-12-10", "2026-12-12"), out.bodies.map { it.day })
        assertEquals(DailySummary.FlushResult(erase = listOf("2026-12-10", "2026-12-12"), sent = 2, stopped = false), result)
    }

    @Test
    fun flushStopsOnFirstErrorAndKeepsRest() = runTest {
        var store: TelemetryStore = emptyMap()
        for (d in listOf("2026-12-10", "2026-12-11", "2026-12-12")) store = served(store, d)
        val out = Outbox()
        out.failOn = setOf("2026-12-11")
        val result = DS.flush(store, "2026-12-13", "0.6.0") { out.send(it) }
        assertEquals(listOf("2026-12-10", "2026-12-11"), out.bodies.map { it.day }, "на ошибке — стоп, третий день не пробуем")
        assertEquals(DailySummary.FlushResult(erase = listOf("2026-12-10"), sent = 1, stopped = true), result)
    }

    @Test
    fun flushErasesOldAndEmptyPastDaysWithoutSending() = runTest {
        var store: TelemetryStore = emptyMap()
        store = served(store, "2026-12-01") // старше недели
        store = served(store, "2026-12-11", n = 0) // пустой прошедший
        store = served(store, "2026-12-13", n = 0) // пустой сегодняшний — не трогаем
        store = store + ("мусор" to DaySummary())
        val out = Outbox()
        val result = DS.flush(store, "2026-12-13", "1") { out.send(it) }
        assertTrue(out.bodies.isEmpty())
        assertEquals(listOf("2026-12-01", "2026-12-11", "мусор"), result.erase)
        assertFalse(result.stopped)
    }

    @Test
    fun droppedStatuses() {
        for (status in listOf(400, 413, 422)) assertTrue(DS.isDropped(status), "$status")
        for (status in listOf(200, 401, 403, 429, 500, 503, 0)) assertFalse(DS.isDropped(status), "$status")
    }
}
