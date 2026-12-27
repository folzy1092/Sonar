package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Планировщик сведения (docs/BLEND.md §7) — порт `ios/Sonar/Core/Blend/BlendPlanner.swift`
// ↔ `windows/src/player/blend/planner.ts`; менять во всех местах и в тестах. По анализу A и B и настройкам —
// где выйти из A, где войти в B и каким видом. Чистая детерминированная функция `BlendPlanner.plan(a, b, opts)`:
// перебирает такты конца A, такты входа B и виды, оценивает каждую тройку суммой весов (§7.2) и отдаёт топ-8
// («Другой момент» берёт следующий). Оценка одной тройки — `BlendPlannerScore.kt`.
//
// Время везде — позиция в самом треке (мс). Такт A номер k начинается в `firstBeatMs + (downbeat + 4k)·beatMs`;
// такты можно брать и за концом музыки (там тишина или затухание). «Якорь» — такт A, на котором A замолкает:
// для бас-свапа, фильтра и плавного — конец наложения, для эха — «раз» после последней доли фразы (сухой A
// гаснет, хвост эха идёт дальше), для «На дроп» — вход дропа B.

/** Вид перехода; строки — те же, что в настройке `audio.blend_type` на ПК. */
@Serializable
enum class BlendKind(val raw: String) {
    @SerialName("bass") BASS("bass"),
    @SerialName("filter") FILTER("filter"),
    @SerialName("echo") ECHO("echo"),
    @SerialName("smooth") SMOOTH("smooth"),
    @SerialName("drop") DROP("drop"),
}

/** `audio.blend_type`: «Авто» или конкретный вид. */
enum class BlendType(val raw: String) {
    AUTO("auto"),
    BASS("bass"),
    FILTER("filter"),
    ECHO("echo"),
    SMOOTH("smooth"),
    DROP("drop");

    /** Конкретный вид; у «Авто» — null. */
    val kind: BlendKind? get() = BlendKind.entries.firstOrNull { it.raw == raw }

    companion object {
        fun fromRaw(raw: String?): BlendType? = entries.firstOrNull { it.raw == raw }
    }
}

/** Слагаемые оценки (§7.2) — в том же порядке, что `WEIGHTS` на ПК: от порядка зависит сумма. */
@Serializable
enum class ScorePart(val weight: Double) {
    TEMPO(3.0),
    KEY(2.0),
    ENERGY(2.0),
    PHRASES(1.5),
    CUT(1.0),
    VOCAL(1.0),
    FIT(1.0),
    RATING(0.5),
}

sealed interface BlendTiming {
    data object Auto : BlendTiming
    data object CutLimit : BlendTiming
    data class StartBefore(val seconds: Double) : BlendTiming
}

@Serializable
enum class BlendTimingReason { AFTER_VOCAL, BEFORE_FADE, REQUESTED_START }

data class PlanOpts(
    /** `audio.blend_type`. */
    val type: BlendType,
    /** `audio.blend_length`, с. */
    val lengthSec: Double,
    /** `audio.blend_cut`: сколько можно срезать с конца A и с начала B, с. */
    val cutSec: Double,
    /** `audio.blend_tempo`: допуск темпа, %. */
    val tempoTolPct: Double,
    /** `audio.blend_key`: можно сдвигать тон B. */
    val keyShift: Boolean,
    /** Собственные скорости треков (§6.3) и связана ли с ней высота тона. */
    val rateA: Double,
    val rateB: Double,
    val linkedA: Boolean,
    val linkedB: Boolean,
    /** Перевес 👍/👎 по видам за 60 дней, −1…1 (§8.6). */
    val ratings: Map<BlendKind, Double> = emptyMap(),
    val timing: BlendTiming? = null,
    val vocalsA: BlendVocalTiming? = null,
    val vocalsB: BlendVocalTiming? = null,
    val heldTempo: Boolean = false,
)

