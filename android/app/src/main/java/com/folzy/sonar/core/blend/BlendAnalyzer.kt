package com.folzy.sonar.core.blend

// Анализ трека для сведения (docs/BLEND.md §4.3–4.4) — порт `ios/Sonar/Core/Blend/BlendAnalyzer.swift`
// ↔ `windows/src/player/blend/analysis.ts`; менять во всех местах (и `BLEND_ANALYSIS_VERSION` вместе с
// `ANALYSIS_VERSION` / `blendAnalysisVersion`): тот же трек должен давать тот же результат на ПК, iPhone и Android.
// Из моно 11 025 Гц — края без тишины, темп, сетка, «раз», такты, фразы, тональность, громкость.
// Части — BlendFeatures / BlendTempo / BlendStructure / BlendKey / BlendLoudness. Всё чистое и синхронное:
// звать не с главного потока. Декодирование файла и пересэмплирование — снаружи (MediaCodec, следующий шаг).

object BlendAnalyzer {
    const val SAMPLE_RATE = BlendFeatures.SAMPLE_RATE

    /** Каналы → моно (среднее). */
    fun toMono(channels: List<FloatArray>): FloatArray {
        val first = channels.firstOrNull() ?: return FloatArray(0)
        if (channels.size == 1) return first
        val n = channels.minOf { it.size }
        val count = channels.size.toDouble()
        val out = FloatArray(n)
        for (c in channels) {
            for (i in 0 until n) out[i] = (out[i].toDouble() + c[i].toDouble() / count).toFloat()
        }
        return out
    }

    private fun round(x: Double, digits: Int): Double = BlendMath.round(x, digits)

    /** Анализ моно-сигнала, уже приведённого к 11 025 Гц. */
    fun analyze(mono: FloatArray, ref: String, checkActive: () -> Unit = {}): BlendAnalysis {
        checkActive()
        val durationMs = BlendMath.jsRound(mono.size.toDouble() / SAMPLE_RATE * 1000)
        val frames = BlendFeatures.frames(mono, checkActive)
        val silence = BlendFeatures.silenceBounds(frames, durationMs)
        val grid = BlendTempo.grid(frames, silence.startMs, silence.endMs, checkActive)
        checkActive()
        val downbeat = BlendTempo.downbeat(frames, grid, silence.endMs)
        val starts = BlendStructure.barStarts(grid, downbeat, silence.endMs)
        val barData = BlendStructure.barFeatures(frames, starts, BEATS_PER_BAR.toDouble() * grid.beatMs)
        val tonality = BlendKey.key(frames, silence.startMs, silence.endMs)
        val phrases = BlendStructure.phrases(barData.bars, barData.chroma)
        val local = ArrayList<Double>()
        val loudness = BlendLoudness.loudness(mono, local, checkActive)
        return BlendAnalysis(
            version = BLEND_ANALYSIS_VERSION,
            ref = ref,
            durationMs = durationMs,
            startMs = BlendMath.jsRound(silence.startMs),
            endMs = BlendMath.jsRound(silence.endMs),
            bpm = round(grid.bpm, 2),
            bpmConf = round(grid.bpmConf, 3),
            beatMs = round(grid.beatMs, 3),
            firstBeatMs = round(grid.firstBeatMs, 1),
            downbeat = downbeat,
            gridStable = grid.gridStable,
            key = tonality.key,
            keyConf = tonality.keyConf,
            loudness = loudness,
            localLufs = local,
            bars = barData.bars,
            phrases = phrases,
            sections = BlendSections.sectionsOf(barData.bars, barData.chroma, phrases),
        )
    }
}
