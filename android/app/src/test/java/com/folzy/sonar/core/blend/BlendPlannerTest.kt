package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.math.pow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Планировщик сведения (docs/BLEND.md §7, §14) — порт `ios/SonarTests/BlendPlannerTests.swift`
// ↔ `windows/src/player/blend/planner.test.ts`; менять во всех местах: детерминизм, выбранный вид без синка остаётся
// собой, срез не больше настройки, A доигрывает до конца файла, топ-8 без повторов.

class BlendPlannerTest {
    private val f = BlendFixtures

    private data class PlanId(val kind: BlendKind, val outMs: Double, val inMs: Double)

    private fun plan(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts = f.opts): List<TransitionPlan> =
        BlendPlanner.plan(a, b, opts)

    private fun <T : Any> unwrap(x: T?): T = assertNotNull(x)

    @Test
    fun onlyHighAttacksYieldToVoice() {
        val a = f.track("sc:a", bpm = 120.0)
        val values = a.bars.energy.map { 0.8 }
        val b = a.copy(ref = "ym:b", bars = a.bars.copy(highAttack = values, energy = values, onsets = values))
        val raw = f.planOf(BlendKind.SMOOTH).copy(bars = 8, inAtBar = 0, inMs = 0.0, outMs = 104000.0, sync = false)
        val voice = BlendVocalTiming(0.9, listOf(BlendVocalTiming.Span(113000.0, 116000.0, BlendVocalTiming.Role.MAIN)))
        val result = BlendPlanner.protectVoice(raw, a, b, f.opts.copy(vocalsA = voice))
        assertEquals(null, result.highTrimA)
        assertEquals(-4.5, result.highTrimB?.get(20))
        for (hz in listOf(22050.0, 24000.0)) {
            val dry = BlendMix.curvesFor(raw, hz)
            val wet = BlendMix.curvesFor(result, hz)
            val base = BlendMix.paramsAt(dry, 5.0).second
            val line = BlendMix.paramsAt(wet, 5.0).second
            assertEquals(base.high - 4.5, line.high, 1e-6)
            assertEquals(base.mid, line.mid)
            assertEquals(0.0, BlendMix.paramsAt(wet, 8.0).second.high)
        }
        assertEquals(null, BlendPlanner.protectVoice(raw, a, b, f.opts.copy(vocalsA = voice.copy(confidence = 0.5))).highTrimB)
    }

    @Test
    fun longTransitionWithoutReliableGrid() {
        val a = f.track("sc:a", bpm = 120.0, gridStable = false).copy(version = 2, localLufs = List(134) { -30.0 })
        val b = a.copy(ref = "ym:b", localLufs = List(134) { if (it == 8) -24.0 else -30.0 })
        val opts = f.opts.copy(timing = BlendTiming.Auto, cutSec = 0.0)
        val p = plan(a, b, opts).first { it.ambientTrim != null }
        assertFalse(p.sync)
        val raw = f.planOf(BlendKind.SMOOTH).copy(sync = false, bars = 8, tempoA = 120.0, tempoB = 120.0,
            inMs = 0.0, inAtBar = 0, outMs = 104000.0, endAMs = 120000.0, gainDb = 0.0)
        val mix = BlendMix.curvesFor(BlendPlanner.balanceAmbient(raw, a, b), 24000.0)
        val (x, y) = BlendMix.paramsAt(mix, 4.0)
        assertEquals(1.0, x.gain * x.gain + 10.0.pow(0.6) * y.gain * y.gain, 0.001)
        assertEquals(1.0, BlendMix.paramsAt(mix, 8.0).second.gain)
        assertEquals(raw, BlendPlanner.balanceAmbient(raw, a, b.copy(localLufs = null)))
    }

