import Foundation

// Оценка одной тройки «якорь A · вход B · вид» (docs/BLEND.md §7.2, §7.5) — порт `evaluate` и соседей из
// `windows/src/player/blend/planner.ts`, менять — в обоих местах и в тестах.

extension BlendPlanner {
    /// Сколько тактов идёт переход, сколько тактов A до якоря и на каком такте стартует B.
    struct PlanShape {
        var bars: Int
        var lead: Int
        var inAtBar: Int
    }

    /// Что известно о паре в этой точке — по этому вид получает бонус (§7.5).
    struct Facts {
        var syncOk: Bool
        var clash: Bool
        var calm: Bool
        var loud: Bool
        var outroA: Bool
        var introB: Bool
        var dropB: Bool
        var spectrumGap: Bool
    }

    /// Форма вида при длине `base` тактов: все виды растут с настройкой длины.
    static func shapeOf(_ kind: BlendKind, base: Int) -> PlanShape {
        switch kind {
        case .echo:
            // эхо набирается `lead` тактов до «раз», хвост — половина длины
            let lead = base >= echoLeadLongFrom ? 2 : 1
            return PlanShape(bars: lead + max(minBars, BlendMath.jsRoundInt(Double(base) / 2)), lead: lead, inAtBar: lead)
        case .drop:
            let bars = max(minBars, Int((Double(base) / 2).rounded(.up)))
            return PlanShape(bars: bars, lead: bars, inAtBar: bars)
        case .smooth:
            let bars = min(maxBars, base * smoothFactor)
            return PlanShape(bars: bars, lead: bars, inAtBar: 0)
        case .bass, .filter: return PlanShape(bars: base, lead: base, inAtBar: 0)
        }
    }

    /// Среднее `xs[from..<to]`; за краем массива — нули, отрицательные индексы не считаются.
    static func mean(_ xs: [Double], _ from: Int, _ to: Int) -> Double {
        let lo = max(0, from)
        guard to > lo else { return 0 }
        let sum = (lo..<to).reduce(0.0) { $0 + ($1 < xs.count ? xs[$1] : 0) }
        return sum / Double(to - lo)
    }

    static func startScore(_ phrases: [Int: PhraseKind], _ bar: Int) -> Double {
        if phrases[bar] == .outro { return 1 }
        if phrases[bar] != nil { return 0.8 }
        return bar % 4 == 0 ? 0.4 : 0.1
    }

    static func endScore(_ phrases: [Int: PhraseKind], nBars: Int, _ bar: Int) -> Double {
        // замолкнуть к концу музыки или прямо перед аутро (аутро срезаем — для этого и «Можно срезать»)
        if bar == nBars || phrases[bar] == .outro { return 1 }
        if bar > nBars { return 0.6 }
        if phrases[bar] != nil { return 0.9 }
        return bar % 4 == 0 ? 0.4 : 0.1
    }

    static func inScore(_ phrases: [Int: PhraseKind], _ bar: Int, kind: BlendKind) -> Double {
        let at = phrases[bar]
        let perfect = kind == .drop ? at == .drop : (bar == 0 || at == .intro)
        if perfect { return 1 }
        if at != nil { return 0.8 }
        return bar % 4 == 0 ? 0.4 : 0.1
    }

    /// Вид фразы, в которой лежит такт.
    static func phraseAt(_ t: BlendAnalysis, _ bar: Int) -> PhraseKind? {
        t.phrases.reduce(nil) { kind, p in p.bar <= bar ? p.kind : kind }
    }

    /// Насколько вид подходит паре (§7.5): не правило, а бонус.
    static func kindFit(_ kind: BlendKind, _ f: Facts) -> Double {
        let fit: Double
        switch kind {
        // эхо — для несовместимых тональностей; просто разный темп мягче проходит фильтром
        case .echo: fit = f.clash ? 1 : 0.3
        case .smooth: fit = f.calm ? 1 : 0.4
        case .bass: fit = f.outroA && f.introB ? 1 : 0.5
        case .drop: fit = f.dropB ? (f.loud ? 1 : 0.6) : 0.1
        // без синка фильтр — самый мягкий: сетки расходятся, но басы и верх не дерутся
        case .filter: fit = f.syncOk ? (f.spectrumGap ? 1 : 0.5) : 0.7
        }
        return overlapKinds.contains(kind) && f.clash ? fit * clashFit : fit
    }

