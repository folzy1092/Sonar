package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.BlendPhrase
import com.folzy.sonar.core.blend.BlendPlanner
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendSection
import com.folzy.sonar.core.blend.BlendSectionRole
import com.folzy.sonar.core.blend.BlendTimeline
import com.folzy.sonar.core.blend.BlendTiming
import com.folzy.sonar.core.blend.BlendType
import com.folzy.sonar.core.blend.PhraseKind
import com.folzy.sonar.core.blend.SetCurve
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import org.junit.Test

internal fun timedSetAnalysis(ref: String, bpm: Double): BlendAnalysis {
    val a = BlendFixtures.track(ref, bpm, nBars = 90, tailMs = 0.0)
    return a.copy(
        version = 2, bars = a.bars.copy(mid = List(90) { 0.3 }, kicks = List(90) { 0x1111 }),
        phrases = listOf(PhraseKind.INTRO, PhraseKind.BODY, PhraseKind.BUILD, PhraseKind.DROP,
            PhraseKind.BODY, PhraseKind.OUTRO).mapIndexed { n, kind -> BlendPhrase(n * 16, kind) },
    )
}

class BlendSetTimeTest {
    private val settings = BlendSettings.defaults
    private fun row(i: Int, durationMs: Double = 180_000.0, rate: Double = 1.0, bpm: Double = 0.0): TimedTrack {
        val ref = "sc:$i"
        val analysis = if (bpm == 0.0) null else timedSetAnalysis(ref, bpm)
        return TimedTrack(ref, durationMs, analysis, rate)
    }

    private fun build(rows: List<TimedTrack>, minutes: Int = 20, options: BlendSettings = settings) =
        BlendSetTime.build(rows, SetCurve.WAVE, minutes, options, crossfadeSec = 6.0)

    @Test fun forecastsAnotherWholeSongEvenWhenItsOverrunExceedsTheRemainingMinute() {
        val result = build(listOf(row(1, 1_140_000.0), row(2, 166_000.0)))
        assertEquals(1_140_000.0, result.durationMs)
        assertEquals(60_000.0, result.remainingMs)
        assertEquals(1_300_000.0, result.nextMs)
    }

