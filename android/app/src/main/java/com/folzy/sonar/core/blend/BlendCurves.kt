package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Кривые сведения (docs/BLEND.md §8) — порт `ios/Sonar/Core/Blend/BlendCurves.swift`
// ↔ `windows/src/player/blend/curves.ts`; менять во всех местах и в тестах. Чем станет каждая ручка обеих цепочек
// на каждом такте перехода. Чистые данные: по плану — ключевые точки по тактам A от начала перехода (такт 0 =
// `outMs`), между ними — линейно, по экспоненте (частоты) или с равной мощностью (громкость). Движок только
// сэмплирует их и ставит рампами (§6.3).
//
// Резкие места (свап басов, сухой A на «раз», дроп) — тоже рампы, но короткие: 5–12 мс, не короче 5 мс ни при
// каком темпе перехода. Кривые по видам — `BlendCurvesKinds.kt`.

/** Константы цепочки дека — зеркало `deck-chain.ts`. */
object BlendChain {
    const val LOW_HZ = 180.0
    const val MID_HZ = 1000.0
    const val MID_Q = 0.7
    const val HIGH_HZ = 3200.0

    /** Пределы полосы изолятора: −40 дБ — полоса выключена. */
    const val ISO_MIN_DB = -40.0
    const val ISO_MAX_DB = 6.0

    /** hp в покое — ниже слышимого; lp в покое — на Найквисте. */
    const val HP_REST_HZ = 10.0
    const val ECHO_HP_HZ = 300.0
    const val ECHO_MAX_SEC = 4.0

    /** Перекрытие при включении и выключении тона. */
    const val PITCH_XFADE_SEC = 0.03

    /** Самый короткий ход параметра — короче щёлкает. */
    const val MIN_RAMP_SEC = 0.005
}

/** Ручки цепочки дека; порядок — как `DECK_PARAMS` на ПК. */
enum class DeckParam { GAIN, LOW, MID, HIGH, HP_HZ, HP_Q, LP_HZ, ECHO_SEND, FEEDBACK }

/** Значения всех ручек дека. */
@kotlinx.serialization.Serializable
data class DeckValues(
    val gain: Double,
    val low: Double,
    val mid: Double,
    val high: Double,
    val hpHz: Double,
    val hpQ: Double,
    val lpHz: Double,
    val echoSend: Double,
    val feedback: Double,
) {
    operator fun get(p: DeckParam): Double =
        when (p) {
            DeckParam.GAIN -> gain
            DeckParam.LOW -> low
            DeckParam.MID -> mid
            DeckParam.HIGH -> high
            DeckParam.HP_HZ -> hpHz
            DeckParam.HP_Q -> hpQ
            DeckParam.LP_HZ -> lpHz
            DeckParam.ECHO_SEND -> echoSend
            DeckParam.FEEDBACK -> feedback
        }

    /** Копия с другим значением одной ручки. */
    fun with(p: DeckParam, v: Double): DeckValues =
        when (p) {
            DeckParam.GAIN -> copy(gain = v)
            DeckParam.LOW -> copy(low = v)
            DeckParam.MID -> copy(mid = v)
            DeckParam.HIGH -> copy(high = v)
            DeckParam.HP_HZ -> copy(hpHz = v)
            DeckParam.HP_Q -> copy(hpQ = v)
            DeckParam.LP_HZ -> copy(lpHz = v)
            DeckParam.ECHO_SEND -> copy(echoSend = v)
            DeckParam.FEEDBACK -> copy(feedback = v)
        }

    /** Равенство по IEEE (как `==` в Swift): `0.0` и `−0.0` — одно и то же. `equals` у data class их различает. */
    fun same(o: DeckValues): Boolean = DeckParam.entries.all { this[it] == o[it] }
}

/** Как прийти к точке от предыдущей: по прямой, по экспоненте (частоты), с равной мощностью (громкость). */
enum class BlendCurveShape { LIN, EXP, EQ }

@kotlinx.serialization.Serializable
data class BlendCurveKey(val bar: Double, val v: Double, val shape: BlendCurveShape)

/** Какой дек: уходящий A или входящий B. */
enum class BlendSide { A, B }

typealias BlendDeckCurves = Map<DeckParam, List<BlendCurveKey>>

@kotlinx.serialization.Serializable
data class BlendCurves(
    val a: BlendDeckCurves,
    val b: BlendDeckCurves,
    /** Такт, где A замолк и B становится текущим (`endAMs`). */
    val promoteBar: Double,
    /** Такт, после которого автоматизации нет (у «Эха» — конец хвоста). */
    val endBar: Double,
    /** Задержка эха, с (¾ доли A). */
    val echoDelaySec: Double,
    val rest: DeckValues,
) {
    operator fun get(side: BlendSide): BlendDeckCurves = if (side == BlendSide.A) a else b
}