    static func keyFor(_ p: BlendPair, _ kind: BlendKind, sync: Bool, out: Int, entry: Int,
                       barsA: Int, barsB: Int) -> (term: Double, match: CamelotMatch) {
        if !overlapKinds.contains(kind) {
            // наложения нет или оно — хвост эха: тон не сдвигаем, а несовместимость почти не слышна
            var fixed = p.keyFixed
            fixed.shift = 0
            return (max(0.5, p.keyFixed.score), fixed)
        }
        if p.a.bars.localKey != nil || p.b.bars.localKey != nil {
            let keyA = BlendKey.overlapKey(p.a.bars, first: out, count: barsA)
            let keyB = BlendKey.overlapKey(p.b.bars, first: entry, count: barsB)
            let rateB = sync ? p.tempoA * p.beatRatio / p.b.bpm : p.opts.rateB
            let match = BlendCamelot.keyMatch(
                keyA, keyB,
                driftA: BlendPair.drift(p.opts.linkedA, p.opts.rateA),
                driftB: BlendPair.drift(p.opts.linkedB, rateB),
                allowShift: p.opts.keyShift && p.a.key == keyA && p.b.key == keyB
            )
            return (match.score, match)
        }
        let match = sync ? p.keySync : p.keyFree
        return (match.score, match)
    }

