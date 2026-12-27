import Foundation

// Планировщик сведения (docs/BLEND.md §7) — порт `windows/src/player/blend/planner.ts`, менять — в обоих местах
// и в тестах. По анализу A и B и настройкам — где выйти из A, где войти в B и каким видом. Чистая
// детерминированная функция `BlendPlanner.plan(a, b, opts:)`: перебирает такты конца A, такты входа B и виды,
// оценивает каждую тройку суммой весов (§7.2) и отдаёт топ-8 («Другой момент» берёт следующий).
// Оценка одной тройки — `BlendPlanner+Score.swift`.
//
// Время везде — позиция в самом треке (мс). Такт A номер k начинается в `firstBeatMs + (downbeat + 4k)·beatMs`;
// такты можно брать и за концом музыки (там тишина или затухание). «Якорь» — такт A, на котором A замолкает:
// для бас-свапа, фильтра и плавного — конец наложения, для эха — «раз» после последней доли фразы (сухой A
// гаснет, хвост эха идёт дальше), для «На дроп» — вход дропа B.

/// Вид перехода; строки — те же, что в настройке `audio.blend_type` на ПК.
enum BlendKind: String, Codable, CaseIterable, Sendable, CodingKeyRepresentable {
    case bass, filter, echo, smooth, drop
}

/// `audio.blend_type`: «Авто» или конкретный вид.
enum BlendType: String, Codable, CaseIterable, Sendable {
    case auto, bass, filter, echo, smooth, drop

    /// Конкретный вид; у «Авто» — nil.
    var kind: BlendKind? { BlendKind(rawValue: rawValue) }
}

/// Слагаемые оценки (§7.2) — в том же порядке, что `WEIGHTS` на ПК: от порядка зависит сумма.
enum ScorePart: String, Codable, CaseIterable, Sendable, CodingKeyRepresentable {
    case tempo, key, energy, phrases, cut, vocal, fit, rating

    var weight: Double {
        switch self {
        case .tempo: 3
        case .key: 2
        case .energy: 2
        case .phrases: 1.5
        case .cut: 1
        case .vocal: 1
        case .fit: 1
        case .rating: 0.5
        }
    }
}

enum BlendTiming: Hashable, Sendable {
    case auto, cutLimit, startBefore(seconds: Double)
}

enum BlendTimingReason: String, Codable, Hashable, Sendable {
    case afterVocal, beforeFade, requestedStart
}

struct PlanOpts: Hashable, Sendable {
    /// `audio.blend_type`.
    var type: BlendType
    /// `audio.blend_length`, с.
    var lengthSec: Double
    /// `audio.blend_cut`: сколько можно срезать с конца A и с начала B, с.
    var cutSec: Double
    /// `audio.blend_tempo`: допуск темпа, %.
    var tempoTolPct: Double
    /// `audio.blend_key`: можно сдвигать тон B.
    var keyShift: Bool
    /// Собственные скорости треков (§6.3) и связана ли с ней высота тона.
    var rateA: Double
    var rateB: Double
    var linkedA: Bool
    var linkedB: Bool
    /// Перевес 👍/👎 по видам за 60 дней, −1…1 (§8.6).
    var ratings: [BlendKind: Double] = [:]
    var timing: BlendTiming? = nil
    var vocalsA: BlendVocalTiming? = nil
    var vocalsB: BlendVocalTiming? = nil
    /// Реальный плеер телефона держит темп A. Общие векторы по умолчанию сравнивают ход темпа ПК.
    var heldTempo = false
}

struct TransitionPlan: Codable, Hashable, Sendable {
    var kind: BlendKind
    /// Темп сводится и доли совпадают.
    var sync: Bool
    /// Длина перехода в тактах A.
    var bars: Int
    /// Позиция A в начале перехода (начало такта).
    var outMs: Double
    /// Позиция A, где он замолкает (конец полосы прогресса, §6.5).
    var endAMs: Double
    /// Позиция B, с которой он стартует (начало такта).
    var inMs: Double
    /// На каком такте перехода стартует B: 0 — сразу, у «Эха» — 1, у «На дроп» — в конце разгона.
    var inAtBar: Int
    /// Эффективные темпы с собственными скоростями, уд/мин.
    var tempoA: Double
    var tempoB: Double
    /// B считается в удвоенной (2) или половинной (0.5) сетке.
    var beatRatio: Double
    /// Сдвиг тона B на время перехода, полутонов.
    var shift: Double
    /// Поправка громкости B под A, дБ.
    var gainDb: Double
    /// Срезано с конца A и с начала B, мс.
    var cutOutMs: Double
    var cutInMs: Double
    /// 0…1.
    var score: Double
    var parts: [ScorePart: Double]
    var timingReason: BlendTimingReason? = nil
    var bassSwapBar: Double? = nil
    /// Перед главным вокалом не хватает четверти секунды. B входит короткой огибающей.
    var vocalPickup: Bool? = nil
    var phraseEndBar: Double? = nil
    var naturalBreak: Bool? = nil
    var ambientTrim: [Double]? = nil
    var highTrimA: [Double]? = nil
    var highTrimB: [Double]? = nil
}