@Serializable
data class TransitionPlan(
    val kind: BlendKind,
    /** Темп сводится и доли совпадают. */
    val sync: Boolean,
    /** Длина перехода в тактах A. */
    val bars: Int,
    /** Позиция A в начале перехода (начало такта). */
    val outMs: Double,
    /** Позиция A, где он замолкает (конец полосы прогресса, §6.5). */
    val endAMs: Double,
    /** Позиция B, с которой он стартует (начало такта). */
    val inMs: Double,
    /** На каком такте перехода стартует B: 0 — сразу, у «Эха» — 1, у «На дроп» — в конце разгона. */
    val inAtBar: Int,
    /** Эффективные темпы с собственными скоростями, уд/мин. */
    val tempoA: Double,
    val tempoB: Double,
    /** B считается в удвоенной (2) или половинной (0.5) сетке. */
    val beatRatio: Double,
    /** Сдвиг тона B на время перехода, полутонов. */
    val shift: Double,
    /** Поправка громкости B под A, дБ. */
    val gainDb: Double,
    /** Срезано с конца A и с начала B, мс. */
    val cutOutMs: Double,
    val cutInMs: Double,
    /** 0…1. */
    val score: Double,
    val parts: Map<ScorePart, Double>,
    val timingReason: BlendTimingReason? = null,
    val bassSwapBar: Double? = null,
    val vocalPickup: Boolean? = null,
    val phraseEndBar: Double? = null,
    val naturalBreak: Boolean? = null,
    val ambientTrim: List<Double>? = null,
    val highTrimA: List<Double>? = null,
    val highTrimB: List<Double>? = null,
)

object BlendPlanner {
    const val TOP_PLANS = 8

    /** Длина перехода в тактах — целая, чтобы «Коротко · Норм · Длинно» не слипались ни при каком темпе. */
    const val MIN_BARS = 2
    const val MAX_BARS = 32

    /** С такой длины (тактов) — только чётные: при 3–4 тактах на медленном темпе иначе слипаются длины. */
    const val EVEN_FROM = 3.5

    /** «Плавный» — вдвое длиннее выбранной длины. */
    const val SMOOTH_FACTOR = 2

    /** «Эхо»: сколько тактов эхо набирается до «раз» (при длине от 6 тактов — 2). */
    const val ECHO_LEAD_LONG_FROM = 6

    /** Сухой A после «раз» у «Эха» гаснет за полтакта, а не обрывается (такты). Зеркало в `BlendMix`. */
    const val ECHO_DRY_FADE_BARS = 0.5

    /** A должен доиграть до конца своей части перехода с запасом: иначе конец файла оборвёт переход. */
    const val END_SAFE_MS = 300.0
    const val MAX_GAIN_DB = 9.0

    /** Тактов по краям наложения для энергии. */
    const val EDGE_BARS = 2
    const val CALM = 0.4
    const val LOUD = 0.6
    const val SPECTRUM_GAP = 0.35
    const val VOCAL_FROM = 0.5

    /** Сколько теряет вид при несовместимой тональности (§7.4). */
    const val CLASH_FIT = 0.5
    val beatRatios = doubleArrayOf(0.5, 1.0, 2.0)

    /** Громкость тишины (~LUFS) — как `SILENT_LUFS` в `loudness.ts`. */
    const val SILENT_LUFS = -70.0

    /** Долгое наложение двух треков — тут важна тональность и вокал. */
    val overlapKinds: Set<BlendKind> = setOf(BlendKind.BASS, BlendKind.FILTER, BlendKind.SMOOTH)
    val weightSum: Double = ScorePart.entries.fold(0.0) { acc, p -> acc + p.weight }