    static func evaluate(_ p: BlendPair, kind: BlendKind, anchor: Int, entry: Int,
                         length: Int?, voiceCurves: inout [VocalShape: BlendCurves]) -> TransitionPlan? {
        let a = p.a
        let b = p.b
        var shape = length.map { PlanShape(bars: $0, lead: $0, inAtBar: 0) } ?? shapeOf(kind, base: p.base)
        let outBar = anchor - shape.lead
        let outMs = barTime(a, outBar)
        if outBar < 0 || outMs < a.startMs { return nil }
        // где A замолкает на самом деле: у «Эха» сухой A ещё гаснет полтакта после «раз»
        let silentMs = barTime(a, anchor) + (kind == .echo ? echoDryFadeBars * barMs(a) : 0)
        if silentMs > a.durationMs - endSafeMs { return nil }
        if p.vocalPickup && kind != .filter { return nil }
        let syncOk = !p.vocalPickup && p.syncOk && BlendPulse.localSync(a.bars, b.bars, out: outBar, entry: entry,
                                                     bars: shape.bars, ratio: p.beatRatio)
        if !syncOk, p.opts.type == .auto, kind == .bass || kind == .drop { return nil }
        let sync = kind != .echo && syncOk
        let nA = a.bars.energy.count
        let overlapB = max(1, Int(BlendMath.jsRound(Double(shape.bars) * p.beatRatio)))
        let energyA = mean(a.bars.energy, anchor - edgeBars, anchor)
        let energyB = mean(b.bars.energy, entry, entry + edgeBars)
        let midA = mean(a.bars.mid, outBar, anchor)
        let midB = mean(b.bars.mid, entry, entry + overlapB)
        let endAMs = barTime(a, anchor)
        let inMs = p.vocalPickup ? max(0, min(b.startMs, (p.firstWord ?? b.startMs) - 250 * p.opts.rateB)) : barTime(b, entry)
        let automatic = p.opts.type == .auto && p.opts.timing == .auto
        if p.opts.type == .auto, let first = p.firstWord, inMs > first { return nil }
        let tight = p.vocalPickup || (automatic && !sync && denseAt(a, anchor - 2) && denseAt(b, entry))
        if tight && kind == .filter { shape.inAtBar = shape.bars - 1 }
        // Для плотного фильтра B звучит лишь с последнего такта. Проверяем только слышимое наложение.
        let keyBarsA = shape.bars - shape.inAtBar
        // При синхронизации B движется по общим долям. У дропа два такта B звучат поверх хвоста A.
        let ratio = sync ? p.beatRatio : p.tempoB / p.tempoA
        let usedB = Double(kind == .drop ? 2 : keyBarsA) * ratio * barMs(b)
        guard inMs + usedB <= b.durationMs - endSafeMs else { return nil }
        guard BlendTailAnalysis.fitsMaterial(a, b, outMs: outMs, endAMs: endAMs, inMs: inMs,
                                             usedB: usedB, automatic: automatic) else { return nil }
        let spanB = ceil(Double(keyBarsA) * ratio)
        guard let keyBarsB = Int(exactly: max(1, spanB)) else { return nil }
        let key = keyFor(p, kind, sync: sync, out: outBar + shape.inAtBar, entry: entry,
                         barsA: keyBarsA, barsB: keyBarsB)
        let cutOutMs = max(0, a.endMs - endAMs)
        let cutInMs = max(0, inMs - b.startMs)
        let cutMs = max(0, p.opts.cutSec.isFinite ? p.opts.cutSec : 0) * 1000
        // у бас-свапа B входит тихо, а слышно, где меняются басы: свап на начале фразы B (лучше всего — на дропе)
        // ценится не меньше входа на интро
        let inPhrase = kind == .bass
            ? max(
                inScore(p.phrasesB, entry, kind: kind),
                inScore(p.phrasesB, entry + BlendMath.jsRoundInt(Double(shape.bars) / 2 * p.beatRatio), kind: .drop)
            )
            : inScore(p.phrasesB, entry, kind: kind)
        let phraseA = shape.inAtBar == 0
            ? (startScore(p.phrasesA, outBar) + endScore(p.phrasesA, nBars: nA, anchor)) / 2
            : endScore(p.phrasesA, nBars: nA, anchor)
        let lowGap = abs(mean(a.bars.low, outBar, anchor) - mean(b.bars.low, entry, entry + overlapB))
        let facts = Facts(
            syncOk: syncOk,
            clash: a.bars.localKey != nil || b.bars.localKey != nil ? key.match.clash : p.keySync.clash,
            calm: energyA < calm && energyB < calm,
            loud: energyA > loud,
            outroA: phraseAt(a, outBar) == .outro,
            introB: entry == 0 || phraseAt(b, entry) == .intro,
            dropB: p.phrasesB[entry] == .drop,
            spectrumGap: lowGap > spectrumGap
        )
        let rating = BlendMath.clamp(p.opts.ratings[kind] ?? 0, -1, 1)
        var parts: [ScorePart: Double] = [
            .tempo: p.syncOk && !syncOk ? 0 : p.tempoScore,
            .key: key.term,
            .energy: 1 - abs(energyA - energyB),
            .phrases: (phraseA + inPhrase) / 2,
            // за пределом «Можно срезать» A бывает только при «Начать за N с»: там срез не штрафуется ниже нуля
            .cut: cutMs > 0 ? max(0, 1 - (cutOutMs + cutInMs) / (2 * cutMs)) : 1,
            .vocal: overlapKinds.contains(kind) ? 1 - BlendMath.clamp((min(midA, midB) - vocalFrom) * 2, 0, 1) : 1,
            .fit: kindFit(kind, facts),
            .rating: 1 + min(0, rating),
        ]
        if automatic {
            let factor = anchor < p.climaxEndBar ? 0.15 : BlendSections.cutFactor(a.sections, anchor: anchor, end: nA)
            parts[.cut] = p.lastWordEnd > endAMs ? 0 : (parts[.cut] ?? 0) * factor
        }
        if length != nil {
            // Обе границы фразы должны совпасть на общей сетке, включая половинный темп.
            if sync, p.phrasesA[anchor] != nil || anchor == nA, p.phrasesA[outBar] != nil,
               p.phrasesB[entry] != nil, let end = Int(exactly: Double(entry) + Double(shape.bars) * p.beatRatio),
               p.phrasesB[end] != nil {
                parts[.phrases] = 1
            }
            let speech = p.lastWordEnd > outMs && (p.firstWord.map { $0 < inMs + usedB } ?? false)
            let scale = p.opts.lengthSec <= 6 ? 0.5 : p.opts.lengthSec >= 16 ? 2.0 : 1.0
            let boundary = Int(exactly: Double(entry) + Double(shape.bars) * p.beatRatio)
            let whole = sync && (p.phrasesA[anchor] != nil || anchor == nA) &&
                p.phrasesA[outBar] == .outro && p.phrasesB[entry] == .intro &&
                boundary.flatMap { p.phrasesB[$0] } != nil
            let calmLength = whole ? Double(shape.bars) : 8 * scale
            let target = speech ? 2 * scale : facts.calm ? calmLength : Double(p.base)
            let fit = 1 / (1 + abs(log2(Double(shape.bars) / target)))
            let kindFit = (parts[.fit] ?? 0) * (facts.calm && kind == .bass ? 0.6 : 1)
            parts[.fit] = kindFit * 0.45 + fit * 0.55
        }
        if tight && kind == .filter { parts[.fit] = 1 }
        if tight && kind == .smooth { parts[.fit] = 0 }
        var result = TransitionPlan(
            kind: kind,
            sync: sync,
            bars: shape.bars,
            outMs: BlendMath.round(outMs, 1),
            endAMs: BlendMath.round(endAMs, 1),
            inMs: BlendMath.round(inMs, 1),
            inAtBar: shape.inAtBar,
            tempoA: BlendMath.round(p.tempoA, 2),
            tempoB: BlendMath.round(p.tempoB, 2),
            beatRatio: p.beatRatio,
            shift: key.match.shift,
            gainDb: p.gainDb,
            cutOutMs: BlendMath.jsRound(cutOutMs),
            cutInMs: BlendMath.jsRound(cutInMs),
            score: 0, parts: parts
        )
        if automatic && sync && kind == .bass {
            result.bassSwapBar = bassTransfer(a, b, out: outBar, entry: entry, bars: shape.bars, ratio: p.beatRatio)
        }
        if p.vocalPickup { result.vocalPickup = true }
        if automatic && kind == .smooth && shape.bars >= 2 && p.lastWordEnd > outMs {
            let end = (p.lastWordEnd - outMs) / barMs(a)
            let word = p.firstWord.map { ($0 - inMs) / (ratio * barMs(b)) } ?? Double.infinity
            if end >= 0.25 && end + 0.25 <= min(Double(shape.bars), word) { result.phraseEndBar = end }
        }
        if automatic && kind == .drop && sync && facts.dropB && anchor >= 2 &&
            anchor <= a.bars.energy.count && entry < b.bars.energy.count && entry < b.bars.onsets.count &&
            a.bars.energy[anchor - 1] <= 0.08 && a.bars.energy[anchor - 2] >= 0.35 &&
            b.bars.energy[entry] >= 0.55 && b.bars.onsets[entry] >= 0.45 && p.lastWordEnd <= endAMs - barMs(a) {
            result.naturalBreak = true
        }
        if automatic && !p.voiceA.spans.isEmpty && !p.voiceB.spans.isEmpty {
            let conflict = vocalOverlap(result, p, cache: &voiceCurves)
            result.parts[.vocal] = 1 - p.voiceWeight * (1 - 1 / (1 + 2 * conflict))
        }
        let total = ScorePart.allCases.reduce(0.0) { $0 + $1.weight * (result.parts[$1] ?? 0) }
        result.score = BlendMath.round(total / weightSum, 4)
        return result
    }
}

