package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

// Оценка одной тройки «якорь A · вход B · вид» (docs/BLEND.md §7.2, §7.5) — порт
// `ios/Sonar/Core/Blend/BlendPlanner+Score.swift` ↔ `evaluate` и соседей из `windows/src/player/blend/planner.ts`;
// менять во всех местах и в тестах.

/** Сколько тактов идёт переход, сколько тактов A до якоря и на каком такте стартует B. */
data class PlanShape(val bars: Int, val lead: Int, val inAtBar: Int)

/** Что известно о паре в этой точке — по этому вид получает бонус (§7.5). */
data class BlendFacts(
    val syncOk: Boolean,
    val clash: Boolean,
    val calm: Boolean,
    val loud: Boolean,
    val outroA: Boolean,
    val introB: Boolean,
    val dropB: Boolean,
    val spectrumGap: Boolean,
)

/** Форма вида при длине `base` тактов: все виды растут с настройкой длины. */
fun BlendPlanner.shapeOf(kind: BlendKind, base: Int): PlanShape =
    when (kind) {
        BlendKind.ECHO -> {
            // эхо набирается `lead` тактов до «раз», хвост — половина длины
            val lead = if (base >= ECHO_LEAD_LONG_FROM) 2 else 1
            PlanShape(lead + max(MIN_BARS, BlendMath.jsRoundInt(base.toDouble() / 2)), lead, lead)
        }
        BlendKind.DROP -> {
            val bars = max(MIN_BARS, ceil(base.toDouble() / 2).toInt())
            PlanShape(bars, bars, bars)
        }
        BlendKind.SMOOTH -> {
            val bars = min(MAX_BARS, base * SMOOTH_FACTOR)
            PlanShape(bars, bars, 0)
        }
        BlendKind.BASS, BlendKind.FILTER -> PlanShape(base, base, 0)
    }

/** Среднее `xs[from until to]`; за краем массива — нули, отрицательные индексы не считаются. */
fun BlendPlanner.mean(xs: List<Double>, from: Int, to: Int): Double {
    val lo = max(0, from)
    if (to <= lo) return 0.0
    var sum = 0.0
    for (i in lo until to) sum += if (i < xs.size) xs[i] else 0.0
    return sum / (to - lo).toDouble()
}

fun BlendPlanner.startScore(phrases: Map<Int, PhraseKind>, bar: Int): Double {
    if (phrases[bar] == PhraseKind.OUTRO) return 1.0
    if (phrases[bar] != null) return 0.8
    return if (bar % 4 == 0) 0.4 else 0.1
}

fun BlendPlanner.endScore(phrases: Map<Int, PhraseKind>, nBars: Int, bar: Int): Double {
    // замолкнуть к концу музыки или прямо перед аутро (аутро срезаем — для этого и «Можно срезать»)
    if (bar == nBars || phrases[bar] == PhraseKind.OUTRO) return 1.0
    if (bar > nBars) return 0.6
    if (phrases[bar] != null) return 0.9
    return if (bar % 4 == 0) 0.4 else 0.1
}

fun BlendPlanner.inScore(phrases: Map<Int, PhraseKind>, bar: Int, kind: BlendKind): Double {
    val at = phrases[bar]
    val perfect = if (kind == BlendKind.DROP) at == PhraseKind.DROP else (bar == 0 || at == PhraseKind.INTRO)
    if (perfect) return 1.0
    if (at != null) return 0.8
    return if (bar % 4 == 0) 0.4 else 0.1
}

/** Вид фразы, в которой лежит такт. */
fun BlendPlanner.phraseAt(t: BlendAnalysis, bar: Int): PhraseKind? {
    var kind: PhraseKind? = null
    for (p in t.phrases) if (p.bar <= bar) kind = p.kind
    return kind
}