    /** Избыток локальной мощности на длинном стыке. Не усиливаем паузы и фон. */
    internal fun balanceAmbient(p: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis): TransitionPlan {
        val seconds = p.bars * 240.0 / p.tempoA
        if (p.kind != BlendKind.SMOOTH || p.sync || p.phraseEndBar != null || p.inAtBar != 0 ||
            !seconds.isFinite() || seconds < 8) return p
        val left = a.localLufs ?: return p
        val right = b.localLufs ?: return p
        val size = minOf(64, kotlin.math.ceil(seconds).toInt())
        val spanB = p.bars * (p.tempoB / p.tempoA) * barMs(b)
        fun at(bins: List<Double>, ms: Double, gain: Double = 0.0): Double? {
            if (!ms.isFinite() || ms < 0 || ms >= bins.size * 1000.0) return null
            val value = bins[(ms / 1000).toInt()] + gain
            return value.takeIf { it > -60 && it < 12 }
        }
        val start = at(left, p.outMs) ?: return p
        val finish = at(right, p.inMs + spanB - 0.01) ?: return p
        val trim = mutableListOf(1.0)
        for (i in 1 until size) {
            val t = i.toDouble() / size
            val x = at(left, p.outMs + (p.endAMs - p.outMs) * t, -max(0.0, p.gainDb) * t) ?: return p
            val y = at(right, p.inMs + spanB * t, min(0.0, p.gainDb) * (1 - t)) ?: return p
            val weight = kotlin.math.sin(t * kotlin.math.PI / 2).pow(2)
            val mixed = 10 * kotlin.math.log10((1 - weight) * 10.0.pow(x / 10) + weight * 10.0.pow(y / 10))
            val target = start + (finish - start) * t
            trim.add(10.0.pow((target - mixed).coerceIn(-6.0, 0.0) / 20))
        }
        trim.add(1.0)
        return p.copy(ambientTrim = trim)
    }

    /** Подтверждённая основная строка на одной деке и плотные верхние атаки на другой. */
    internal fun protectVoice(p: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): TransitionPlan {
        if (p.inAtBar != 0 || p.bars !in 2..32 || p.kind !in listOf(BlendKind.SMOOTH, BlendKind.FILTER, BlendKind.BASS)) return p
        val av = BlendArrangement.reliableSpans(opts.vocalsA, a.durationMs)
        val bv = BlendArrangement.reliableSpans(opts.vocalsB, b.durationMs)
        if (av.isEmpty() && bv.isEmpty()) return p
        fun active(lines: List<BlendVocalTiming.Span>, start: Double, length: Double) = lines.any {
            it.role == BlendVocalTiming.Role.MAIN && it.startMs < start + length && it.endMs > start
        }
        fun hats(t: BlendAnalysis, ms: Double): Boolean {
            val pos = ((ms - t.firstBeatMs) / t.beatMs - t.downbeat) / 4
            val high = t.bars.highAttack ?: return false
            if (!pos.isFinite() || pos < 0 || pos >= high.size) return false
            val i = pos.toInt()
            return high[i] in 0.35..1.0 && (t.bars.onsets.getOrNull(i) ?: 0.0) >= 0.45 &&
                (t.bars.energy.getOrNull(i) ?: 0.0) >= 0.15
        }
        val stepA = barMs(a) / 4
        val stepB = (if (p.sync) p.beatRatio else p.tempoB / p.tempoA) * barMs(b) / 4
        val left = mutableListOf(0.0)
        val right = mutableListOf(0.0)
        for (i in 1 until p.bars * 4) {
            val ams = p.outMs + stepA * i
            val bms = p.inMs + stepB * i
            val va = active(av, ams - stepA / 2, stepA)
            val vb = active(bv, bms - stepB / 2, stepB)
            left.add(if (!va && vb && hats(a, ams)) -4.5 else 0.0)
            right.add(if (!vb && va && hats(b, bms)) -4.5 else 0.0)
        }
        return p.copy(highTrimA = if (-4.5 in left) left + 0.0 else null,
            highTrimB = if (-4.5 in right) right + 0.0 else null)
    }

    fun barMs(t: BlendAnalysis): Double = BEATS_PER_BAR.toDouble() * t.beatMs

    fun barTime(t: BlendAnalysis, bar: Int): Double =
        t.firstBeatMs + (t.downbeat + BEATS_PER_BAR * bar).toDouble() * t.beatMs