enum BlendPlanner {
    static let topPlans = 8
    /// Длина перехода в тактах — целая, чтобы «Коротко · Норм · Длинно» не слипались ни при каком темпе.
    static let minBars = 2
    static let maxBars = 32
    /// С такой длины (тактов) — только чётные: при 3–4 тактах на медленном темпе иначе слипаются длины.
    static let evenFrom = 3.5
    /// «Плавный» — вдвое длиннее выбранной длины.
    static let smoothFactor = 2
    /// «Эхо»: сколько тактов эхо набирается до «раз» (при длине от 6 тактов — 2).
    static let echoLeadLongFrom = 6
    /// Сухой A после «раз» у «Эха» гаснет за полтакта, а не обрывается (такты). Зеркало в `BlendMix`.
    static let echoDryFadeBars = 0.5
    /// A должен доиграть до конца своей части перехода с запасом: иначе конец файла оборвёт переход.
    static let endSafeMs = 300.0
    static let maxGainDb = 9.0
    /// Тактов по краям наложения для энергии.
    static let edgeBars = 2
    static let calm = 0.4
    static let loud = 0.6
    static let spectrumGap = 0.35
    static let vocalFrom = 0.5
    /// Сколько теряет вид при несовместимой тональности (§7.4).
    static let clashFit = 0.5
    static let beatRatios: [Double] = [0.5, 1, 2]
    /// Громкость тишины (~LUFS) — как `SILENT_LUFS` в `loudness.ts`.
    static let silentLufs = -70.0
    /// Долгое наложение двух треков — тут важна тональность и вокал.
    static let overlapKinds: Set<BlendKind> = [.bass, .filter, .smooth]
    static let weightSum = ScorePart.allCases.reduce(0.0) { $0 + $1.weight }

    static func barMs(_ t: BlendAnalysis) -> Double {
        Double(beatsPerBar) * t.beatMs
    }

    static func barTime(_ t: BlendAnalysis, _ bar: Int) -> Double {
        t.firstBeatMs + Double(t.downbeat + beatsPerBar * bar) * t.beatMs
    }

    /// Длина перехода в тактах: секунды при темпе A, до целого такта, от 4 тактов — до чётного (ровнее по фразам), 2…32.
    static func lengthBars(_ lengthSec: Double, tempo: Double) -> Int {
        let bars = (lengthSec * tempo) / 60 / Double(beatsPerBar)
        guard bars.isFinite else { return minBars }
        let whole = bars < evenFrom ? BlendMath.jsRoundInt(bars) : 2 * BlendMath.jsRoundInt(bars / 2)
        return min(maxBars, max(minBars, whole))
    }

    /// B ближе к удвоенному или половинному темпу A, чем к тому же, — считаем его в такой сетке.
    static func beatRatioOf(_ ratio: Double) -> Double {
        let distance = { (k: Double) in abs(log2(ratio / k)) }
        return beatRatios.dropFirst().reduce(beatRatios[0]) { best, k in distance(k) < distance(best) ? k : best }
    }

    /// Какие виды пробовать. Ручной вид — всегда он (без синка — на своих скоростях, §6.3); «Авто» без синка
    /// не берёт бас-свап и дроп: две разные сетки на одном басу — каша.
    static func kindsFor(_ type: BlendType, syncOk: Bool) -> [BlendKind] {
        guard let kind = type.kind else { return syncOk ? BlendKind.allCases : [.filter, .echo, .smooth] }
        return [kind]
    }

