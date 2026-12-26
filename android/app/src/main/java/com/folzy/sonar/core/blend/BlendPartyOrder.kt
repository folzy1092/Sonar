package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// Порядок «Свести в сет» (docs/BLEND.md §9) — порт `ios/Sonar/Core/Blend/BlendPartyOrder.swift`
// ↔ `windows/src/player/blend/party-core.ts`; менять во всех местах и в тестах. Старт — случайный из первых 10,
// дальше из пула в 8 случайных треков выбирается лучший по плану перехода и по дуге энергии. Первые 20 минут
// энергия растёт, потом держится с короткими провалами раз в 5–6 треков. Чистый модуль: обвязка с плеером и
// анализом — отдельно.

/** Состояние дуги энергии сета. */
data class ArcState(
    val elapsedMs: Double,
    /** Треков после разгона с прошлого провала. */
    val sinceDip: Int,
    val dips: Int,
    /** Самая высокая энергия за вечер. */
    val peak: Double,
)

/** Что известно о кандидате: готовый анализ или null — ещё считается / сбой. */
data class PartyLook(val analysis: BlendAnalysis?, val failed: Boolean)

data class ArcTarget(val target: Double, val dip: Boolean)

object BlendParty {
    const val PREFIX = "party:"

    /** Сколько первых треков плейлиста годятся в старт. */
    const val START_FROM = 10

    /** Сколько живых (не сбойных) кандидатов держим в пуле и считаем заранее. */
    const val POOL = 8

    /** Разгон: столько энергия только растёт. */
    const val WARMUP_MS = 20.0 * 60_000

    /** На сколько выше текущей целимся в разгон. */
    const val RISE = 0.08

    /** Глубина провала после разгона. */
    const val DIP = 0.18

    /** Провал — на 5-м треке после прошлого, следующий — на 6-м, и так по очереди. */
    val dipEvery = intArrayOf(5, 6)

    /** На таком отличии от цели попадание в дугу — ноль. */
    const val FIT_SPAN = 0.4
    const val W_PLAN = 0.6
    const val W_ARC = 0.4

    fun partyContext(base: String): String = PREFIX + base

    fun isPartyContext(ctx: String?): Boolean = ctx?.startsWith(PREFIX) ?: false

    fun partyBase(ctx: String): String = ctx.drop(PREFIX.length)

    /** Энергия трека 0…1 для сравнения между треками: громкость (~LUFS) и темп. */
    fun trackEnergy(a: BlendAnalysis): Double = trackEnergy(a.loudness, a.bpm)

    /** То же по двум числам анализа (сет-билдер, `SetBuilder.kt`). */
    fun trackEnergy(loudness: Double, bpm: Double): Double =
        0.6 * clamp01((loudness + 18) / 12) + 0.4 * clamp01((foldBpm(bpm) - 85) / 85)

    /** Куда вести энергию следующим треком. */
    fun arcTarget(s: ArcState, current: Double): ArcTarget {
        if (s.elapsedMs < WARMUP_MS) return ArcTarget(min(1.0, current + RISE), false)
        if (s.sinceDip >= dipEvery[s.dips % 2] - 1) return ArcTarget(max(0.0, current - DIP), true)
        return ArcTarget(max(current, s.peak), false)
    }

    fun arcFit(energy: Double, target: Double): Double = 1 - min(1.0, abs(energy - target) / FIT_SPAN)

    private fun clamp01(x: Double): Double = min(1.0, max(0.0, x))

    /** Темп в окно 85…170: половинный и двойной — одно и то же для танцпола. */
    private fun foldBpm(bpm: Double): Double {
        var b = if (bpm > 0) bpm else 120.0
        while (b < 85) b *= 2
        while (b >= 170) b /= 2
        return b
    }
}

/** Очередь сета. Живёт у одного владельца (контроллера), потокобезопасности нет. */
class PartyOrder(refs: List<String>, private val rnd: () -> Double = { Math.random() }) {
    val first: String
    var pool: List<String> = emptyList()
        private set
    private var rest: List<String>
    private var sinceDip = 0
    private var dips = 0
    private var peak = 0.0
    private var last: Double? = null

    init {
        val all = refs.distinct()
        val i = floor(rnd() * min(BlendParty.START_FROM, all.size).toDouble()).toInt()
        first = if (i < all.size) all[i] else ""
        rest = all.filter { it != first }
        refill { false }
    }

    /** Все сыграны. */
    val done: Boolean get() = pool.isEmpty() && rest.isEmpty()

    /** Добирает пул случайными до 8 живых; возвращает новых — их отдают на анализ. */
    fun refill(isFailed: (String) -> Boolean): List<String> {
        val added = ArrayList<String>()
        var alive = pool.count { !isFailed(it) }
        while (alive < BlendParty.POOL && rest.isNotEmpty()) {
            val i = floor(rnd() * rest.size.toDouble()).toInt()
            added.add(rest[i])
            rest = rest.subList(0, i) + rest.subList(i + 1, rest.size)
            alive += 1
        }
        pool = pool + added
        return added
    }

    /**
     * Лучший следующий, ничего не меняет. Готовые — по плану перехода и дуге; готовых нет — первый ещё
     * считающийся (заиграет кроссфейдом); сбойные — в самый конец. null — играть нечего.
     */
    fun suggest(elapsedMs: Double, look: (String) -> PartyLook, planScore: (BlendAnalysis) -> Double): String? {
        val head = pool.firstOrNull() ?: return null
        val looks = pool.map { it to look(it) }
        val ready = looks.mapNotNull { (ref, l) -> l.analysis?.let { ref to it } }
        val firstReady = ready.firstOrNull() ?: return looks.firstOrNull { !it.second.failed }?.first ?: head
        val target = BlendParty.arcTarget(arc(elapsedMs), last ?: BlendParty.trackEnergy(firstReady.second)).target
        fun score(a: BlendAnalysis): Double =
            BlendParty.W_PLAN * planScore(a) + BlendParty.W_ARC * BlendParty.arcFit(BlendParty.trackEnergy(a), target)
        var best = firstReady
        for (c in ready.drop(1)) if (score(c.second) > score(best.second)) best = c
        return best.first
    }

    /** Явное удаление исключает и ещё не выбранный трек. Дуга меняется только при начале игры. */
    fun exclude(ref: String) {
        pool = pool.filter { it != ref }
        rest = rest.filter { it != ref }
    }

    /** При отключении сети сразу отсекаем весь недоступный хвост, без сотен доборов по восемь. */
    fun retain(available: (String) -> Boolean) {
        pool = pool.filter(available)
        rest = rest.filter(available)
    }

    /** Трек заиграл: убрать из пула и сдвинуть дугу. energy — null, если анализа нет. */
    fun commit(ref: String, energy: Double?, elapsedMs: Double) {
        exclude(ref)
        val hold = elapsedMs >= BlendParty.WARMUP_MS
        if (energy == null) {
            if (hold) sinceDip += 1
            return
        }
        val prev = last
        val wasDip = hold && prev != null && BlendParty.arcTarget(arc(elapsedMs), prev).dip
        if (wasDip && prev != null && energy < prev - BlendParty.DIP / 2) {
            dips += 1
            sinceDip = 0
        } else if (hold) {
            sinceDip += 1
        }
        peak = max(peak, energy)
        last = energy
    }

    private fun arc(elapsedMs: Double): ArcState = ArcState(elapsedMs, sinceDip, dips, peak)
}
