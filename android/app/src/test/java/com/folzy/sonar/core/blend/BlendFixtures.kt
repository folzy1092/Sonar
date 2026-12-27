package com.folzy.sonar.core.blend

// Общие заготовки тестов сведения — порт `ios/SonarTests/BlendFixtures.swift` (там — порт фикстур `planner.test.ts`,
// `party-core.test.ts`); менять во всех местах.

object BlendFixtures {
    /** Анализ с нужной «энергией» для вечеринки: громкость и темп. */
    fun an(ref: String, loudness: Double, bpm: Double = 124.0): BlendAnalysis =
        BlendAnalysis(
            version = BLEND_ANALYSIS_VERSION,
            ref = ref,
            durationMs = 200_000.0,
            startMs = 0.0,
            endMs = 200_000.0,
            bpm = bpm,
            bpmConf = 1.0,
            beatMs = 60_000 / bpm,
            firstBeatMs = 0.0,
            downbeat = 0,
            gridStable = true,
            key = null,
            keyConf = 0.0,
            loudness = loudness,
            localLufs = List(200) { loudness },
            bars = BlendBars(emptyList(), emptyList(), emptyList(), emptyList(), kicks = emptyList(), highAttack = emptyList()),
            phrases = emptyList(),
        )

    val phrases: List<BlendPhrase> = listOf(
        BlendPhrase(0, PhraseKind.INTRO),
        BlendPhrase(16, PhraseKind.BODY),
        BlendPhrase(32, PhraseKind.DROP),
        BlendPhrase(48, PhraseKind.OUTRO),
    )

    /** Синтетический трек планировщика: ровная энергия, фразы через 16 тактов. */
    fun track(
        ref: String,
        bpm: Double = 128.0,
        nBars: Int = 64,
        key: Int? = 0,
        loudness: Double = -10.0,
        gridStable: Boolean = true,
        energy: Double = 0.5,
        tailMs: Double = 2000.0,
    ): BlendAnalysis {
        val beatMs = 60000 / bpm
        val endMs = (nBars * BEATS_PER_BAR).toDouble() * beatMs
        fun fill(x: Double): List<Double> = List(nBars) { x }
        return BlendAnalysis(
            version = 1,
            ref = ref,
            durationMs = endMs + tailMs,
            startMs = 0.0,
            endMs = endMs,
            bpm = bpm,
            bpmConf = 0.9,
            beatMs = beatMs,
            firstBeatMs = 0.0,
            downbeat = 0,
            gridStable = gridStable,
            key = key,
            keyConf = 0.8,
            loudness = loudness,
            bars = BlendBars(energy = fill(energy), low = fill(0.5), mid = fill(0.3), onsets = fill(0.5)),
            phrases = phrases.filter { it.bar < nBars },
        )
    }

    val opts = PlanOpts(
        type = BlendType.AUTO, lengthSec = 16.0, cutSec = 8.0, tempoTolPct = 6.0, keyShift = true,
        rateA = 1.0, rateB = 1.0, linkedA = false, linkedB = false,
    )

    fun opts(edit: (PlanOpts) -> PlanOpts): PlanOpts = edit(opts)

    const val NYQUIST = 24_000.0

    /** Готовый план нужного вида для кривых. */
    fun planOf(kind: BlendKind, edit: (TransitionPlan) -> TransitionPlan = { it }): TransitionPlan {
        val bars = mapOf(BlendKind.BASS to 8, BlendKind.FILTER to 8, BlendKind.ECHO to 3, BlendKind.SMOOTH to 16, BlendKind.DROP to 4)
        val n = bars[kind] ?: 8
        val inAtBar = mapOf(BlendKind.BASS to 0, BlendKind.FILTER to 0, BlendKind.ECHO to 1, BlendKind.SMOOTH to 0, BlendKind.DROP to n)
        return edit(
            TransitionPlan(
                kind = kind,
                sync = kind != BlendKind.ECHO,
                bars = n,
                outMs = 60_000.0,
                endAMs = 60_000.0 + (if (kind == BlendKind.ECHO) 1 else n).toDouble() * 1875,
                inMs = 0.0,
                inAtBar = inAtBar[kind] ?: 0,
                tempoA = 128.0,
                tempoB = 128.0,
                beatRatio = 1.0,
                shift = 0.0,
                gainDb = 0.0,
                cutOutMs = 0.0,
                cutInMs = 0.0,
                score = 1.0,
                parts = mapOf(
                    ScorePart.TEMPO to 1.0, ScorePart.KEY to 1.0, ScorePart.ENERGY to 1.0, ScorePart.PHRASES to 1.0,
                    ScorePart.CUT to 1.0, ScorePart.VOCAL to 1.0, ScorePart.FIT to 1.0, ScorePart.RATING to 0.5,
                ),
            ),
        )
    }

    /** Равномерные точки 0…to, n + 1 штук. */
    fun sample(to: Double, n: Int = 400): List<Double> = (0..n).map { (to * it.toDouble()) / n.toDouble() }

    /** Детерминированный «случай» — тот же ряд, что на ПК. */
    fun seeded(seed: Long = 1): () -> Double {
        var s = seed
        return {
            s = (s * 16807) % 2147483647
            (s - 1).toDouble() / 2147483646
        }
    }

    fun refs(n: Int): List<String> = (0 until n).map { "t$it" }
}