    @Test
    fun lastLineProtectsMidBandUntilEnd() {
        val a = f.track("sc:a", energy = 0.15).copy(version = 2)
        val b = f.track("ym:b", energy = 0.15).copy(version = 2)
        val voice = BlendVocalTiming(0.9, listOf(BlendVocalTiming.Span(a.endMs - 7200, a.endMs - 2500, BlendVocalTiming.Role.MAIN)))
        val opts = f.opts.copy(timing = BlendTiming.Auto, cutSec = 0.0, vocalsA = voice,
            vocalsB = BlendVocalTiming(0.9, listOf(BlendVocalTiming.Span(29000.0, 32000.0, BlendVocalTiming.Role.MAIN))))
        val v = plan(a, b, opts).first { it.phraseEndBar != null }
        val end = assertNotNull(v.phraseEndBar)
        val curves = BlendMix.curvesFor(v, 22050.0)
        val line = BlendMix.paramsAt(curves, end)
        assertEquals(0.0, line.first.mid)
        assertEquals(-18.0, line.second.mid)
        assertEquals(0.0, BlendMix.paramsAt(curves, end + 0.25).second.mid)
        assertFalse(plan(a, b, opts.copy(vocalsA = voice.copy(confidence = 0.3))).any { it.phraseEndBar != null })
    }

    @Test
    fun pauseComesOnlyFromRecording() {
        val a = f.track("sc:a", energy = 0.8).copy(version = 2)
        val b = f.track("ym:b", energy = 0.85).copy(version = 2, phrases = listOf(BlendPhrase(0, PhraseKind.DROP)))
        val opts = f.opts.copy(timing = BlendTiming.Auto, cutSec = 0.0)
        assertFalse(plan(a, b, opts).any { it.naturalBreak == true })
        val quiet = a.copy(bars = a.bars.copy(energy = a.bars.energy.toMutableList().also { it[63] = 0.02 }))
        val v = plan(quiet, b, opts).first { it.naturalBreak == true }
        val curves = BlendMix.curvesFor(v, 24000.0)
        assertFalse(DeckParam.ECHO_SEND in curves.a)
        assertFalse(DeckParam.FEEDBACK in curves.a)
        assertEquals(1.0, BlendMix.paramsAt(curves, v.bars - 0.5).first.gain)
    }

    @Test
    fun lengthBarsWholeBarsTwoToThirtyTwo() {
        assertEquals(8, BlendPlanner.lengthBars(15.0, 128.0))
        assertEquals(16, BlendPlanner.lengthBars(30.0, 128.0))
        assertEquals(2, BlendPlanner.lengthBars(1.0, 128.0))
        assertEquals(32, BlendPlanner.lengthBars(120.0, 128.0))
    }

    @Test
    fun shortNormLongDifferAtAnyTempo() {
        for (bpm in listOf(60.0, 70.0, 93.0, 128.0, 145.0, 174.0)) {
            val bars = listOf(6.0, 10.0, 16.0).map { BlendPlanner.lengthBars(it, bpm) }
            assertTrue(bars[0] < bars[1], "$bpm")
            assertTrue(bars[1] < bars[2], "$bpm")
        }
    }

    @Test
    fun lengthChangesEveryKind() {
        for (kind in BlendKind.entries) {
            val bars = listOf(6.0, 10.0, 16.0).map { BlendPlanner.shapeOf(kind, BlendPlanner.lengthBars(it, 145.0)).bars }
            assertTrue(bars[0] < bars[2], "$kind")
        }
    }

    @Test
    fun autoWithoutSyncFilterEchoSmooth() {
        assertEquals(
            listOf(BlendKind.BASS, BlendKind.FILTER, BlendKind.ECHO, BlendKind.SMOOTH, BlendKind.DROP),
            BlendPlanner.kindsFor(BlendType.AUTO, true),
        )
        assertEquals(
            listOf(BlendKind.FILTER, BlendKind.ECHO, BlendKind.SMOOTH),
            BlendPlanner.kindsFor(BlendType.AUTO, false),
        )
    }

    @Test
    fun manualKindAlwaysItself() {
        for (kind in BlendKind.entries) {
            val type = unwrap(BlendType.fromRaw(kind.raw))
            assertEquals(listOf(kind), BlendPlanner.kindsFor(type, false))
            assertEquals(listOf(kind), BlendPlanner.kindsFor(type, true))
        }
    }

    @Test
    fun deterministic() {
        val a = f.track("sc:a")
        val b = f.track("ym:b", key = 7)
        assertEquals(plan(a, b), plan(a, b))
    }

