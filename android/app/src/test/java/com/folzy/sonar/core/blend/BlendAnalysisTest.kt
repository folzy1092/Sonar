package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Анализ сведения на синтетике (docs/BLEND.md §14) — порт `ios/SonarTests/BlendAnalysisTests.swift`
// ↔ `windows/src/player/blend/analysis.test.ts`: щелчки, аккорды синусами, шум. Файлов нет — сигнал собирается здесь
// же, шум с фиксированным зерном (тот же mulberry32, что на ПК и iPhone), поэтому тесты не плавают. Менять во всех местах.

/** mulberry32 — тот же генератор, что `rng` в тестах ПК. */
private class Mulberry32(seed: UInt) {
    private var a: UInt = seed

    fun next(): Double {
        a += 0x6D2B79F5u
        var t = a
        t = (t xor (t shr 15)) * (t or 1u)
        t = t xor (t + ((t xor (t shr 7)) * (t or 61u)))
        return (t xor (t shr 14)).toDouble() / 4_294_967_296.0
    }
}

private typealias Gain = (k: Int, ms: Double) -> Pair<Double, Double>

private object Synth {
    val sr = BlendAnalyzer.SAMPLE_RATE.toDouble()

    fun addNoise(x: FloatArray, amp: Double, seed: UInt = 1u) {
        val r = Mulberry32(seed)
        for (i in x.indices) x[i] = (x[i].toDouble() + amp * (r.next() * 2 - 1)).toFloat()
    }

    /** Удар: «бочка» 55 Гц с затуханием + короткий щелчок шума сверху. */
    fun hit(x: FloatArray, atMs: Double, low: Double, click: Double, r: Mulberry32) {
        val start = BlendMath.jsRoundInt((atMs / 1000) * sr)
        val len = BlendMath.jsRoundInt(0.15 * sr)
        var i = 0
        while (i < len && start + i < x.size) {
            if (start + i >= 0) {
                val t = i.toDouble() / sr
                var v = x[start + i].toDouble() + low * sin(2 * PI * 55 * t) * exp(-t / 0.05)
                x[start + i] = v.toFloat()
                if (t < 0.03) {
                    v = x[start + i].toDouble() + click * (r.next() * 2 - 1) * exp(-t / 0.008)
                    x[start + i] = v.toFloat()
                }
            }
            i += 1
        }
    }

    fun clicks(
        seconds: Double,
        bpm: (Double) -> Double,
        offsetMs: Double = 100.0,
        gain: Gain? = null,
        mute: ((Double) -> Boolean)? = null,
        noise: Double = 0.01,
    ): FloatArray {
        val x = FloatArray(BlendMath.jsRoundInt(seconds * sr))
        val r = Mulberry32(7u)
        var ms = offsetMs
        var k = 0
        while (ms < seconds * 1000) {
            val g = gain?.invoke(k, ms) ?: (0.6 to 0.4)
            if (mute?.invoke(ms) != true) hit(x, ms, g.first, g.second, r)
            ms += 60000 / bpm(ms / 1000)
            k += 1
        }
        addNoise(x, noise)
        return x
    }

    fun clicks(
        seconds: Double,
        bpm: Double,
        offsetMs: Double = 100.0,
        gain: Gain? = null,
        mute: ((Double) -> Boolean)? = null,
        noise: Double = 0.01,
    ): FloatArray = clicks(seconds, { bpm }, offsetMs, gain, mute, noise)

    fun tones(chords: List<List<Int>>, secondsEach: Double, repeat: Int): FloatArray {
        val n = BlendMath.jsRoundInt(secondsEach * sr)
        val x = FloatArray(n * chords.size * repeat)
        for (r in 0 until repeat) {
            for ((c, midi) in chords.withIndex()) {
                val base = (r * chords.size + c) * n
                for (m in midi) {
                    val hz = 440 * 2.0.pow((m - 69).toDouble() / 12)
                    for (i in 0 until n) {
                        val env = minOf(1.0, i.toDouble() / 200, (n - i).toDouble() / 200)
                        val v = 0.15 * sin((2 * PI * hz * i.toDouble()) / sr) * env
                        x[base + i] = (x[base + i].toDouble() + v).toFloat()
                    }
                }
            }
        }
        return x
    }

    fun sine(seconds: Double, hz: Double, dbfs: Double): FloatArray {
        val amp = 10.0.pow(dbfs / 20)
        return FloatArray(BlendMath.jsRoundInt(seconds * sr)) { (amp * sin((2 * PI * hz * it.toDouble()) / sr)).toFloat() }
    }
}

class BlendAnalysisTest {
    // Темп

    @Test
    fun clicksTempoWithNoiseIsExactAndNotDoubled() {
        for (bpm in listOf(128.0, 90.0, 174.0)) {
            val a = BlendAnalyzer.analyze(Synth.clicks(40.0, bpm), "sc:t")
            assertTrue(abs(a.bpm - bpm) <= 0.5, "темп $bpm → ${a.bpm}")
            assertTrue(a.bpmConf > 0)
        }
    }