    /// Избыток локальной мощности на длинном стыке. Не усиливаем паузы и фон.
    static func balanceAmbient(_ p: TransitionPlan, _ a: BlendAnalysis, _ b: BlendAnalysis) -> TransitionPlan {
        let seconds = Double(p.bars) * 240 / p.tempoA
        guard p.kind == .smooth, !p.sync, p.phraseEndBar == nil, p.inAtBar == 0,
              let left = a.localLufs, let right = b.localLufs, seconds.isFinite, seconds >= 8 else { return p }
        let count = Int(min(64, ceil(seconds)))
        let spanB = Double(p.bars) * (p.tempoB / p.tempoA) * barMs(b)
        func at(_ bins: [Double], _ ms: Double, _ gain: Double = 0) -> Double? {
            guard ms >= 0, ms < Double(bins.count) * 1000 else { return nil }
            let value = bins[Int(ms / 1000)] + gain
            return value > -60 && value < 12 ? value : nil
        }
        guard let start = at(left, p.outMs), let finish = at(right, p.inMs + spanB - 0.01) else { return p }
        var trim = [1.0]
        for i in 1..<count {
            let t = Double(i) / Double(count)
            guard let x = at(left, p.outMs + (p.endAMs - p.outMs) * t, -max(0, p.gainDb) * t),
                  let y = at(right, p.inMs + spanB * t, min(0, p.gainDb) * (1 - t)) else { return p }
            let weight = pow(sin(t * .pi / 2), 2)
            let mixed = 10 * log10((1 - weight) * pow(10, x / 10) + weight * pow(10, y / 10))
            let target = start + (finish - start) * t
            trim.append(pow(10, BlendMath.clamp(target - mixed, -6, 0) / 20))
        }
        var result = p
        result.ambientTrim = trim + [1]
        return result
    }

    /// Подтверждённая основная строка на одной деке и плотные верхние атаки на другой.
    static func protectVoice(_ p: TransitionPlan, _ a: BlendAnalysis, _ b: BlendAnalysis, _ opts: PlanOpts) -> TransitionPlan {
        guard p.inAtBar == 0, (2...32).contains(p.bars), [.smooth, .filter, .bass].contains(p.kind) else { return p }
        let av = reliableSpans(opts.vocalsA, duration: a.durationMs)
        let bv = reliableSpans(opts.vocalsB, duration: b.durationMs)
        guard !av.isEmpty || !bv.isEmpty else { return p }
        func active(_ lines: [BlendVocalTiming.Span], _ start: Double, _ length: Double) -> Bool {
            lines.contains { $0.role == .main && $0.startMs < start + length && $0.endMs > start }
        }
        func hats(_ t: BlendAnalysis, _ ms: Double) -> Bool {
            let pos = ((ms - t.firstBeatMs) / t.beatMs - Double(t.downbeat)) / 4
            guard let high = t.bars.highAttack, pos >= 0, pos < Double(high.count) else { return false }
            let i = Int(pos)
            return t.bars.onsets.indices.contains(i) && t.bars.energy.indices.contains(i) &&
                (0.35...1).contains(high[i]) && t.bars.onsets[i] >= 0.45 && t.bars.energy[i] >= 0.15
        }
        let stepA = barMs(a) / 4
        let stepB = (p.sync ? p.beatRatio : p.tempoB / p.tempoA) * barMs(b) / 4
        var left = [0.0]
        var right = [0.0]
        for i in 1..<(p.bars * 4) {
            let ams = p.outMs + stepA * Double(i)
            let bms = p.inMs + stepB * Double(i)
            let va = active(av, ams - stepA / 2, stepA)
            let vb = active(bv, bms - stepB / 2, stepB)
            left.append(!va && vb && hats(a, ams) ? -4.5 : 0)
            right.append(!vb && va && hats(b, bms) ? -4.5 : 0)
        }
        var result = p
        if left.contains(-4.5) { result.highTrimA = left + [0] }
        if right.contains(-4.5) { result.highTrimB = right + [0] }
        return result
    }