    /** Длина перехода в тактах: секунды при темпе A, до целого такта, от 4 тактов — до чётного (ровнее по фразам), 2…32. */
    fun lengthBars(lengthSec: Double, tempo: Double): Int {
        val bars = (lengthSec * tempo) / 60 / BEATS_PER_BAR.toDouble()
        if (!bars.isFinite()) return MIN_BARS
        val whole = if (bars < EVEN_FROM) BlendMath.jsRoundInt(bars) else 2 * BlendMath.jsRoundInt(bars / 2)
        return min(MAX_BARS, max(MIN_BARS, whole))
    }

    /** B ближе к удвоенному или половинному темпу A, чем к тому же, — считаем его в такой сетке. */
    fun beatRatioOf(ratio: Double): Double {
        fun distance(k: Double): Double = abs(ln(ratio / k) / ln(2.0))
        var best = beatRatios[0]
        for (i in 1 until beatRatios.size) {
            val k = beatRatios[i]
            if (distance(k) < distance(best)) best = k
        }
        return best
    }

    /**
     * Какие виды пробовать. Ручной вид — всегда он (без синка — на своих скоростях, §6.3); «Авто» без синка
     * не берёт бас-свап и дроп: две разные сетки на одном басу — каша.
     */
    fun kindsFor(type: BlendType, syncOk: Boolean): List<BlendKind> {
        val kind = type.kind ?: return if (syncOk) BlendKind.entries.toList() else listOf(BlendKind.FILTER, BlendKind.ECHO, BlendKind.SMOOTH)
        return listOf(kind)
    }

    /** Лучшие варианты перехода A → B, лучший первым; пусто — свести нечем (обычный кроссфейд). */
    fun plan(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): List<TransitionPlan> {
        val required = listOf(a.bpm, b.bpm, a.beatMs, b.beatMs, a.durationMs, b.durationMs, opts.rateA, opts.rateB)
        if (!required.all { it.isFinite() && it > 0 }) return emptyList()
        val p = BlendPair(a, b, opts)
        val cutMs = max(0.0, opts.cutSec.takeIf(Double::isFinite) ?: 0.0) * 1000
        val rankTiming = timingRank(a, b, opts)
        val kinds = kindsFor(opts.type, p.syncOk)
        // «Начать за N с» сдвигает только конец A: окно якорей A расширяется до N секунд плюс длина перехода,
        // а сколько можно пропустить у начала B, по-прежнему решает «Можно срезать».
        val wanted = requestedStartMs(a, opts)
        val anchorCutMs = if (wanted == null) cutMs else {
            val longest = kinds.maxOfOrNull { shapeOf(it, p.base).bars } ?: 0
            max(cutMs, a.endMs - wanted + longest * barMs(a))
        }
        val anchors = anchorsOf(a, anchorCutMs)
        val entries = if (p.vocalPickup) listOf(0) else entriesOf(b, cutMs)
        val adaptive = opts.type == BlendType.AUTO && opts.timing == BlendTiming.Auto && a.version >= 2 && b.version >= 2
        val byRank = Comparator<RankedPlan> { x, y ->
            val left = x.rank
            val right = y.rank
            when {
                left != null && right != null && left.distance != right.distance -> left.distance.compareTo(right.distance)
                (left != null) != (right != null) -> if (left != null) -1 else 1
                else -> compare(x.plan, y.plan)
            }
        }
        val choices = LinkedHashMap<PlanId, RankedPlan>()
        for (kind in kinds) {
            // Эхо и дроп сохраняют собственную форму. Огибающим баса и фильтра нужны минимум два такта.
            val lengths = if (adaptive && kind in overlapKinds) buildSet<Int?> {
                add(shapeOf(kind, p.base).bars)
                if (kind == BlendKind.SMOOTH) add(1)
                addAll(listOf(2, 4, 8, 16))
            } else setOf(null)
            for (length in lengths) for (anchor in anchors) {
                for (entry in entries) {
                    val t = evaluate(p, kind, anchor, entry, length) ?: continue
                    val late = length != null && kind == BlendKind.FILTER && t.inAtBar > 0
                    // У позднего фильтра подготовка разной длины даёт одинаковое звучание. «+ 0» объединяет ±0.
                    val id = PlanId(kind, (if (late) t.endAMs else t.outMs) + 0.0, t.inMs + 0.0, late)
                    val rank = rankTiming?.invoke(t, entry)
                    val choice = RankedPlan(if (rank?.reason == null) t else t.copy(timingReason = rank.reason), rank)
                    val prior = choices[id]
                    if (prior == null || (if (late) t.bars < prior.plan.bars else byRank.compare(choice, prior) < 0)) {
                        choices[id] = choice
                    }
                }
            }
        }
        val out = choices.values.sortedWith(byRank)
        fun finish(p: TransitionPlan) = if (adaptive) protectVoice(balanceAmbient(p, a, b), a, b, opts) else p
        if (!adaptive || out.size <= TOP_PLANS) return out.take(TOP_PLANS).map { finish(it.plan) }

        // В «Другом моменте» три лучших всегда на месте, затем по варианту каждой доступной длины.
        val selected = sortedSetOf(0, 1, 2)
        for (length in listOf(1, 2, 4, 8, 16)) {
            val index = out.indexOfFirst { it.plan.bars == length && it.plan.inAtBar == 0 }
            if (index >= 0) selected.add(index)
        }
        for (i in out.indices) {
            if (selected.size >= TOP_PLANS) break
            selected.add(i)
        }
        return selected.map { finish(out[it].plan) }
    }