    @Test
    fun pauseInTheMiddleKeepsTempo() {
        val x = Synth.clicks(40.0, 128.0, mute = { it > 15000 && it < 25000 })
        assertTrue(abs(BlendAnalyzer.analyze(x, "sc:t").bpm - 128) <= 0.5)
    }

    // Сетка

    @Test
    fun gridOffsetFindsFirstBeat() {
        val a = BlendAnalyzer.analyze(Synth.clicks(30.0, 128.0, offsetMs = 137.0), "sc:t")
        assertTrue(abs(a.firstBeatMs - 137) <= 10, "firstBeatMs ${a.firstBeatMs}")
        assertTrue(a.gridStable)
    }

    @Test
    fun steadyTempoIsStableAndRampIsNot() {
        assertTrue(BlendAnalyzer.analyze(Synth.clicks(60.0, 120.0), "sc:t").gridStable)
        val ramp = Synth.clicks(60.0, { 120 + (6 * it) / 60 })
        assertFalse(BlendAnalyzer.analyze(ramp, "sc:t").gridStable)
    }

    // Такт

    @Test
    fun lowAccentEveryFourthBeatGivesDownbeat() {
        for (d in 0 until 4) {
            val gain: Gain = { k, _ -> if (k % 4 == d) 0.9 to 0.4 else 0.25 to 0.4 }
            val a = BlendAnalyzer.analyze(Synth.clicks(40.0, 124.0, gain = gain), "sc:t")
            assertEquals(d, a.downbeat, "акцент с $d-й доли")
        }
    }

    // Фразы

    @Test
    fun quietLoudQuietPhrases() {
        val barMs = (4 * 60000) / 120.0
        val gain: Gain = { k, ms ->
            val loud = ms >= 8 * barMs && ms < 16 * barMs
            val accent = if (k % 4 == 0) 1.5 else 1.0
            if (loud) (0.8 * accent) to 0.6 else (0.12 * accent) to 0.08
        }
        val x = Synth.clicks(24 * (barMs / 1000) + 0.5, 120.0, offsetMs = 0.0, gain = gain, noise = 0.002)
        val a = BlendAnalyzer.analyze(x, "sc:t")
        assertEquals(0, a.downbeat)
        assertEquals(
            listOf(
                BlendPhrase(0, PhraseKind.INTRO),
                BlendPhrase(8, PhraseKind.DROP),
                BlendPhrase(16, PhraseKind.OUTRO),
            ),
            a.phrases,
        )
        assertEquals(24, a.bars.energy.size)
        assertEquals(1.0, a.bars.energy.max())
    }

    // Тональность

    @Test
    fun cMajorChords() {
        val x = Synth.tones(listOf(listOf(60, 64, 67), listOf(65, 69, 72), listOf(67, 71, 74), listOf(60, 64, 67)), 2.0, 3)
        assertEquals(0, BlendAnalyzer.analyze(x, "sc:t").key)
    }

    @Test
    fun aMinorChords() {
        val x = Synth.tones(listOf(listOf(69, 72, 76), listOf(62, 65, 69), listOf(64, 68, 71), listOf(69, 72, 76)), 2.0, 3)
        assertEquals(21, BlendAnalyzer.analyze(x, "sc:t").key)
    }

    @Test
    fun noiseHasNoKey() {
        val x = FloatArray(20 * BlendAnalyzer.SAMPLE_RATE)
        Synth.addNoise(x, 0.3, 3u)
        val a = BlendAnalyzer.analyze(x, "sc:t")
        assertTrue(a.keyConf < 0.15)
        assertNull(a.key)
    }

    // Громкость

    @Test
    fun loudnessDifferenceOfTenDb() {
        val diff = BlendLoudness.loudness(Synth.sine(10.0, 1000.0, -10.0)) -
            BlendLoudness.loudness(Synth.sine(10.0, 1000.0, -20.0))
        assertTrue(abs(diff - 10) <= 0.5, "разница $diff")
    }

    // Края и результат

    @Test
    fun silenceAtEdgesIsCut() {
        val sr = BlendAnalyzer.SAMPLE_RATE
        val x = FloatArray(30 * sr)
        val clicks = Synth.clicks(20.0, 128.0, noise = 0.0)
        clicks.copyInto(x, 5 * sr)
        val a = BlendAnalyzer.analyze(x, "sc:t")
        assertTrue(a.startMs > 4900, "startMs ${a.startMs}")
        assertTrue(a.startMs < 5200, "startMs ${a.startMs}")
        assertTrue(a.endMs > 24800, "endMs ${a.endMs}")
        assertTrue(a.endMs < 25500, "endMs ${a.endMs}")
        assertTrue(a.firstBeatMs > 5000, "firstBeatMs ${a.firstBeatMs}")
    }

    @Test
    fun fullSilenceDoesNotCrash() {
        val a = BlendAnalyzer.analyze(FloatArray(5 * BlendAnalyzer.SAMPLE_RATE), "sc:t")
        assertNull(a.key)
        assertEquals(-70.0, a.loudness)
        assertTrue(a.phrases.size <= 1)
    }