    @Test
    fun atMostEightUniqueBestFirst() {
        val plans = plan(f.track("sc:a"), f.track("ym:b"))
        assertTrue(plans.isNotEmpty())
        assertTrue(plans.size <= BlendPlanner.TOP_PLANS)
        assertEquals(plans.size, plans.map { PlanId(it.kind, it.outMs, it.inMs) }.toSet().size)
        for (i in 1 until plans.size) assertTrue(plans[i - 1].score >= plans[i].score)
        for (p in plans) {
            assertTrue(p.score >= 0)
            assertTrue(p.score <= 1)
        }
    }

    @Test
    fun sameTempoAndKeySyncsWithoutShift() {
        val best = unwrap(plan(f.track("sc:a"), f.track("ym:b")).firstOrNull())
        assertTrue(best.sync)
        assertEquals(0.0, best.shift, 0.0)
        assertEquals(1.0, best.parts[ScorePart.TEMPO] ?: -1.0, 0.0)
        assertEquals(1.0, best.beatRatio, 0.0)
    }

    @Test
    fun tempoOutOfToleranceKeepsChosenKindWithoutSync() {
        val a = f.track("sc:a", bpm = 145.0)
        val b = f.track("ym:b", bpm = 93.0)
        for (type in listOf(BlendType.BASS, BlendType.FILTER, BlendType.DROP, BlendType.ECHO)) {
            val manual = plan(a, b, f.opts { it.copy(type = type) })
            assertTrue(manual.isNotEmpty(), "$type")
            assertTrue(manual.all { it.kind == type.kind && !it.sync }, "$type")
        }
        val auto = plan(a, b)
        assertEquals(BlendKind.FILTER, unwrap(auto.firstOrNull()).kind)
        assertTrue(auto.all { !it.sync })
    }

    @Test
    fun bassSwapLooksForBDrop() {
        val base = f.track("ym:b")
        fun with(phrases: List<BlendPhrase>): BlendAnalysis = base.copy(phrases = phrases)
        val b = with(listOf(BlendPhrase(0, PhraseKind.BODY), BlendPhrase(8, PhraseKind.DROP)))
        val noDrop = with(listOf(BlendPhrase(0, PhraseKind.BODY)))
        val opts = f.opts { it.copy(type = BlendType.BASS, lengthSec = 15.0, cutSec = 20.0) }
        // 8 тактов, свап на 4-м: вход на 4-м такте B — басы меняются ровно на дропе (8-й)
        fun onDrop(t: BlendAnalysis): TransitionPlan? = plan(f.track("sc:a"), t, opts).firstOrNull { it.inMs == 4 * 1875.0 }
        val hit = unwrap(onDrop(b))
        assertTrue((hit.parts[ScorePart.PHRASES] ?: 0.0) > (onDrop(noDrop)?.parts?.get(ScorePart.PHRASES) ?: 0.0))
    }

    @Test
    fun aPlaysItsPartBeforeFileEnds() {
        // музыка до самого конца файла — такт «за концом музыки» вышел бы за файл
        val a = f.track("sc:a", tailMs = 0.0)
        for (type in BlendType.entries) {
            for (p in plan(a, f.track("ym:b"), f.opts { it.copy(type = type, cutSec = 20.0) })) {
                val silentMs = p.endAMs + (if (p.kind == BlendKind.ECHO) BlendPlanner.ECHO_DRY_FADE_BARS * 1875 else 0.0)
                assertTrue(silentMs <= a.durationMs - 300, "$type")
            }
        }
    }

    @Test
    fun widerCutCanLeaveBeforeOutro() {
        val a = f.track("sc:a", nBars = 64)
        val b = f.track("ym:b")
        val outro = 48.0 * 1875
        val narrow = plan(a, b, f.opts { it.copy(type = BlendType.FILTER, cutSec = 8.0) })
        val wide = plan(a, b, f.opts { it.copy(type = BlendType.FILTER, cutSec = 45.0) })
        assertFalse(narrow.any { it.endAMs == outro })
        assertTrue(wide.any { it.endAMs == outro })
    }