    /** `reason` пуст — план ранжирован по выбранному моменту, но не попал ни в один из них. */
    private data class TimingRank(val reason: BlendTimingReason?, val distance: Double)
    private data class RankedPlan(val plan: TransitionPlan, val rank: TimingRank?)

    /** Попал ли план в выбранный момент: не дальше такта A от него (такты A — шаг, ближе не бывает). */
    private const val REQUESTED_SLACK_MS = 1.0

    /** Позиция A (мс записи), с которой просили начать переход при «Начать за N с»; иначе `null`. */
    private fun requestedStartMs(a: BlendAnalysis, opts: PlanOpts): Double? {
        val timing = opts.timing
        if (timing !is BlendTiming.StartBefore || !a.gridStable || !timing.seconds.isFinite() || timing.seconds <= 0) return null
        // Секунды — время воспроизведения: на скорости A они длиннее или короче в записи.
        return min(a.endMs, max(a.startMs, a.endMs - timing.seconds * 1000 * opts.rateA))
    }

    private fun timingRank(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): ((TransitionPlan, Int) -> TimingRank?)? {
        val wanted = requestedStartMs(a, opts)
        if (wanted != null) {
            // Ранжируем по близости к выбранному моменту; если ближайший план не попал в него (не влез в трек),
            // причина — та, что у плана на самом деле (после вокала, до затухания или никакой).
            val tail = tailRank(a, b, opts)
            val bar = barMs(a)
            return { plan, entry ->
                val distance = abs(plan.outMs - wanted)
                if (distance <= bar + REQUESTED_SLACK_MS) TimingRank(BlendTimingReason.REQUESTED_START, distance)
                else TimingRank(tail?.invoke(plan, entry)?.reason, distance)
            }
        }
        if (opts.timing != BlendTiming.Auto) return null
        return tailRank(a, b, opts)
    }