    @Test
    fun resultShapeAndJsonRoundTrip() {
        val a = BlendAnalyzer.analyze(Synth.clicks(20.0, 128.0), "ym:42")
        assertEquals(BLEND_ANALYSIS_VERSION, a.version)
        assertEquals(20, a.localLufs?.size)
        assertEquals("ym:42", a.ref)
        assertEquals(20000.0, a.durationMs)
        assertEquals(60000 / a.bpm, a.beatMs, 0.05)
        for (v in a.bars.energy + a.bars.low + a.bars.mid + a.bars.onsets) assertTrue(v >= 0)

        val text = a.toJson()
        assertEquals(a, BlendAnalysis.fromJson(text))
        val obj: JsonObject = BlendJson.parseToJsonElement(text).jsonObject
        for (name in listOf(
            "version", "ref", "durationMs", "startMs", "endMs", "bpm", "bpmConf", "beatMs",
            "firstBeatMs", "downbeat", "gridStable", "key", "keyConf", "loudness", "bars", "phrases", "sections",
        )) {
            assertNotNull(obj[name], "нет ключа $name")
        }
        assertEquals(
            setOf("energy", "low", "mid", "onsets", "kicks", "pulse", "accents", "localKey", "localKeyConf", "highAttack"),
            obj["bars"]!!.jsonObject.keys,
        )
        assertEquals(a.bars.low.size, assertNotNull(a.bars.kicks).size)
        assertTrue(a.bars.kicks.all { it in 0..0xffff })
    }

    @Test
    fun unknownKeyIsWrittenAsExplicitNullLikePc() {
        val text = BlendFixtures.an("sc:1", -10.0).toJson()
        assertEquals(JsonNull, BlendJson.parseToJsonElement(text).jsonObject["key"])
    }

    @Test
    fun phraseKindsAreLowercaseOnTheWire() {
        val a = BlendFixtures.an("sc:1", -10.0).copy(phrases = PhraseKind.entries.mapIndexed { i, k -> BlendPhrase(i, k) })
        val text = a.toJson()
        for (kind in listOf("intro", "body", "build", "drop", "outro")) assertTrue("\"$kind\"" in text, kind)
    }

    @Test
    fun decodesPcJson() {
        val json = """
        {"version":1,"ref":"sc:1","durationMs":20000,"startMs":0,"endMs":20000,"bpm":128,"bpmConf":0.5,
         "beatMs":468.75,"firstBeatMs":100.5,"downbeat":2,"gridStable":true,"key":null,"keyConf":0.1,
         "loudness":-9.5,"bars":{"energy":[1],"low":[0.5],"mid":[0],"onsets":[0.25]},
         "phrases":[{"bar":0,"kind":"intro"},{"bar":8,"kind":"drop"}]}
        """
        val a = assertNotNull(BlendAnalysis.fromJson(json))
        assertNull(a.key)
        assertEquals(2, a.downbeat)
        assertEquals(listOf(BlendPhrase(0, PhraseKind.INTRO), BlendPhrase(8, PhraseKind.DROP)), a.phrases)
        assertEquals(listOf(0.25), a.bars.onsets)
    }

    @Test
    fun decodesIosJsonWithoutKeyAndKeepsKnownKey() {
        val json = """
        {"version":1,"ref":"sc:1","durationMs":20000,"startMs":0,"endMs":20000,"bpm":128,"bpmConf":0.5,
         "beatMs":468.75,"firstBeatMs":100.5,"downbeat":0,"gridStable":false,"key":21,"keyConf":0.4,
         "loudness":-9.5,"bars":{"energy":[],"low":[],"mid":[],"onsets":[]},"phrases":[]}
        """
        assertEquals(21, assertNotNull(BlendAnalysis.fromJson(json)).key)
        assertNull(assertNotNull(BlendAnalysis.fromJson(json.replace("\"key\":21,", ""))).key)
    }

    @Test
    fun brokenJsonIsNull() {
        assertNull(BlendAnalysis.fromJson("{\"version\":1"))
        assertNull(BlendAnalysis.fromJson("{\"version\":1,\"ref\":\"x\"}"))
    }

    @Test
    fun stereoIsAveragedToMono() {
        assertContentEquals(floatArrayOf(0.5f, 0.5f), BlendAnalyzer.toMono(listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f))))
        assertContentEquals(floatArrayOf(0.25f, 1f), BlendAnalyzer.toMono(listOf(floatArrayOf(0.25f, 1f))))
        assertContentEquals(floatArrayOf(), BlendAnalyzer.toMono(emptyList()))
    }

    @Test
    fun jsRoundMatchesMathRound() {
        assertEquals(3.0, BlendMath.jsRound(2.5))
        assertEquals(-2.0, BlendMath.jsRound(-2.5))
        assertEquals(-3.0, BlendMath.jsRound(-2.6))
        assertEquals(0.0, BlendMath.jsRound(0.49999999999999994))
    }
}