    @Test
    fun unstableGridNeverSyncs() {
        val plans = plan(f.track("sc:a"), f.track("ym:b", gridStable = false))
        assertTrue(plans.isNotEmpty())
        assertFalse(plans.any { it.sync })
        val filter = unwrap(
            plan(f.track("sc:a", gridStable = false), f.track("ym:b"), f.opts { it.copy(type = BlendType.FILTER) }).firstOrNull(),
        )
        assertEquals(BlendKind.FILTER, filter.kind)
        assertFalse(filter.sync)
    }

    @Test
    fun halfTempoBSyncsInDoubleGrid() {
        val best = unwrap(plan(f.track("sc:a", bpm = 128.0), f.track("ym:b", bpm = 64.0)).firstOrNull())
        assertEquals(0.5, best.beatRatio, 0.0)
        assertTrue(best.sync)
    }

    @Test
    fun cutNeverExceedsSetting() {
        for (cutSec in listOf(0.0, 4.0, 8.0, 20.0)) {
            val plans = plan(f.track("sc:a"), f.track("ym:b"), f.opts { it.copy(cutSec = cutSec) })
            assertTrue(plans.isNotEmpty())
            for (p in plans) {
                assertTrue(p.cutOutMs <= cutSec * 1000)
                assertTrue(p.cutInMs <= cutSec * 1000)
            }
        }
    }

    @Test
    fun echoBuildsTwoBarsThenBWithoutSync() {
        assertEquals(1, BlendPlanner.shapeOf(BlendKind.ECHO, 4).inAtBar)
        val plans = plan(f.track("sc:a"), f.track("ym:b"), f.opts { it.copy(type = BlendType.ECHO) })
        assertTrue(plans.isNotEmpty())
        for (p in plans) {
            assertEquals(BlendKind.ECHO, p.kind)
            assertEquals(2, p.inAtBar)
            assertFalse(p.sync)
            assertTrue(p.endAMs > p.outMs)
        }
    }

    @Test
    fun gainMatchesAWithinNineDb() {
        val six = unwrap(plan(f.track("sc:a", loudness = -8.0), f.track("ym:b", loudness = -14.0)).firstOrNull())
        assertEquals(6.0, six.gainDb, 0.0)
        val capped = unwrap(plan(f.track("sc:a", loudness = -4.0), f.track("ym:b", loudness = -30.0)).firstOrNull())
        assertEquals(9.0, capped.gainDb, 0.0)
        val silent = unwrap(plan(f.track("sc:a", loudness = -80.0), f.track("ym:b")).firstOrNull())
        assertEquals(0.0, silent.gainDb, 0.0)
    }

    @Test
    fun incompatibleKeyWithoutShiftLosesBassSwap() {
        val a = f.track("sc:a", key = 0)
        val b = f.track("ym:b", key = 1)
        val free = unwrap(plan(a, b, f.opts { it.copy(type = BlendType.BASS) }).firstOrNull())
        val locked = unwrap(plan(a, b, f.opts { it.copy(type = BlendType.BASS, keyShift = false) }).firstOrNull())
        assertEquals(-1.0, free.shift, 0.0)
        assertEquals(0.0, locked.shift, 0.0)
        assertTrue(locked.score < free.score)
    }

    @Test
    fun dislikeLowersKindScore() {
        val a = f.track("sc:a")
        val b = f.track("ym:b")
        val plain = unwrap(plan(a, b, f.opts { it.copy(type = BlendType.ECHO) }).firstOrNull())
        val disliked = unwrap(
            plan(a, b, f.opts { it.copy(type = BlendType.ECHO, ratings = mapOf(BlendKind.ECHO to -1.0)) }).firstOrNull(),
        )
        assertTrue(disliked.score < plain.score)
        assertEquals(0.0, disliked.parts[ScorePart.RATING] ?: -1.0, 0.0)
    }

    @Test
    fun brokenTempoOrRateGivesNothing() {
        assertEquals(emptyList(), plan(f.track("sc:a", bpm = 0.0), f.track("ym:b")))
        assertEquals(emptyList(), plan(f.track("sc:a"), f.track("ym:b"), f.opts { it.copy(rateB = 0.0) }))
    }
}
