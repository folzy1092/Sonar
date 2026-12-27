package com.folzy.sonar.core.blend

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

// Кривые по видам перехода (docs/BLEND.md §8) — порт `ios/Sonar/Core/Blend/BlendCurves+Kinds.swift`
// ↔ `bass` / `filter` / `echo` / `smooth` / `drop` из `windows/src/player/blend/curves.ts`; менять во всех местах
// и в тестах.

private typealias Shape = BlendCurveShape

internal fun BlendMix.key(bar: Double, v: Double, shape: BlendCurveShape = Shape.LIN): BlendCurveKey =
    BlendCurveKey(bar, v, shape)

/** Секунды → такты при самом быстром темпе перехода (резкое место не короче своих мс). */
internal fun BlendMix.barsOf(plan: TransitionPlan, sec: Double): Double {
    val ratio = if (plan.beatRatio != 0.0 && !plan.beatRatio.isNaN()) plan.beatRatio else 1.0
    val fastest = max(plan.tempoA, plan.tempoB / ratio)
    return (sec * fastest) / 240
}

/** Шаг за `sec` с центром на `bar`. */
internal fun BlendMix.step(plan: TransitionPlan, bar: Double, from: Double, to: Double, sec: Double): List<BlendCurveKey> {
    val half = barsOf(plan, sec) / 2
    return listOf(key(bar - half, from), key(bar + half, to))
}

internal fun BlendMix.bass(plan: TransitionPlan, n: Double = plan.bars.toDouble()): Pair<BlendDeckCurves, BlendDeckCurves> {
    val swap = plan.bassSwapBar ?: n / 2
    val lead = if (plan.bassSwapBar == null) 0.0 else barsOf(plan, SWAP_SEC) / 2
    // «такт» перехода: на длинных — один такт, на коротких — меньше
    val d = minOf(1.0, n / 8, swap / 4, (n - swap) / 4)
    val fadeFrom = swap + (n - swap) / 2
    val a: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(swap, 1.0), key(swap + d, BASS_HOLD), key(fadeFrom, BASS_HOLD), key(n, 0.0, Shape.EQ)),
        DeckParam.LOW to step(plan, swap - 3 * lead, 0.0, OFF_DB, SWAP_SEC),
        DeckParam.HIGH to listOf(key(swap, 0.0), key(swap + d, BASS_HIGH_DB), key(fadeFrom, OFF_DB)),
    )
    // B входит без низа и без верха — одна середина, верх подтягивается ко второй половине разгона
    val b: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(
            key(0.0, 0.0), key(d, 0.2), key(swap / 2, BASS_HOLD, Shape.EQ), key(swap, BASS_HOLD), key(swap + d, 1.0),
        ),
        DeckParam.LOW to step(plan, swap - lead, OFF_DB, 0.0, SWAP_SEC),
        DeckParam.HIGH to listOf(key(swap / 2, OFF_DB), key(swap, BASS_HIGH_DB), key(swap + d, 0.0)),
    )
    return a to b
}