data class BlendMixStep(val side: BlendSide, val param: DeckParam, val bars: Double)

object BlendMix {
    /** «−∞» изолятора. */
    const val OFF_DB = BlendChain.ISO_MIN_DB
    val qRest: Double = sqrt(0.5)

    /** Длительности резких мест (§8), с. */
    const val SWAP_SEC = 0.008
    const val DROP_SEC = 0.005

    /**
     * Бас-свап расписан на 8 тактов; длиннее или короче — те же доли.
     * Бас-свап: B до свапа звучит на 0.8 одной серединой, A после свапа держится на 0.8 и гаснет второй половиной
     * остатка; верх A после свапа сразу −20 дБ — две пары тарелок не звенят вместе.
     */
    const val BASS_HOLD = 0.8
    const val BASS_HIGH_DB = -20.0
    const val FILTER_HP_TO = 1200.0
    const val FILTER_Q_TO = 3.0
    const val FILTER_LP_FROM = 300.0
    const val FILTER_B_LOW_DB = -12.0

    /** Пока HPF у A ниже этой частоты, бас B приглушён: два баса не дерутся. */
    const val FILTER_BASS_HANDOFF_HZ = 150.0
    const val ECHO_FEEDBACK = 0.55
    const val ECHO_FEEDBACK_TAIL = 0.3

    /** B у «Эха» выходит в полную громкость за такт, бас — за два: не стена звука на «раз». */
    const val ECHO_B_IN_BARS = 1.0
    const val ECHO_B_BASS_BARS = 2.0

    /** «На дроп»: последний такт разгона A уходит в эхо, хвост звенит поверх дропа B. */
    const val DROP_ECHO_FEEDBACK = 0.45
    const val DROP_HP_TO = 800.0
    val dropGain: Double = 10.0.pow(-3.0 / 20)
    const val DROP_MID_DB = 3.0
    const val HP_FROM = 20.0

    /** «Плавный»: басы встречаются на середине по −3 дБ (с громкостью −3 — по −6 каждый). */
    const val SMOOTH_MEET_DB = -3.0
    const val SMOOTH_FADE_DB = -12.0
    const val BEAT = 0.25

    /** Нейтраль цепочки: всё прозрачно, эхо молчит. */
    fun restValues(nyquist: Double): DeckValues =
        DeckValues(
            gain = 1.0, low = 0.0, mid = 0.0, high = 0.0, hpHz = BlendChain.HP_REST_HZ, hpQ = qRest,
            lpHz = nyquist, echoSend = 0.0, feedback = 0.0,
        )

    internal fun echoInterval(bpm: Double, leadBars: Int): Double {
        if (!bpm.isFinite() || bpm <= 0) return 0.0
        val beat = 60 / bpm
        val space = minOf(if (leadBars > 1) 0.5 else 0.4, (4.0 * leadBars - 1) * beat / 3)
        for (division in doubleArrayOf(1.0, 0.75, 0.5, 0.25, 0.125)) {
            if (beat * division <= space + 1e-9) return beat * division
        }
        return 0.0
    }

    fun curvesFor(plan: TransitionPlan, nyquist: Double): BlendCurves =
        buildCurves(plan, nyquist, plan.bars.toDouble())

    /** Точная длина только у несохранённой пробы. План целых тактов в очереди не меняется. */
    internal fun previewCurves(plan: TransitionPlan, nyquist: Double, length: Double): BlendCurves {
        require(plan.kind in setOf(BlendKind.BASS, BlendKind.FILTER, BlendKind.SMOOTH) && length in 1.0..36.0)
        return buildCurves(plan, nyquist, length)
    }