/** Насколько вид подходит паре (§7.5): не правило, а бонус. */
fun BlendPlanner.kindFit(kind: BlendKind, f: BlendFacts): Double {
    val fit = when (kind) {
        // эхо — для несовместимых тональностей; просто разный темп мягче проходит фильтром
        BlendKind.ECHO -> if (f.clash) 1.0 else 0.3
        BlendKind.SMOOTH -> if (f.calm) 1.0 else 0.4
        BlendKind.BASS -> if (f.outroA && f.introB) 1.0 else 0.5
        BlendKind.DROP -> if (f.dropB) (if (f.loud) 1.0 else 0.6) else 0.1
        // без синка фильтр — самый мягкий: сетки расходятся, но басы и верх не дерутся
        BlendKind.FILTER -> if (f.syncOk) (if (f.spectrumGap) 1.0 else 0.5) else 0.7
    }
    return if (kind in overlapKinds && f.clash) fit * CLASH_FIT else fit
}

class KeyTerm(val term: Double, val match: CamelotMatch)

fun BlendPlanner.keyFor(p: BlendPair, kind: BlendKind, sync: Boolean, out: Int, entry: Int, bars: Int): KeyTerm {
    if (kind !in overlapKinds) {
        // наложения нет или оно — хвост эха: тон не сдвигаем, а несовместимость почти не слышна
        return KeyTerm(max(0.5, p.keyFixed.score), p.keyFixed.copy(shift = 0.0))
    }
    val match = if (p.hasLocalKeys) {
        val ratio = if (sync) p.beatRatio else p.tempoB / p.tempoA
        val barsB = max(1, ceil(bars * ratio).toInt())
        val keyA = BlendLocalKey.overlapKey(p.a.bars, out, bars)
        val keyB = BlendLocalKey.overlapKey(p.b.bars, entry, barsB)
        p.localMatch(keyA, keyB, sync)
    } else if (sync) p.keySync else p.keyFree
    return KeyTerm(match.score, match)
}