internal fun BlendMix.filter(plan: TransitionPlan, nyquist: Double, n: Double = plan.bars.toDouble()): Pair<BlendDeckCurves, BlendDeckCurves> {
    if (plan.inAtBar > 0) {
        // Два несовместимых плотных ритма: A освобождает бас до начала B.
        val cue = plan.inAtBar.toDouble()
        if (plan.vocalPickup == true) {
            // Открываем B за 15 мс по часам A. У вокала может не быть вступления.
            val a: BlendDeckCurves = mapOf(
                DeckParam.GAIN to listOf(key(cue - BEAT, 1.0), key(cue, 0.18), key(cue + BEAT, 0.0)),
                DeckParam.HP_HZ to listOf(key(cue - BEAT, HP_FROM), key(cue, FILTER_BASS_HANDOFF_HZ, Shape.EXP), key(n, FILTER_HP_TO, Shape.EXP)),
            )
            return a to mapOf(DeckParam.GAIN to listOf(key(cue, 0.0), key(cue + 0.015 * plan.tempoA / 240.0, 1.0, Shape.EQ)))
        }
        val a: BlendDeckCurves = mapOf(
            DeckParam.LOW to listOf(key(cue - BEAT, 0.0), key(cue, -16.0)),
            DeckParam.GAIN to listOf(key(cue, 1.0), key(cue + BEAT, 0.18), key(n, 0.0)),
            DeckParam.HP_HZ to listOf(key(cue - BEAT, HP_FROM), key(cue, FILTER_BASS_HANDOFF_HZ, Shape.EXP), key(n, FILTER_HP_TO, Shape.EXP)),
        )
        return a to mapOf(DeckParam.GAIN to listOf(key(cue, 0.0), key(cue + 0.045 * plan.tempoA / 240.0, 1.0, Shape.EQ)))
    }
    // такт, где экспонента HPF у A проходит 150 Гц (≈ середина), — оттуда бас B за такт выходит в 0 дБ
    val handoff = (n * ln(FILTER_BASS_HANDOFF_HZ / HP_FROM)) / ln(FILTER_HP_TO / HP_FROM)
    val a: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(n - 1, 1.0), key(n, 0.0, Shape.EQ)),
        DeckParam.HP_HZ to listOf(key(0.0, HP_FROM), key(n, FILTER_HP_TO, Shape.EXP)),
        DeckParam.HP_Q to listOf(key(n - 2, qRest), key(n, FILTER_Q_TO)),
    )
    val b: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(0.0, 0.0), key(min(2.0, n / 2), 1.0, Shape.EQ)),
        DeckParam.LP_HZ to listOf(key(0.0, FILTER_LP_FROM), key(n, nyquist, Shape.EXP)),
        DeckParam.LOW to listOf(key(handoff, FILTER_B_LOW_DB), key(handoff + 1, 0.0)),
    )
    return a to b
}

internal fun BlendMix.echo(plan: TransitionPlan): Pair<BlendDeckCurves, BlendDeckCurves> {
    val one = plan.inAtBar.toDouble()
    val n = plan.bars.toDouble()
    val lastBeat = one - BEAT
    val dryEnd = one + BlendPlanner.ECHO_DRY_FADE_BARS
    val open = barsOf(plan, DROP_SEC)
    // эхо набирается от начала перехода до последней доли, сухой A гаснет полтакта после «раз»; эхо питается
    // после громкости дека — новых повторов нет, хвост крутится в петле до конца перехода
    val a: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(one, 1.0), key(dryEnd, 0.0, Shape.EQ)),
        DeckParam.ECHO_SEND to listOf(key(0.0, 0.0), key(lastBeat, 1.0), key(n - open, 1.0), key(n, 0.0)),
        DeckParam.FEEDBACK to listOf(
            key(0.0, 0.0), key(lastBeat, ECHO_FEEDBACK), key(dryEnd, ECHO_FEEDBACK), key(n, ECHO_FEEDBACK_TAIL),
        ),
    )
    val b: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(one, 0.0), key(one + ECHO_B_IN_BARS, 1.0, Shape.EQ)),
        DeckParam.LOW to listOf(key(one, OFF_DB), key(one + ECHO_B_BASS_BARS, 0.0)),
    )
    return a to b
}