// Зеркало windows/src/player/blend/arrangement.ts. Для карты v1 доступны только целые такты.
extension BlendPlanner {
    /// Середина может быть инструментом. Только вес в оценке, границы слов по ней не режем.
    static func acousticSpans(_ t: BlendAnalysis) -> [BlendVocalTiming.Span] {
        let b = t.bars
        guard t.version >= 2, t.beatMs > 0 else { return [] }
        let n = min(b.mid.count, b.energy.count, b.low.count, b.onsets.count)
        var first = 0
        var spans: [BlendVocalTiming.Span] = []
        for i in 0...n {
            if i < n && b.mid[i] >= 0.62 && b.energy[i] >= 0.25 &&
                b.mid[i] >= b.low[i] + 0.12 && b.onsets[i] <= 0.82 { continue }
            if i - first >= 2 {
                let start = max(0, t.startMs, barTime(t, first))
                let end = min(t.durationMs, t.endMs, barTime(t, i))
                if end > start { spans.append(.init(startMs: start, endMs: end, role: .main)) }
            }
            first = i + 1
        }
        return spans
    }

    static func reliableSpans(_ cues: BlendVocalTiming?, duration: Double) -> [BlendVocalTiming.Span] {
        guard let cues, (0.75...1).contains(cues.confidence) else { return [] }
        return cues.spans.filter { $0.startMs >= 0 && $0.startMs < $0.endMs && $0.endMs <= duration }
            .sorted { $0.startMs < $1.startMs }
    }

