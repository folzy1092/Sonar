package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendController
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.BlendPlanner
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendTailAnalysis
import com.folzy.sonar.core.blend.BlendType
import com.folzy.sonar.core.blend.BlendTimeline
import com.folzy.sonar.core.blend.BlendTiming
import com.folzy.sonar.core.blend.BlendVocalTiming
import com.folzy.sonar.core.blend.PlanOpts
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.blend.SetInput
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.blend.SetRow
import com.folzy.sonar.core.blend.SetSlots

/** Настройки и вокальные подсказки именно того расчёта, который сейчас виден на экране. */
data class SetTimingInputs(
    val settings: BlendSettings, val crossfadeSec: Double, val linked: Boolean,
    val vocals: List<BlendVocalTiming?>,
)

/** Прогноз одного прохода по порядку. Все интервалы — миллисекунды на часах слушателя. */
data class TimedSet(
    val result: SetResult,
    val durationMs: Double = 0.0,
    val remainingMs: Double = 0.0,
    val overlapMs: Double = 0.0,
    val skippedMs: Double = 0.0,
    val dryMs: Double = 0.0,
    val nextMs: Double? = null,
    val fallbacks: Int = 0,
    val unknown: Int = 0,
    val inputs: SetTimingInputs? = null,
) {
    val tempoMs: Double get() = durationMs - dryMs + overlapMs + skippedMs
}

internal data class TimedTrack(
    val ref: String,
    val durationMs: Double,
    val analysis: BlendAnalysis? = null,
    val rate: Double = 1.0,
    val linked: Boolean = false,
    val vocals: BlendVocalTiming? = null,
)

internal object BlendSetTime {
    val lengths = listOf(0, 20, 45, 90)

    fun build(
        input: List<TimedTrack>,
        curve: SetCurve,
        minutes: Int,
        settings: BlendSettings,
        crossfadeSec: Double,
        order: List<Int>? = null,
        preserveOccurrences: Boolean = false,
        energy: SetEnergy? = null,
        horizon: Int = 0,
        pins: Set<Int> = emptySet(),
        frozenCount: Int? = null,
        /** При восстановлении границы сета уже выбраны. Новая длительность не удаляет закрепления. */
        keepOrder: Boolean = false,
        checkActive: () -> Unit = {},
    ): TimedSet {
        require(minutes > 0 && minutes in lengths)
        val target = minutes * 60_000.0
        val pool = linkedMapOf<Int, TimedTrack>()
        val seen = hashSetOf<String>()
        for ((slot, track) in input.withIndex()) {
            checkActive()
            if (!preserveOccurrences && !seen.add(track.ref)) continue
            pool[slot] = normalized(track) ?: continue
        }
        val candidates = input.mapIndexed { slot, track ->
            val a = pool[slot]?.analysis
            SetInput(track.ref, a?.bpm, a?.key, a?.loudness)
        }
        val prior = order?.filter { it in pool }
        val targets = energy?.targets(candidates, horizon)
        // Граница по времени режет уже собранный порядок. Скрытый хвост может попасть
        // в последний свободный промежуток, но не переносится через закреплённое место.
        val slots = when {
            targets != null -> SetSlots.order(candidates, prior ?: pool.keys.toList(), pins, curve, false, targets)
            prior != null -> prior
            else -> SetSlots.order(candidates, pool.keys.toList(), emptySet(), curve, false)
        }
        val ranked = SetSlots.rank(candidates, slots)
        val rows = mutableListOf<SetRow>()
        var previous: TimedTrack? = null
        var cursor = 0.0
        var duration = 0.0
        var dry = 0.0
        var overlap = 0.0
        var skipped = 0.0
        var fallbacks = 0
        var next: Double? = null
        val fadeSec = CrossfadeMath.overlapSec(crossfadeSec, blendOn = true)
        for (row in ranked.rows) {
            checkActive()
            val b = pool.getValue(requireNotNull(row.slot))
            val a = previous
            val dryMs = b.durationMs / b.rate
            val blend = a?.let { transition(it, b, cursor, settings) }
            val fade = if (a == null || blend != null) 0.0 else fade(a, b, cursor, fadeSec, settings)
            val delta = blend?.deltaMs ?: (dryMs - fade)
            if (!delta.isFinite() || delta <= 0) continue
            val length = duration + delta
            if (!keepOrder && length > target) {
                next = minOf(next ?: length, length)
                continue
            }
            // При точечной замене не добавляем другой трек из хвоста, даже если он теперь влезает.
            if (rows.size == frozenCount) {
                next = null
                break
            }
            // Добавление целого трека меняет следующую пару. Старый прогноз перебора уже неприменим.
            next = null
            val left = a?.analysis
            val right = b.analysis
            val jump = left != null && right != null && SetBuilder.isJump(left.bpm, left.key, right.bpm, right.key)
            rows.add(row.copy(jump = jump))
            if (a != null && blend == null) fallbacks++
            dry += dryMs
            overlap += blend?.overlapMs ?: fade
            skipped += blend?.skippedMs ?: 0.0
            duration = length
            // ServiceDecks не готовит следующий стык, пока уходящий дек занят затуханием.
            cursor = blend?.cursor ?: (fade * b.rate)
            previous = b
            if (!keepOrder && target - duration < 1) break
        }
        return TimedSet(
            result = SetResult(rows, rows.count { it.jump }, rows.count { it.analyzed }),
            durationMs = duration, remainingMs = (target - duration).coerceAtLeast(0.0), overlapMs = overlap, skippedMs = skipped,
            dryMs = dry, nextMs = next, fallbacks = fallbacks,
            inputs = SetTimingInputs(settings, crossfadeSec, input.firstOrNull()?.linked == true, input.map { it.vocals }),
            unknown = (if (preserveOccurrences) input.size else seen.size) - pool.size,
        )
    }