internal fun BlendMix.smooth(plan: TransitionPlan, n: Double = plan.bars.toDouble()): Pair<BlendDeckCurves, BlendDeckCurves> {
    val end = plan.phraseEndBar
    val trim = plan.ambientTrim
    if (!plan.sync && end == null && trim != null && trim.size in 3..65 &&
        trim.first() == 1.0 && trim.last() == 1.0 && trim.all { it in 0.5..1.0 }) {
        val left = trim.mapIndexed { i, v ->
            val t = i.toDouble() / trim.lastIndex
            key(n * t, if (i == trim.lastIndex) 0.0 else v * kotlin.math.cos(t * kotlin.math.PI / 2))
        }
        val right = trim.mapIndexed { i, v ->
            val t = i.toDouble() / trim.lastIndex
            key(n * t, v * kotlin.math.sin(t * kotlin.math.PI / 2))
        }
        return mapOf(DeckParam.GAIN to left) to mapOf(DeckParam.GAIN to right)
    }
    val a: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(0.0, 1.0), key(n, 0.0, Shape.EQ)),
        DeckParam.LOW to listOf(key((3 * n) / 8, 0.0), key(n / 2, SMOOTH_MEET_DB), key((3 * n) / 4, OFF_DB)),
        DeckParam.MID to listOf(key(0.0, 0.0), key(n, SMOOTH_FADE_DB)),
        DeckParam.HIGH to listOf(key(0.0, 0.0), key(n, SMOOTH_FADE_DB)),
    )
    val b: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(0.0, 0.0), key(n, 1.0, Shape.EQ)),
        DeckParam.LOW to listOf(key(n / 4, OFF_DB), key(n / 2, SMOOTH_MEET_DB), key((5 * n) / 8, 0.0)),
        DeckParam.MID to listOf(key(0.0, SMOOTH_FADE_DB), key(n, 0.0)),
        DeckParam.HIGH to listOf(key(0.0, SMOOTH_FADE_DB), key(n, 0.0)),
    )
    if (end != null && end >= 0.25 && end + 0.25 <= n) {
        return (a + mapOf(
            DeckParam.MID to listOf(key(0.0, 0.0), key(end, 0.0), key(end + 0.25, -12.0)),
            DeckParam.GAIN to listOf(key(0.0, 1.0), key(end, 0.87), key(n, 0.0, Shape.EQ)),
        )) to (b + mapOf(
            DeckParam.MID to listOf(key(0.0, -18.0), key(end, -18.0), key(end + 0.25, 0.0)),
            DeckParam.GAIN to listOf(key(0.0, 0.0), key(end, 0.48, Shape.EQ), key(n, 1.0, Shape.EQ)),
            DeckParam.HIGH to listOf(key(0.0, -6.0), key(end, -2.0), key(end + 0.25, 0.0)),
        ))
    }
    return a to b
}

internal fun BlendMix.drop(plan: TransitionPlan): Pair<BlendDeckCurves, BlendDeckCurves> {
    val n = plan.bars.toDouble()
    val cut = barsOf(plan, DROP_SEC)
    if (plan.naturalBreak == true) {
        return mapOf(
            DeckParam.GAIN to listOf(key(0.0, 1.0), key(n, 1.0), key(n + cut, 0.0)),
            DeckParam.HP_HZ to listOf(key(0.0, HP_FROM), key(n, DROP_HP_TO, Shape.EXP)),
            DeckParam.MID to listOf(key(n - 1, 0.0), key(n, DROP_MID_DB)),
        ) to mapOf(DeckParam.GAIN to listOf(key(n, 0.0), key(n + cut, 1.0)))
    }
    val tail = n + 2
    val a: BlendDeckCurves = mapOf(
        DeckParam.GAIN to listOf(key(0.0, 1.0), key(n, dropGain), key(n + cut, 0.0)),
        DeckParam.HP_HZ to listOf(key(0.0, HP_FROM), key(n, DROP_HP_TO, Shape.EXP)),
        DeckParam.MID to listOf(key(n - 1, 0.0), key(n, DROP_MID_DB)),
        // разгон уходит в эхо: A срезается на дропе, а хвост ещё два такта звенит поверх B
        DeckParam.ECHO_SEND to listOf(key(n - 1, 0.0), key(n - BEAT, 1.0), key(tail - cut, 1.0), key(tail, 0.0)),
        DeckParam.FEEDBACK to listOf(key(n - 1, 0.0), key(n - BEAT, DROP_ECHO_FEEDBACK), key(tail, 0.0)),
    )
    val b: BlendDeckCurves = mapOf(DeckParam.GAIN to listOf(key(n, 0.0), key(n + cut, 1.0)))
    return a to b
}