    /// Начала реплик отсортированы, но короткий бэк может закончиться раньше длинного основного голоса.
    struct SpanIndex {
        let spans: [BlendVocalTiming.Span]
        private let ends: [Double]

        init(_ spans: [BlendVocalTiming.Span]) {
            self.spans = spans
            var latest = 0.0
            ends = spans.map {
                latest = max(latest, $0.endMs)
                return latest
            }
        }

        func firstUnfinished(at ms: Double) -> Int {
            var lo = 0
            var hi = ends.count
            while lo < hi {
                let mid = (lo + hi) / 2
                if ends[mid] <= ms { lo = mid + 1 }
                else { hi = mid }
            }
            return lo
        }
    }

    /// Только для перебора одной пары, у которой темп A и частота дискретизации постоянны.
    struct VocalShape: Hashable {
        let kind: BlendKind
        let bars: Int
        let join: Int
        let swap: Double?
        let vocalPickup: Bool
        let phraseEndBar: Double?
    }

    static func vocalOverlap(_ plan: TransitionPlan, _ pair: BlendPair) -> Double {
        var cache = [VocalShape: BlendCurves]()
        return vocalOverlap(plan, pair, cache: &cache)
    }

    /// Секунды наложения с весом реальных кривых громкости, включая поправку уровня между треками.
    private static func vocalOverlap(_ plan: TransitionPlan, _ pair: BlendPair,
                                     cache: inout [VocalShape: BlendCurves]) -> Double {
        let join = Double(plan.inAtBar)
        let until = plan.kind == .echo ? join + echoDryFadeBars : Double(plan.bars)
        guard join < until, plan.tempoA > 0, plan.tempoB > 0 else { return 0 }
        let barA = barMs(pair.a)
        let ratio = plan.sync ? plan.beatRatio : plan.tempoB / plan.tempoA
        let spanB = ratio * barMs(pair.b)
        func timeB(_ bar: Double) -> Double { plan.inMs + (bar - join) * spanB }
        let a = pair.voiceA.spans
        let b = pair.voiceB.spans
        let ai = pair.voiceA.firstUnfinished(at: plan.outMs + join * barA)
        var first = pair.voiceB.firstUnfinished(at: plan.inMs)
        guard ai < a.count, first < b.count, a[ai].startMs < plan.outMs + until * barA,
              b[first].startMs < timeB(until) else { return 0 }
        let id = VocalShape(kind: plan.kind, bars: plan.bars, join: plan.inAtBar,
                            swap: plan.bassSwapBar, vocalPickup: plan.vocalPickup == true, phraseEndBar: plan.phraseEndBar)
        let curves: BlendCurves
        if let previous = cache[id] {
            curves = previous
        } else {
            curves = BlendMix.curvesFor(plan, nyquist: 24_000)
            cache[id] = curves
        }
        // Пересечение начинается не раньше нулевого такта. Берём обе кривые громкости один раз
        // и применяем тот же trim, что в BlendTimeline.deckValue, без поиска ручки на каждом шаге.
        let gain = pow(10, plan.gainDb / 20)
        let aGain = curves.a[.gain], bGain = curves.b[.gain]
        func level(_ keys: [BlendCurveKey]?, _ side: BlendSide, _ bar: Double) -> Double {
            let value = BlendMix.valueAt(keys, rest: curves.rest.gain, bar: bar)
            return value * BlendTimeline.trim(curves, side: side, bar: bar, gainMul: gain)
        }
        var seconds = 0.0
        for left in a[ai...] {
            let start = max(join, (left.startMs - plan.outMs) / barA)
            if start >= until { break }
            let end = min(until, (left.endMs - plan.outMs) / barA)
            guard start < end else { continue }
            let fromB = timeB(start), toB = timeB(end)
            while first < b.count && b[first].endMs <= fromB { first += 1 }
            for right in b[first...] {
                if right.startMs >= toB { break }
                if right.endMs <= fromB { continue }
                var from = max(start, join + (right.startMs - plan.inMs) / spanB)
                let hi = min(end, join + (right.endMs - plan.inMs) / spanB)
                let weight = (left.role == .main ? 1.0 : 0.25) * (right.role == .main ? 1.0 : 0.25)
                while from < hi {
                    let width = min(0.125, hi - from)
                    let at = from + width / 2
                    let levelA = level(aGain, .a, at)
                    let levelB = level(bGain, .b, at)
                    let tempo = pair.opts.heldTempo ? plan.tempoA : (BlendMix.tempoAt(plan, bar: at) ?? plan.tempoA)
                    seconds += width * 240 / tempo * (levelA * levelB) * weight
                    from += 0.125
                }
            }
        }
        return seconds
    }