fun BlendPlanner.evaluate(p: BlendPair, kind: BlendKind, anchor: Int, entry: Int, length: Int? = null): TransitionPlan? {
    val a = p.a
    val b = p.b
    var shape = if (length == null) shapeOf(kind, p.base) else PlanShape(length, length, 0)
    val outBar = anchor - shape.lead
    val outMs = barTime(a, outBar)
    if (outBar < 0 || outMs < a.startMs) return null
    // где A замолкает на самом деле: у «Эха» сухой A ещё гаснет полтакта после «раз»
    val silentMs = barTime(a, anchor) + (if (kind == BlendKind.ECHO) ECHO_DRY_FADE_BARS * barMs(a) else 0.0)
    if (silentMs > a.durationMs - END_SAFE_MS) return null
    if (p.vocalPickup && kind != BlendKind.FILTER) return null
    val syncOk = !p.vocalPickup && p.syncOk && BlendPulse.localSync(a.bars, b.bars, outBar, entry, shape.bars, p.beatRatio)
    if (!syncOk && p.opts.type == BlendType.AUTO && (kind == BlendKind.BASS || kind == BlendKind.DROP)) return null
    val sync = kind != BlendKind.ECHO && syncOk
    val nA = a.bars.energy.size
    val overlapB = max(1, BlendMath.jsRound(shape.bars.toDouble() * p.beatRatio).toInt())
    val energyA = mean(a.bars.energy, anchor - EDGE_BARS, anchor)
    val energyB = mean(b.bars.energy, entry, entry + EDGE_BARS)
    val midA = mean(a.bars.mid, outBar, anchor)
    val midB = mean(b.bars.mid, entry, entry + overlapB)
    val endAMs = barTime(a, anchor)
    val inMs = if (p.vocalPickup) max(0.0, min(b.startMs, (p.firstWord ?: b.startMs) - 250.0 * p.opts.rateB)) else barTime(b, entry)
    val auto = p.opts.type == BlendType.AUTO && p.opts.timing == BlendTiming.Auto
    // При позднем возврате к CutLimit первое слово всё ещё нельзя срезать.
    if (p.opts.type == BlendType.AUTO && p.firstWord != null && inMs > p.firstWord) return null
    val tight = p.vocalPickup || (auto && !sync && BlendArrangement.denseAt(a, anchor - 2) && BlendArrangement.denseAt(b, entry))
    if (tight && kind == BlendKind.FILTER) shape = shape.copy(inAtBar = shape.bars - 1)
    val together = shape.bars - shape.inAtBar
    val ratio = if (sync) p.beatRatio else p.tempoB / p.tempoA
    // После дропа B должен выдержать ещё два такта хвоста A.
    val usedB = (if (kind == BlendKind.DROP) 2 else together) * ratio * barMs(b)
    if (inMs + usedB > b.durationMs - END_SAFE_MS) return null
    if (!BlendTailAnalysis.fitsMaterial(a, b, outMs, endAMs, inMs, usedB, auto)) return null
    val key = keyFor(p, kind, sync, outBar + shape.inAtBar, entry, together)
    val cutOutMs = max(0.0, a.endMs - endAMs)
    val cutInMs = max(0.0, inMs - b.startMs)
    val cutMs = maxOf(0.0, p.opts.cutSec.takeIf(Double::isFinite) ?: 0.0) * 1000
    // у бас-свапа B входит тихо, а слышно, где меняются басы: свап на начале фразы B (лучше всего — на дропе)
    // ценится не меньше входа на интро
    val inPhrase = if (kind == BlendKind.BASS) {
        max(
            inScore(p.phrasesB, entry, kind),
            inScore(p.phrasesB, entry + BlendMath.jsRoundInt(shape.bars.toDouble() / 2 * p.beatRatio), BlendKind.DROP),
        )
    } else {
        inScore(p.phrasesB, entry, kind)
    }
    val phraseA = if (shape.inAtBar == 0) {
        (startScore(p.phrasesA, outBar) + endScore(p.phrasesA, nA, anchor)) / 2
    } else {
        endScore(p.phrasesA, nA, anchor)
    }
    val lowGap = abs(mean(a.bars.low, outBar, anchor) - mean(b.bars.low, entry, entry + overlapB))
    val facts = BlendFacts(
        syncOk = syncOk,
        clash = if (p.hasLocalKeys) key.match.clash else p.keySync.clash,
        calm = energyA < CALM && energyB < CALM,
        loud = energyA > LOUD,
        outroA = phraseAt(a, outBar) == PhraseKind.OUTRO,
        introB = entry == 0 || phraseAt(b, entry) == PhraseKind.INTRO,
        dropB = p.phrasesB[entry] == PhraseKind.DROP,
        spectrumGap = lowGap > SPECTRUM_GAP,
    )
    val rating = BlendMath.clamp(p.opts.ratings[kind] ?: 0.0, -1.0, 1.0)
    val parts = mutableMapOf(
        ScorePart.TEMPO to if (p.syncOk && !syncOk) 0.0 else p.tempoScore,
        ScorePart.KEY to key.term,
        ScorePart.ENERGY to 1 - abs(energyA - energyB),
        ScorePart.PHRASES to (phraseA + inPhrase) / 2,
        // за пределом «Можно срезать» A бывает только при «Начать за N с»: там срез не штрафуется ниже нуля
        ScorePart.CUT to (if (cutMs > 0) max(0.0, 1 - (cutOutMs + cutInMs) / (2 * cutMs)) else 1.0),
        ScorePart.VOCAL to (if (kind in overlapKinds) 1 - BlendMath.clamp((min(midA, midB) - VOCAL_FROM) * 2, 0.0, 1.0) else 1.0),
        ScorePart.FIT to kindFit(kind, facts),
        ScorePart.RATING to 1 + min(0.0, rating),
    )
    if (auto) {
        parts[ScorePart.CUT] = if (p.lastWordEnd > endAMs) 0.0
            else parts.getValue(ScorePart.CUT) * (if (anchor < p.climaxEndBar) 0.15
                else BlendSections.cutFactor(a.sections, anchor, nA))
    }
    if (length != null) {
        val closes = anchor in p.phrasesA || anchor == nA
        val boundaryB = entry + shape.bars * p.beatRatio
        if (sync && closes && outBar in p.phrasesA && entry in p.phrasesB &&
            boundaryB % 1.0 == 0.0 && boundaryB.toInt() in p.phrasesB) parts[ScorePart.PHRASES] = 1.0
        val speech = p.lastWordEnd > outMs && p.firstWord != null && p.firstWord < inMs + usedB
        val scale = when {
            p.opts.lengthSec <= 6 -> 0.5
            p.opts.lengthSec >= 16 -> 2.0
            else -> 1.0
        }
        val whole = sync && closes && p.phrasesA[outBar] == PhraseKind.OUTRO &&
            p.phrasesB[entry] == PhraseKind.INTRO && boundaryB % 1.0 == 0.0 && boundaryB.toInt() in p.phrasesB
        val target = when {
            speech -> 2 * scale
            facts.calm -> if (whole) shape.bars.toDouble() else 8 * scale
            else -> p.base.toDouble()
        }
        val fit = 1 / (1 + abs(log2(shape.bars / target)))
        val baseFit = parts.getValue(ScorePart.FIT) * (if (facts.calm && kind == BlendKind.BASS) 0.6 else 1.0)
        parts[ScorePart.FIT] = baseFit * 0.45 + fit * 0.55
    }
    if (tight && kind == BlendKind.FILTER) parts[ScorePart.FIT] = 1.0
    if (tight && kind == BlendKind.SMOOTH) parts[ScorePart.FIT] = 0.0
    val end = (p.lastWordEnd - outMs) / barMs(a)
    val word = p.firstWord?.let { (it - inMs) / (ratio * barMs(b)) } ?: Double.POSITIVE_INFINITY
    val phrase = auto && kind == BlendKind.SMOOTH && shape.bars >= 2 &&
        end >= 0.25 && end + 0.25 <= minOf(shape.bars.toDouble(), word)
    val pause = auto && kind == BlendKind.DROP && sync && facts.dropB && anchor >= 2 &&
        anchor <= a.bars.energy.size && entry < b.bars.energy.size && entry < b.bars.onsets.size &&
        a.bars.energy[anchor - 1] <= 0.08 && a.bars.energy[anchor - 2] >= 0.35 &&
        b.bars.energy[entry] >= 0.55 && b.bars.onsets[entry] >= 0.45 && p.lastWordEnd <= endAMs - barMs(a)
    val result = TransitionPlan(
        phraseEndBar = if (phrase) end else null,
        naturalBreak = if (pause) true else null,
        kind = kind,
        sync = sync,
        bars = shape.bars,
        outMs = BlendMath.round(outMs, 1),
        endAMs = BlendMath.round(endAMs, 1),
        inMs = BlendMath.round(inMs, 1),
        inAtBar = shape.inAtBar,
        tempoA = BlendMath.round(p.tempoA, 2),
        tempoB = BlendMath.round(p.tempoB, 2),
        beatRatio = p.beatRatio,
        shift = key.match.shift,
        gainDb = p.gainDb,
        cutOutMs = BlendMath.jsRound(cutOutMs),
        cutInMs = BlendMath.jsRound(cutInMs),
        score = 0.0,
        parts = parts,
        vocalPickup = if (p.vocalPickup) true else null,
        bassSwapBar = if (auto && sync && kind == BlendKind.BASS) {
            BlendArrangement.bassTransfer(a, b, outBar, entry, shape.bars, p.beatRatio)
        } else null,
    )
    if (auto && p.voice.a.isNotEmpty() && p.voice.b.isNotEmpty()) {
        val conflict = BlendArrangement.vocalOverlap(result, p.voice, barMs(a), barMs(b), p.opts.heldTempo)
        parts[ScorePart.VOCAL] = 1 - p.voiceWeight * (1 - 1 / (1 + 2 * conflict))
    }
    val total = ScorePart.entries.sumOf { it.weight * parts.getValue(it) }
    return result.copy(score = BlendMath.round(total / weightSum, 4))
}