    private fun buildCurves(plan: TransitionPlan, nyquist: Double, length: Double): BlendCurves {
        val (left, right) = when (plan.kind) {
            BlendKind.BASS -> bass(plan, length)
            BlendKind.FILTER -> filter(plan, nyquist, length)
            BlendKind.ECHO -> echo(plan)
            BlendKind.SMOOTH -> smooth(plan, length)
            BlendKind.DROP -> drop(plan)
        }
        fun protect(deck: BlendDeckCurves, mask: List<Double>?): BlendDeckCurves {
            if (mask == null || plan.bars !in 2..32 || mask.size != plan.bars * 4 + 1 ||
                mask.first() != 0.0 || mask.last() != 0.0 || !mask.all { it in -4.5..0.0 }) return deck
            val curve = deck[DeckParam.HIGH]
            val atten = mask.mapIndexed { i, v -> key(i / 4.0, v) }
            val times = (curve.orEmpty() + atten).map { it.bar }.toSortedSet()
            val high = times.map { t -> key(t, maxOf(-40.0, valueAt(curve, 0.0, t) + valueAt(atten, 0.0, t))) }
            return deck + (DeckParam.HIGH to high)
        }
        val a = protect(left, plan.highTrimA)
        val b = protect(right, plan.highTrimB)
        val lastKey = (listOf(a, b).flatMap { d -> d.values.flatMap { c -> c.map { it.bar } } }).maxOrNull()
            ?: Double.NEGATIVE_INFINITY
        return BlendCurves(
            a = a,
            b = b,
            // A играет, пока не замолк: у «Эха» — ещё полтакта затухания после «раз»
            promoteBar = if (plan.kind == BlendKind.ECHO) plan.inAtBar.toDouble() + BlendPlanner.ECHO_DRY_FADE_BARS else length,
            endBar = max(length, lastKey),
            echoDelaySec = if (plan.kind == BlendKind.ECHO) echoInterval(plan.tempoA, plan.inAtBar) else (0.75 * 60) / plan.tempoA,
            rest = restValues(nyquist),
        )
    }

    /** Значение кривой на такте: до первой точки — её значение, после последней — последней, пусто — нейтраль. */
    fun valueAt(curve: List<BlendCurveKey>?, rest: Double, bar: Double): Double {
        if (curve == null || curve.isEmpty()) return rest
        val first = curve.first()
        val last = curve.last()
        if (bar <= first.bar) return first.v
        for (i in 1 until curve.size) {
            val to = curve[i]
            if (bar > to.bar) continue
            val from = curve[i - 1]
            val span = to.bar - from.bar
            return if (span > 0) between(from, to, (bar - from.bar) / span) else to.v
        }
        return last.v
    }

    /** Значения обеих цепочек на такте перехода. */
    fun paramsAt(c: BlendCurves, bar: Double): Pair<DeckValues, DeckValues> =
        deckAt(c.a, c.rest, bar) to deckAt(c.b, c.rest, bar)

    /** Такты ключевых точек в (from, to]: на них движок ставит точку рампы точно. */
    fun keyBars(c: BlendCurves, from: Double, to: Double): List<Double> {
        val bars = listOf(c.a, c.b).flatMap { d -> d.values.flatMap { k -> k.map { it.bar } } }.filter { it > from && it <= to }
        return bars.toSet().sorted()
    }

    /** Соседние точки с разными значениями — по ним тест ловит резкие места короче 5 мс. */
    fun steps(c: BlendCurves): List<BlendMixStep> =
        BlendSide.entries.flatMap { side ->
            DeckParam.entries.flatMap { p ->
                val curve = c[side][p] ?: emptyList()
                if (curve.size <= 1) {
                    emptyList()
                } else {
                    (1 until curve.size).mapNotNull { i ->
                        if (curve[i].v != curve[i - 1].v) BlendMixStep(side, p, curve[i].bar - curve[i - 1].bar) else null
                    }
                }
            }
        }

    /**
     * Общий темп перехода в сетке A, уд/мин (§6.3): из `TA` в `TB / beatRatio` по smoothstep за всю длину.
     * null — без синка, каждый дек на своей скорости.
     */
    fun tempoAt(plan: TransitionPlan, bar: Double): Double? {
        if (!plan.sync) return null
        val x = min(1.0, max(0.0, bar / plan.bars.toDouble()))
        val to = plan.tempoB / plan.beatRatio
        return plan.tempoA + (to - plan.tempoA) * (x * x * (3 - 2 * x))
    }

    // MARK: внутреннее

    private fun between(from: BlendCurveKey, to: BlendCurveKey, x: Double): Double {
        if (x >= 1) return to.v // cos(π/2) ≠ 0 в плавающей точке
        if (to.shape == BlendCurveShape.EQ) return from.v * cos((PI / 2) * x) + to.v * sin((PI / 2) * x)
        if (to.shape == BlendCurveShape.EXP && from.v > 0 && to.v > 0) return from.v * (to.v / from.v).pow(x)
        return from.v + (to.v - from.v) * x
    }

    private fun deckAt(d: BlendDeckCurves, rest: DeckValues, bar: Double): DeckValues =
        DeckParam.entries.fold(rest) { out, p -> out.with(p, valueAt(d[p], rest[p], bar)) }
}