    private static func denseAt(_ track: BlendAnalysis, _ index: Int) -> Bool {
        let bars = track.bars
        func strong(_ i: Int) -> Bool {
            bars.low.indices.contains(i) && bars.onsets.indices.contains(i) && bars.energy.indices.contains(i) &&
            bars.low[i] >= 0.6 && bars.onsets[i] >= 0.6 && bars.energy[i] >= 0.6
        }
        return track.gridStable && strong(index) && strong(index + 1)
    }

    /// Два устойчивых такта B заменяют точные позиции только на время пересчёта старых карт.
    static func bassTransfer(_ a: BlendAnalysis, _ b: BlendAnalysis, out: Int, entry: Int,
                             bars: Int, ratio: Double) -> Double? {
        guard a.gridStable, b.gridStable, ratio > 0, ratio.isFinite else { return nil }
        let span = ceil(Double(bars) * ratio)
        if entry >= 0, bars > 0, span > 0, span <= Double(b.bars.low.count - entry),
           a.bars.low.indices.contains(out + bars / 2), a.bars.low[out + bars / 2] >= 0.4,
           (entry..<(entry + Int(span))).allSatisfy({ i in
               b.bars.low[i] < 0.15 && (b.bars.kicks.map { $0.indices.contains(i) && $0[i] != 0 } != true)
           }) { return Double(bars) - 0.25 }
        if a.bars.kicks != nil, b.bars.kicks != nil {
            return BlendGroove.guidedSwap(a.bars, b.bars, out: out, entry: entry, bars: bars, ratio: ratio)
        }
        let middle = Double(bars) / 2
        func bass(_ i: Int) -> Bool {
            b.bars.low.indices.contains(i) && b.bars.onsets.indices.contains(i) &&
            b.bars.low[i] >= 0.4 && b.bars.onsets[i] >= 0.35
        }
        guard let first = b.bars.low.indices.first(where: { $0 >= entry && bass($0) && bass($0 + 1) }) else { return nil }
        let attack = Double(first - entry) / ratio
        let middleIndex = out + Int(middle)
        if attack > middle, a.bars.low.indices.contains(middleIndex), a.bars.low[middleIndex] >= 0.4 {
            return min(Double(bars) - 0.25, attack)
        }
        let lo = max(1, Int(ceil(middle - 1)), Int(ceil(attack)))
        let hi = min(bars - 1, Int(middle + 1))
        guard lo <= hi else { return nil }
        for i in lo...hi {
            let j = entry + Int(Double(i) * ratio)
            if a.bars.low.indices.contains(out + i), b.bars.low.indices.contains(j),
               a.bars.low[out + i - 1] - a.bars.low[out + i] > 0.3, b.bars.low[j] >= 0.4 { return Double(i) }
        }
        return nil
    }
}