    /// Лучшие варианты перехода A → B, лучший первым; пусто — свести нечем (обычный кроссфейд).
    static func plan(_ a: BlendAnalysis, _ b: BlendAnalysis, opts: PlanOpts) -> [TransitionPlan] {
        let required = [a.bpm, b.bpm, a.beatMs, b.beatMs, a.durationMs, b.durationMs, opts.rateA, opts.rateB]
        guard required.allSatisfy({ $0.isFinite && $0 > 0 }) else { return [] }
        let p = BlendPair(a, b, opts: opts)
        let cutMs = max(0, opts.cutSec.isFinite ? opts.cutSec : 0) * 1000
        let rankTiming = timingRank(a, b, opts)
        let kinds = kindsFor(opts.type, syncOk: p.syncOk)
        // «Начать за N с» сдвигает только конец A: окно якорей A расширяется до N секунд плюс длина перехода,
        // а сколько можно пропустить у начала B, по-прежнему решает «Можно срезать».
        var anchorCutMs = cutMs
        if let wanted = requestedStartMs(a, opts) {
            let longest = kinds.map { shapeOf($0, base: p.base).bars }.max() ?? 0
            anchorCutMs = max(cutMs, a.endMs - wanted + Double(longest) * barMs(a))
        }
        let anchors = anchorsOf(a, cutMs: anchorCutMs)
        let entries = p.vocalPickup ? [0] : entriesOf(b, cutMs: cutMs)
        let adaptive = opts.type == .auto && opts.timing == .auto && a.version >= 2 && b.version >= 2
        var indices = [PlanID: Int]()
        var choices = [Ranked]()
        var voiceCurves = [VocalShape: BlendCurves]()
        for kind in kinds {
            for length in lengths(for: kind, base: p.base, adaptive: adaptive) {
                for anchor in anchors {
                    for entry in entries {
                        guard var t = evaluate(p, kind: kind, anchor: anchor, entry: entry, length: length,
                                               voiceCurves: &voiceCurves) else { continue }
                        // Поздний фильтр звучит одинаково независимо от числа пустых тактов до входа.
                        let late = length != nil && t.kind == .filter && t.inAtBar > 0
                        let id: PlanID = late ? .lateFilter(t.endAMs, t.inMs) : .moment(t.kind, t.outMs, t.inMs)
                        let rank = rankTiming?(t, entry)
                        t.timingReason = rank?.reason
                        let option = Ranked(plan: t, rank: rank)
                        if let i = indices[id] {
                            if late ? t.bars < choices[i].plan.bars : byRank(option, choices[i]) {
                                choices[i] = option
                            }
                        } else {
                            indices[id] = choices.count
                            choices.append(option)
                        }
                    }
                }
            }
        }
        choices.sort(by: byRank)
        func finish(_ x: Ranked) -> TransitionPlan {
            adaptive ? protectVoice(balanceAmbient(x.plan, a, b), a, b, opts) : x.plan
        }
        guard adaptive, choices.count > topPlans else { return choices.prefix(topPlans).map(finish) }
        // После трёх лучших сохраняем в «Другом моменте» доступные длины и заполняем остаток по оценке.
        var selected = Set(0..<3)
        for length in standardLengths {
            if let i = choices.firstIndex(where: { $0.plan.bars == length && $0.plan.inAtBar == 0 }) {
                selected.insert(i)
            }
        }
        for i in choices.indices {
            guard selected.count < topPlans else { break }
            selected.insert(i)
        }
        return selected.sorted().map { finish(choices[$0]) }
    }

    private static let standardLengths = [1, 2, 4, 8, 16]

    private static func lengths(for kind: BlendKind, base: Int, adaptive: Bool) -> [Int?] {
        guard adaptive, overlapKinds.contains(kind) else { return [nil] }
        let nominal = shapeOf(kind, base: base).bars
        // Басу и фильтру нужны минимум два такта, чтобы не было отрицательного времени в огибающих.
        return [nominal] + standardLengths.filter { $0 != nominal && ($0 > 1 || kind == .smooth) }
    }

    private struct Ranked {
        var plan: TransitionPlan
        var rank: TimingRank?
    }

    private static func byRank(_ x: Ranked, _ y: Ranked) -> Bool {
        if let a = x.rank, let b = y.rank, a.distance != b.distance { return a.distance < b.distance }
        if (x.rank != nil) != (y.rank != nil) { return x.rank != nil }
        return isBetter(x.plan, y.plan)
    }

    /// `reason` пуст — план ранжирован по выбранному моменту, но не попал ни в один из них.
    private struct TimingRank {
        let reason: BlendTimingReason?
        let distance: Double
    }

    private typealias Ranker = (TransitionPlan, Int) -> TimingRank?

    /// Попал ли план в выбранный момент: не дальше такта A от него (такты A — шаг, ближе не бывает).
    private static let requestedSlackMs = 1.0

    /// Позиция A (мс записи), с которой просили начать переход при «Начать за N с»; иначе `nil`.
    private static func requestedStartMs(_ a: BlendAnalysis, _ opts: PlanOpts) -> Double? {
        guard case let .startBefore(seconds)? = opts.timing, a.gridStable, seconds.isFinite, seconds > 0 else { return nil }
        // Секунды — время воспроизведения: на скорости A они длиннее или короче в записи.
        return min(a.endMs, max(a.startMs, a.endMs - seconds * 1000 * opts.rateA))
    }