    /** Автоматический момент по хвосту A: после последнего вокала или до затухания. */
    private fun tailRank(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): ((TransitionPlan, Int) -> TimingRank?)? {
        val tail = BlendTailAnalysis.analyze(a, opts.vocalsA)
        if (tail.coda == null && tail.fadeStart == null) return null
        val entries = BlendTailAnalysis.rhythmicEntries(b)
        val bar = barMs(a)
        return rank@{ plan, entry ->
            val vocalEnd = tail.vocalEnd
            if (vocalEnd != null && plan.outMs + plan.inAtBar * bar < vocalEnd.atMs) return@rank null
            val ready = entries.getOrNull(entry) ?: return@rank null
            val ratio = if (plan.sync) plan.beatRatio else (b.bpm * opts.rateB) / (a.bpm * opts.rateA)
            val free = if (plan.inAtBar > 0) 0.0 else plan.bars / 2.0
            if (ready - entry > free * ratio) return@rank null
            val fade = tail.fadeStart
            val last = tail.lastBeat
            if (fade != null && last != null) {
                val transfer = plan.outMs + (if (plan.inAtBar > 0) plan.inAtBar.toDouble() else free) * bar
                if (transfer <= last.atMs && transfer <= fade.atMs && transfer >= fade.atMs - 2 * bar) {
                    return@rank TimingRank(BlendTimingReason.BEFORE_FADE, fade.atMs - transfer)
                }
            }
            val coda = tail.coda
            if (coda != null && plan.outMs >= coda.startMs && plan.endAMs <= coda.endMs) {
                return@rank TimingRank(BlendTimingReason.AFTER_VOCAL, abs(plan.outMs - (coda.startMs + 2 * bar)))
            }
            null
        }
    }

    private data class PlanId(val kind: BlendKind, val atMs: Double, val inMs: Double, val late: Boolean)

    /** Такты A, где он может замолкнуть: от `endMs − cut` до конца файла (или такт за концом музыки). */
    private fun anchorsOf(a: BlendAnalysis, cutMs: Double): List<Int> {
        val from = a.endMs - cutMs
        val to = min(a.durationMs, a.endMs + barMs(a))
        val out = ArrayList<Int>()
        var k = 0
        while (k <= a.bars.energy.size + 1 && barTime(a, k) <= to) {
            if (barTime(a, k) >= from) out.add(k)
            k += 1
        }
        return out
    }

    /** Такты B, с которых он может стартовать: не дальше `startMs + cut` и в пределах музыки. */
    private fun entriesOf(b: BlendAnalysis, cutMs: Double): List<Int> {
        val out = ArrayList<Int>()
        var j = 0
        while (j < b.bars.energy.size && barTime(b, j) <= b.startMs + cutMs) {
            if (barTime(b, j) >= 0) out.add(j)
            j += 1
        }
        return out
    }

    private fun kindOrder(k: BlendKind): Int = k.ordinal

    /** Порядок топа: оценка, потом вид по списку, потом поздний выход из A, потом ранний вход в B. */
    private fun isBetter(x: TransitionPlan, y: TransitionPlan): Boolean {
        if (x.score != y.score) return x.score > y.score
        if (x.kind != y.kind) return kindOrder(x.kind) < kindOrder(y.kind)
        if (x.outMs != y.outMs) return x.outMs > y.outMs
        return x.inMs < y.inMs
    }

    private fun compare(x: TransitionPlan, y: TransitionPlan): Int = when {
        isBetter(x, y) -> -1
        isBetter(y, x) -> 1
        else -> 0
    }
}