    @Test fun commonDurationOverlapAndTrimForAllThreeTargets() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/set-builder-time.fixture.json") }.first { it.isFile }
        val fixture = Json.parseToJsonElement(file.readText()).jsonObject
        val data = List(fixture.getValue("tracks").jsonPrimitive.int) { i ->
            row(i, fixture.getValue("trackMs").jsonPrimitive.double, fixture.getValue("rate").jsonPrimitive.double,
                fixture.getValue("bpm").jsonPrimitive.double)
        }
        for (case in fixture.getValue("cases").jsonArray) {
            fun value(key: String) = case.jsonObject.getValue(key).jsonPrimitive.double
            val result = build(data, value("minutes").toInt())
            assertEquals(value("count").toInt(), result.result.rows.size)
            assertEquals(value("durationMs"), result.durationMs)
            assertEquals(value("remainingMs"), result.remainingMs)
            assertEquals(value("dryMs"), result.dryMs)
            assertEquals(value("overlapMs"), result.overlapMs)
            assertEquals(value("skippedMs"), result.skippedMs)
            assertEquals(value("nextMs"), result.nextMs)
            assertEquals(0.0, result.tempoMs)
            assertEquals(0, result.fallbacks)
        }
    }

    @Test fun fallbackCountsPlaybackSpeedAndOnlyActualCrossfades() {
        for (minutes in listOf(20, 45, 90)) {
            val result = build(List(100) { row(it, rate = 1.25) }, minutes)
            val count = (minutes * 60_000 - 6_000) / 138_000
            assertEquals(count, result.result.rows.size)
            assertEquals(144_000.0 * count, result.dryMs)
            assertEquals(6_000.0 * (count - 1), result.overlapMs)
            assertEquals(result.dryMs - result.overlapMs, result.durationMs)
            assertEquals(minutes * 60_000 - result.durationMs, result.remainingMs)
            assertEquals(count - 1, result.fallbacks)
        }
        val short = build(listOf(row(1, 10_000.0), row(2, 12_000.0)))
        assertEquals(10_000.0 / 3, short.overlapMs, 1e-6)
        assertEquals(22_000.0 - 10_000.0 / 3, short.durationMs, 1e-6)
    }

    @Test fun forecastAndSavedPointsRespectThePauseKeptByServiceDecks() {
        val first = timedSetAnalysis("a", 120.0).copy(
            phrases = listOf(BlendPhrase(0, PhraseKind.INTRO), BlendPhrase(82, PhraseKind.BODY), BlendPhrase(89, PhraseKind.OUTRO)),
            sections = listOf(BlendSection(0, BlendSectionRole.INTRO, 0.8), BlendSection(82, BlendSectionRole.BREAK, 0.8),
                BlendSection(89, BlendSectionRole.OUTRO, 0.8)),
        )
        assertTrue(first.validFor("a"))
        val rows = listOf(TimedTrack("a", 180_000.0, first), TimedTrack("b", 180_000.0, timedSetAnalysis("b", 120.0)))
        val order = listOf(0, 1)
        val timed = BlendSetTime.build(rows, SetCurve.WAVE, 20, settings, 6.0, order)
        assertEquals(360_000.0, timed.durationMs)
        assertEquals(0.0, timed.overlapMs)
        assertEquals(SetTransition(0, 1, "crossfade", 180_000.0, 0.0, 0.0), BlendSetTime.points(rows, order, settings, 6.0) {}.single())
        val manual = settings.copy(timing = BlendTiming.CutLimit)
        assertTrue(BlendSetTime.points(rows, order, manual, 6.0) {}.single().outMs!! < 178_000)
        // Без анализа B контроллер не принял решения по паре, разрешён штатный кроссфейд.
        val missing = listOf(rows.first(), rows.last().copy(analysis = null))
        assertEquals(6_000.0, BlendSetTime.points(missing, order, settings, 6.0) {}.single().overlapMs)
    }

    @Test fun heldTempoAndIncomingPositionCountOnlyOnce() {
        val a = row(1, bpm = 120.0)
        val b = row(2, rate = 1.04, bpm = 120.0)
        val opts = BlendFixtures.opts.copy(lengthSec = settings.lengthSec, cutSec = settings.cutSec,
            tempoTolPct = settings.tempoTolPct, rateB = b.rate, timing = settings.timing, heldTempo = true)
        val p = BlendPlanner.plan(a.analysis!!, b.analysis!!, opts).first()
        assertTrue(p.sync)
        val end = BlendMix.curvesFor(p, 24_000.0).promoteBar
        val result = build(listOf(a, b))
        assertEquals(p.outMs + BlendTimeline.plannedWallMs(p, 0.0, end, true) +
            (b.durationMs - BlendTimeline.expectedB(p, b.analysis, end)) / b.rate, result.durationMs, 1e-5)
        assertEquals(0, result.fallbacks)
    }

    @Test fun echoEndsAtPromotionAndNotAtTheEndOfItsTail() {
        val result = build(listOf(row(1, bpm = 120.0), row(2, bpm = 120.0)), options = settings.copy(type = BlendType.ECHO))
        assertEquals(1_000.0, result.overlapMs)
        assertEquals(0.0, result.tempoMs, 1e-5)
    }

    @Test fun skipsOversizedAndUnknownRowsWithoutDuplicatingOrClipping() {
        val data = listOf(row(1, 1_000_000.0), row(1), row(2, 400_000.0), row(3, 206_000.0),
            row(4, 0.0), row(5, Double.NaN), row(6, rate = 0.0), row(7, rate = Double.NaN))
        val result = build(data)
        assertEquals(listOf("sc:1", "sc:3"), result.result.rows.map { it.ref })
        assertEquals(0.0, result.remainingMs)
        assertEquals(4, result.unknown)
        assertEquals(1_000_000.0, data.first().durationMs)
        val long = build(listOf(row(1, 1_900_000.0), row(2, 1_230_000.0)))
        assertTrue(long.result.rows.isEmpty())
        assertEquals(1_230_000.0, long.nextMs)
        assertEquals(1_200_000.0, long.remainingMs)
    }

    @Test fun fullAnalysisCanSupplyDurationButPreviewCannotReplaceFullLength() {
        val valid = row(1, 0.0, 2.0, 120.0)
        assertEquals(90_000.0, build(listOf(valid)).durationMs)
        val short = valid.analysis!!.copy(durationMs = 30_000.0, endMs = 30_000.0)
        val preview = build(listOf(row(1).copy(analysis = short), row(2)))
        assertEquals(354_000.0, preview.durationMs)
        assertEquals(0, preview.result.analyzed)
        assertEquals(1, preview.fallbacks)
        assertEquals(listOf(0, 20, 45, 90), BlendSetTime.lengths)
    }

    @Test fun secondCrossfadeWaitsForTheOutgoingDeckOfTheFirst() {
        // B длится 3 с на скорости 2×, первые 2 с звучат вместе с A.
        // Второй дек освободится только для оставшейся секунды B.
        val result = build(listOf(row(1, 30_000.0), row(2, 6_000.0, rate = 2.0), row(3, 30_000.0)))
        assertEquals(63_000.0, result.dryMs)
        assertEquals(3_000.0, result.overlapMs)
        assertEquals(60_000.0, result.durationMs)
    }

    @Test fun timedSetHonorsRequestedOccurrencesIncludingTheirRate() {
        val rows = List(13) { row(it, rate = if (it == 6) 2.0 else 1.0) }
        val order = listOf(6, 9, 0, 2, 3, 4, 7, 11)
        val result = BlendSetTime.build(rows, SetCurve.WAVE, 20, settings, 6.0, order = order)
        assertEquals(order.take(7), result.result.rows.map { it.slot })
        assertEquals(1_134_000.0, result.durationMs)
    }

    @Test fun repeatedRefStillUsesRealAnalysisForEachOccurrence() {
        val track = row(3, bpm = 120.0)
        val result = BlendSetTime.build(listOf(track, track), SetCurve.WAVE, 20, settings, 6.0, preserveOccurrences = true)
        assertEquals(listOf(0, 1), result.result.rows.map { it.slot })
        assertEquals(listOf("sc:3", "sc:3"), result.result.rows.map { it.ref })
        assertEquals(2, result.result.analyzed)
        assertEquals(0, result.fallbacks)
        assertEquals(0, result.unknown)
    }
}