    private static func timingRank(_ a: BlendAnalysis, _ b: BlendAnalysis, _ opts: PlanOpts) -> Ranker? {
        if let wanted = requestedStartMs(a, opts) {
            // Ранжируем по близости к выбранному моменту; если ближайший план не попал в него (не влез в трек),
            // причина — та, что у плана на самом деле (после вокала, до затухания или никакой).
            let tail = tailRank(a, b, opts)
            let bar = barMs(a)
            return { plan, entry in
                let distance = abs(plan.outMs - wanted)
                if distance <= bar + requestedSlackMs { return .init(reason: .requestedStart, distance: distance) }
                return .init(reason: tail?(plan, entry)?.reason, distance: distance)
            }
        }
        guard opts.timing == .auto else { return nil }
        return tailRank(a, b, opts)
    }

    /// Автоматический момент по хвосту A: после последнего вокала или до затухания.
    private static func tailRank(_ a: BlendAnalysis, _ b: BlendAnalysis, _ opts: PlanOpts) -> Ranker? {
        let tail = BlendTailAnalysis.analyze(a, vocals: opts.vocalsA)
        guard tail.coda != nil || tail.fadeStart != nil else { return nil }
        let entries = BlendTailAnalysis.rhythmicEntries(b)
        let bar = barMs(a)
        return { plan, entry in
            if let end = tail.vocalEnd, plan.outMs + Double(plan.inAtBar) * bar < end.atMs { return nil }
            guard entries.indices.contains(entry), let ready = entries[entry] else { return nil }
            let ratio = plan.sync ? plan.beatRatio : (b.bpm * opts.rateB) / (a.bpm * opts.rateA)
            let free = plan.inAtBar > 0 ? 0 : Double(plan.bars) / 2
            guard Double(ready - entry) <= free * ratio else { return nil }
            if let fade = tail.fadeStart, let lastBeat = tail.lastBeat {
                let transfer = plan.outMs + (plan.inAtBar > 0 ? Double(plan.inAtBar) : free) * bar
                if transfer <= lastBeat.atMs, transfer <= fade.atMs, transfer >= fade.atMs - 2 * bar {
                    return .init(reason: .beforeFade, distance: fade.atMs - transfer)
                }
            }
            if let coda = tail.coda, plan.outMs >= coda.startMs, plan.endAMs <= coda.endMs {
                return .init(reason: .afterVocal, distance: abs(plan.outMs - (coda.startMs + 2 * bar)))
            }
            return nil
        }
    }

    private enum PlanID: Hashable {
        case moment(BlendKind, Double, Double)
        case lateFilter(Double, Double)
    }

    /// Такты A, где он может замолкнуть: от `endMs − cut` до конца файла (или такт за концом музыки).
    private static func anchorsOf(_ a: BlendAnalysis, cutMs: Double) -> [Int] {
        let from = a.endMs - cutMs
        let to = min(a.durationMs, a.endMs + barMs(a))
        var out: [Int] = []
        var k = 0
        while k <= a.bars.energy.count + 1, barTime(a, k) <= to {
            if barTime(a, k) >= from { out.append(k) }
            k += 1
        }
        return out
    }

    /// Такты B, с которых он может стартовать: не дальше `startMs + cut` и в пределах музыки.
    private static func entriesOf(_ b: BlendAnalysis, cutMs: Double) -> [Int] {
        var out: [Int] = []
        var j = 0
        while j < b.bars.energy.count && barTime(b, j) <= b.startMs + cutMs {
            if barTime(b, j) >= 0 { out.append(j) }
            j += 1
        }
        return out
    }

    private static func kindOrder(_ k: BlendKind) -> Int {
        BlendKind.allCases.firstIndex(of: k) ?? 0
    }

    /// Порядок топа: оценка, потом вид по списку, потом поздний выход из A, потом ранний вход в B.
    private static func isBetter(_ x: TransitionPlan, _ y: TransitionPlan) -> Bool {
        if x.score != y.score { return x.score > y.score }
        if x.kind != y.kind { return kindOrder(x.kind) < kindOrder(y.kind) }
        if x.outMs != y.outMs { return x.outMs > y.outMs }
        return x.inMs < y.inMs
    }
}

