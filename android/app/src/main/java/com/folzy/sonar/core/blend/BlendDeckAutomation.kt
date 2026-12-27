package com.folzy.sonar.core.blend

import kotlin.math.min
import kotlin.math.pow

// Ручки дека во время сведения (docs/BLEND.md §13) — порт `ios/Sonar/Core/Blend/BlendDeckAutomation.swift`;
// менять во всех местах и в тестах. На ПК кривые ставятся рампами Web Audio по часам контекста
// (`windows/src/player/blend/automation.ts`); у плеера на Android часов для рамп нет, поэтому значения считаются
// прямо по времени файла: дек знает, какой кусок файла сейчас играет, — значит, и такт перехода. Пауза, перемотка
// и сбой потока кривые не сдвигают. Отмена и окончание перехода — короткие рампы поверх кривых (`BlendRamp`).
//
// Чистая часть без Android API: её гоняет звуковой поток дека (по кадрам) или таймер (только громкость).
// Один владелец, потокобезопасности нет.

/** Время файла дека → такт перехода (такт 0 — `outMs` A). */
data class BlendBarMap(val bar0: Double, val ms0: Double, val msPerBar: Double) {
    fun bar(atMs: Double): Double = bar0 + (atMs - ms0) / msPerBar

    companion object {
        /** A: такт 0 — точка выхода. */
        fun a(plan: TransitionPlan, anA: BlendAnalysis): BlendBarMap = BlendBarMap(0.0, plan.outMs, BlendPlanner.barMs(anA))

        /** B: на такте `inAtBar` играет `inMs`, длина такта учитывает реальную скорость B, как в expectedB. */
        fun b(plan: TransitionPlan, anB: BlendAnalysis): BlendBarMap =
            BlendBarMap(plan.inAtBar.toDouble(), plan.inMs, BlendTimeline.barsOfBPerBarOfA(plan) * BlendPlanner.barMs(anB))
    }
}

/** Что играет дек: кривые одной стороны перехода. */
data class BlendDeckProgram(
    val curves: BlendCurves,
    val side: BlendSide,
    /** Поправка громкости B (`gainDb` плана). */
    val gainMul: Double,
    val map: BlendBarMap,
) {
    fun values(atMs: Double): DeckValues = BlendTimeline.deckValues(curves, side, map.bar(atMs), gainMul)
}

/** Рампа поверх кривых: к значениям `to` (или к текущим с другой громкостью `gain`) за `seconds`. */
data class BlendRamp(val to: DeckValues?, val gain: Double?, val seconds: Double) {
    fun target(from: DeckValues): DeckValues {
        val base = to ?: from
        return gain?.let { base.with(DeckParam.GAIN, it) } ?: base
    }

    companion object {
        fun values(to: DeckValues, seconds: Double): BlendRamp = BlendRamp(to, null, seconds)

        fun gain(gain: Double, seconds: Double): BlendRamp = BlendRamp(null, gain, seconds)
    }
}

/**
 * Значения ручек дека по шагам. Пока есть рампы — идут они по очереди, потом держится последнее значение
 * (кривые больше не читаются: переход отменён или закончен). Новая программа сбрасывает всё.
 */
class BlendDeckAutomation {
    var program: BlendDeckProgram? = null
        private set
    var current: DeckValues = REST
        private set
    private val ramps = ArrayList<BlendRamp>()
    private var rampFrom: DeckValues? = null
    private var rampElapsed = 0.0
    private var held = false
    var echoReturn = 1.0
        private set
    private var startReturn = 1.0

    /** Ничего не меняет звук: без программы, без рамп и в нейтрали. */
    val isIdle: Boolean get() = program == null && ramps.isEmpty() && current.same(REST)

    fun start(program: BlendDeckProgram?) {
        this.program = program
        echoReturn = 1.0
        startReturn = 1.0
        current = REST
        ramps.clear()
        rampFrom = null
        rampElapsed = 0.0
        held = false
    }

    fun enqueue(ramp: BlendRamp) {
        ramps.add(ramp)
    }

    /** Шаг на `dt` секунд; `ms` — где сейчас файл (null — не знаем, кривые стоят). */
    fun step(ms: Double?, dt: Double): DeckValues {
        val ramp = ramps.firstOrNull()
        if (ramp != null) {
            val from = rampFrom ?: current
            if (rampFrom == null) startReturn = echoReturn
            rampFrom = from
            rampElapsed += dt
            val x = if (ramp.seconds > 0) min(1.0, rampElapsed / ramp.seconds) else 1.0
            val target = ramp.target(from)
            if (target.gain == 0.0 || (target.echoSend == 0.0 && target.feedback == 0.0)) {
                echoReturn = startReturn * (1 - x)
            }
            current = mix(from, target, x)
            if (x >= 1) {
                ramps.removeAt(0)
                rampFrom = null
                rampElapsed = 0.0
                held = true
                // отмена или конец дошли до нейтрали — дек снова обычный, обход его не трогает
                if (ramps.isEmpty() && current.same(REST)) {
                    program = null
                    held = false
                }
            }
            return current
        }
        val p = program
        if (held || p == null || ms == null) return current
        current = p.values(ms)
        return current
    }

    companion object {
        /** Нейтраль: ФНЧ на этой частоте и выше — выключен. */
        const val NYQUIST = 22050.0
        val REST: DeckValues = BlendMix.restValues(NYQUIST)

        /** Частоты — по экспоненте (на слух ровно), остальное — по прямой. */
        fun mix(from: DeckValues, to: DeckValues, x: Double): DeckValues {
            // конец рампы — ровно цель: иначе нейтраль не совпадёт до бита и дек не уйдёт в обход
            if (x >= 1) return to
            return DeckParam.entries.fold(from) { out, p ->
                val a = from[p]
                val b = to[p]
                val geometric = (p == DeckParam.HP_HZ || p == DeckParam.LP_HZ) && a > 0 && b > 0
                out.with(p, if (geometric) a * (b / a).pow(x) else a + (b - a) * x)
            }
        }
    }
}