/** Всё, что считается один раз на пару треков. */
class BlendPair(val a: BlendAnalysis, val b: BlendAnalysis, val opts: PlanOpts) {
    private val wordsA = BlendArrangement.reliableSpans(opts.vocalsA, a.durationMs)
    private val wordsB = BlendArrangement.reliableSpans(opts.vocalsB, b.durationMs)
    internal val voiceWeight = (if (wordsA.isEmpty()) 0.4 else 1.0) * (if (wordsB.isEmpty()) 0.4 else 1.0)
    internal val voice = BlendArrangement.VoiceContext(
        wordsA.ifEmpty { BlendArrangement.acousticSpans(a) },
        wordsB.ifEmpty { BlendArrangement.acousticSpans(b) },
    )
    val climaxEndBar = BlendSections.climaxEnd(a)
    val lastWordEnd = wordsA.filter { it.role == BlendVocalTiming.Role.MAIN }.maxOfOrNull { it.endMs } ?: 0.0
    val firstWord = wordsB.firstOrNull { it.role == BlendVocalTiming.Role.MAIN }?.startMs
    // Затакт раньше первой сильной доли. Оставляем до слова минимум 250 мс, если они есть, без привязки к ритму.
    // Сохраняем вступление до сетки, не создавая фиктивные тайминги голоса.
    private val pickup = opts.timing == BlendTiming.Auto && b.version >= 2 &&
        BlendPlanner.barTime(b, 0) - b.startMs >= 250.0 * opts.rateB &&
        (0..1).all { (b.bars.mid.getOrNull(it) ?: 0.0) >= 0.62 && (b.bars.energy.getOrNull(it) ?: 0.0) >= 0.25 }
    val vocalPickup = opts.type == BlendType.AUTO &&
        (firstWord?.let { it - BlendPlanner.barTime(b, 0) < 250.0 * opts.rateB } ?: pickup)
    val tempoA: Double = a.bpm * opts.rateA
    val tempoB: Double = b.bpm * opts.rateB
    val beatRatio: Double = BlendPlanner.beatRatioOf(tempoB / tempoA)
    val syncOk: Boolean
    val tempoScore: Double

    /** Длина перехода по настройке, тактов A. */
    val base: Int = BlendPlanner.lengthBars(opts.lengthSec, tempoA)
    val keySync: CamelotMatch
    val keyFree: CamelotMatch
    val keyFixed: CamelotMatch
    val hasLocalKeys = a.bars.localKey != null || b.bars.localKey != null
    val phrasesA: Map<Int, PhraseKind> = a.phrases.associate { it.bar to it.kind }
    val phrasesB: Map<Int, PhraseKind> = b.phrases.associate { it.bar to it.kind }
    val gainDb: Double

    init {
        val diff = abs(tempoB / beatRatio / tempoA - 1)
        val tol = max(0.0, opts.tempoTolPct) / 100
        tempoScore = if (tol > 0) BlendMath.clamp(1 - diff / tol, 0.0, 1.0) else if (diff < 1e-6) 1.0 else 0.0
        syncOk = diff <= tol + 1e-9 && a.gridStable && b.gridStable
        val driftA = drift(opts.linkedA, opts.rateA)
        // в синке B играет со скоростью, при которой его доли совпадают с долями A
        val syncRateB = (tempoA * beatRatio) / b.bpm
        fun match(rateB: Double, allow: Boolean): CamelotMatch =
            BlendCamelot.keyMatch(a.key, b.key, driftA = driftA, driftB = drift(opts.linkedB, rateB), allowShift = allow)
        keySync = match(syncRateB, opts.keyShift)
        keyFree = match(opts.rateB, opts.keyShift)
        keyFixed = match(opts.rateB, false)
        val silent = a.loudness <= BlendPlanner.SILENT_LUFS || b.loudness <= BlendPlanner.SILENT_LUFS
        val maxGain = BlendPlanner.MAX_GAIN_DB
        gainDb = if (silent) 0.0 else BlendMath.round(BlendMath.clamp(a.loudness - b.loudness, -maxGain, maxGain), 1)
    }

    /** Сдвиг допустим только при согласии локальных и глобальных оценок на обеих деках. */
    internal fun localMatch(keyA: Int?, keyB: Int?, sync: Boolean): CamelotMatch {
        val rateB = if (sync) tempoA * beatRatio / b.bpm else opts.rateB
        return BlendCamelot.keyMatch(
            keyA, keyB, driftA = drift(opts.linkedA, opts.rateA), driftB = drift(opts.linkedB, rateB),
            allowShift = opts.keyShift && a.key == keyA && b.key == keyB,
        )
    }

    private fun drift(linked: Boolean, rate: Double): Double =
        if (linked && rate > 0) 12 * (ln(rate) / ln(2.0)) else 0.0
}