    private fun normalized(track: TimedTrack): TimedTrack? {
        // Короткий отрывок вместо полной записи не доказывает её длину.
        val analysis = track.analysis?.takeIf {
            it.validFor(track.ref) && it.durationMs > 0 &&
                !(track.durationMs >= 60_000 && it.durationMs < track.durationMs * 0.6)
        }
        val duration = analysis?.durationMs ?: track.durationMs
        if (duration <= 0 || !duration.isFinite() || track.rate !in 0.5..2.0) return null
        return track.copy(durationMs = duration, analysis = analysis)
    }

    /** Тот же запас для паузы, что в BlendController.prepare и ServiceDecks.tick. */
    private fun pause(a: TimedTrack, settings: BlendSettings) =
        if (settings.type == BlendType.AUTO && settings.timing == BlendTiming.Auto)
            a.analysis?.let(BlendTailAnalysis::protectedPauseEnd) else null

    private fun fade(a: TimedTrack, b: TimedTrack, cursor: Double, seconds: Double, settings: BlendSettings): Double {
        if (b.analysis != null && a.durationMs >= BlendController.MIN_TRACK_MS) {
            val end = pause(a, settings)
            if (end != null && a.durationMs - end <= 12_000 * a.rate) return 0.0
        }
        return minOf(
            CrossfadeMath.overlapSpan(seconds, a.durationMs / 1000, b.durationMs / 1000) * 1000,
            (a.durationMs - cursor) / a.rate,
        )
    }

    /** Точки относятся к отдельным записям. Перекрытие измерено на часах слушателя. */
    fun points(input: List<TimedTrack>, order: List<Int>, settings: BlendSettings, crossfadeSec: Double,
        checkActive: () -> Unit): List<SetTransition> {
        val pool = input.map(::normalized)
        val seconds = CrossfadeMath.overlapSec(crossfadeSec, blendOn = true)
        var cursor = 0.0
        return order.zipWithNext { from, to ->
            checkActive()
            val a = pool[from]
            val b = pool[to]
            if (a == null || b == null) {
                cursor = 0.0
                SetTransition(from, to, "unknown")
            } else {
                val blend = transition(a, b, cursor, settings)
                if (blend != null) {
                    cursor = blend.cursor
                    SetTransition(from, to, blend.kind, blend.outMs, blend.inMs, blend.overlapMs)
                } else {
                    val overlap = fade(a, b, cursor, seconds, settings)
                    cursor = overlap * b.rate
                    SetTransition(from, to, "crossfade", a.durationMs - overlap * a.rate, 0.0, overlap)
                }
            }
        }
    }

    private data class Transition(
        val cursor: Double, val deltaMs: Double, val skippedMs: Double, val overlapMs: Double,
        val kind: String, val outMs: Double, val inMs: Double,
    )

    /** Те же варианты, допуск старта B и запасная попытка, что в BlendController.prepare. */
    private fun transition(left: TimedTrack, right: TimedTrack, cursor: Double, settings: BlendSettings): Transition? {
        val a = left.analysis ?: return null
        val b = right.analysis ?: return null
        if (a.durationMs < BlendController.MIN_TRACK_MS) return null
        val opts = PlanOpts(
            type = settings.type, lengthSec = settings.lengthSec, cutSec = settings.cutSec,
            tempoTolPct = settings.tempoTolPct, keyShift = settings.keyShift,
            rateA = left.rate, rateB = right.rate, linkedA = left.linked, linkedB = right.linked,
            ratings = settings.ratings, timing = settings.timing, heldTempo = true,
            vocalsA = left.vocals.takeUnless { settings.timing == BlendTiming.CutLimit },
            vocalsB = right.vocals.takeIf { settings.timing == BlendTiming.Auto },
        )
        fun first(options: PlanOpts, after: Double? = null) = BlendPlanner.plan(a, b, options)
            .firstOrNull { (after == null || it.outMs >= after) && BlendController.ahead(it, a, b, cursor, left.rate) }
        val plan = first(opts) ?: if (settings.timing != BlendTiming.CutLimit) {
            first(opts.copy(timing = BlendTiming.CutLimit), pause(left, settings)) ?: return null
        } else return null
        // На телефоне держим темп A. У Эха передача раньше конца хвоста.
        val end = BlendMix.curvesFor(plan, 24_000.0).promoteBar
        val next = BlendTimeline.expectedB(plan, b, end)
        if (next < 0 || next >= b.durationMs || plan.outMs < cursor) return null
        val heard = BlendTimeline.plannedWallMs(plan, 0.0, end, held = true)
        return Transition(
            cursor = next, kind = plan.kind.raw, outMs = plan.outMs, inMs = plan.inMs,
            deltaMs = heard - (a.durationMs - plan.outMs) / left.rate + (b.durationMs - next) / right.rate,
            skippedMs = maxOf(0.0, a.durationMs - plan.outMs - end * BlendPlanner.barMs(a)) / left.rate + plan.inMs / right.rate,
            overlapMs = BlendTimeline.plannedWallMs(plan, maxOf(0.0, plan.inAtBar.toDouble()), end, held = true),
        )
    }
}