/// Всё, что считается один раз на пару треков.
struct BlendPair {
    let a: BlendAnalysis
    let b: BlendAnalysis
    let opts: PlanOpts
    let voiceWeight: Double
    let voiceA: BlendPlanner.SpanIndex
    let lastWordEnd: Double
    let climaxEndBar: Int
    let voiceB: BlendPlanner.SpanIndex
    let firstWord: Double?
    let vocalPickup: Bool
    let tempoA: Double
    let tempoB: Double
    let beatRatio: Double
    let syncOk: Bool
    let tempoScore: Double
    /// Длина перехода по настройке, тактов A.
    let base: Int
    let keySync: CamelotMatch
    let keyFree: CamelotMatch
    let keyFixed: CamelotMatch
    let phrasesA: [Int: PhraseKind]
    let phrasesB: [Int: PhraseKind]
    let gainDb: Double

    init(_ a: BlendAnalysis, _ b: BlendAnalysis, opts: PlanOpts) {
        self.a = a
        self.b = b
        self.opts = opts
        let wordsA = BlendPlanner.reliableSpans(opts.vocalsA, duration: a.durationMs)
        let wordsB = BlendPlanner.reliableSpans(opts.vocalsB, duration: b.durationMs)
        voiceWeight = (wordsA.isEmpty ? 0.4 : 1.0) * (wordsB.isEmpty ? 0.4 : 1.0)
        voiceA = .init(wordsA.isEmpty ? BlendPlanner.acousticSpans(a) : wordsA)
        voiceB = .init(wordsB.isEmpty ? BlendPlanner.acousticSpans(b) : wordsB)
        climaxEndBar = BlendSections.climaxEnd(a)
        lastWordEnd = wordsA.reduce(0) { end, span in span.role == .main ? max(end, span.endMs) : end }
        let first = wordsB.first { $0.role == .main }?.startMs
        firstWord = first
        // До первого слова нужно 250 мс на часах. При ускорении B запас в файле больше.
        // Сохраняем слышимое вступление без подстановки вымышленных слов.
        let pickup = opts.timing == .auto && b.version >= 2 &&
            BlendPlanner.barTime(b, 0) - b.startMs >= 250 * opts.rateB &&
            b.bars.mid.count >= 2 && b.bars.energy.count >= 2 &&
            (0..<2).allSatisfy { b.bars.mid[$0] >= 0.62 && b.bars.energy[$0] >= 0.25 }
        vocalPickup = opts.type == .auto && (first.map { $0 - BlendPlanner.barTime(b, 0) < 250 * opts.rateB } ?? pickup)
        tempoA = a.bpm * opts.rateA
        tempoB = b.bpm * opts.rateB
        beatRatio = BlendPlanner.beatRatioOf(tempoB / tempoA)
        let diff = abs(tempoB / beatRatio / tempoA - 1)
        let tol = max(0, opts.tempoTolPct) / 100
        tempoScore = tol > 0 ? BlendMath.clamp(1 - diff / tol, 0, 1) : (diff < 1e-6 ? 1 : 0)
        syncOk = diff <= tol + 1e-9 && a.gridStable && b.gridStable
        let driftA = Self.drift(opts.linkedA, opts.rateA)
        // в синке B играет со скоростью, при которой его доли совпадают с долями A
        let syncRateB = (tempoA * beatRatio) / b.bpm
        let match = { (rateB: Double, allow: Bool) in
            BlendCamelot.keyMatch(a.key, b.key, driftA: driftA, driftB: Self.drift(opts.linkedB, rateB), allowShift: allow)
        }
        base = BlendPlanner.lengthBars(opts.lengthSec, tempo: tempoA)
        keySync = match(syncRateB, opts.keyShift)
        keyFree = match(opts.rateB, opts.keyShift)
        keyFixed = match(opts.rateB, false)
        phrasesA = Dictionary(a.phrases.map { ($0.bar, $0.kind) }, uniquingKeysWith: { $1 })
        phrasesB = Dictionary(b.phrases.map { ($0.bar, $0.kind) }, uniquingKeysWith: { $1 })
        let silent = a.loudness <= BlendPlanner.silentLufs || b.loudness <= BlendPlanner.silentLufs
        let maxGain = BlendPlanner.maxGainDb
        gainDb = silent ? 0 : BlendMath.round(BlendMath.clamp(a.loudness - b.loudness, -maxGain, maxGain), 1)
    }

    static func drift(_ linked: Bool, _ rate: Double) -> Double {
        linked && rate > 0 ? 12 * log2(rate) : 0
    }
}
