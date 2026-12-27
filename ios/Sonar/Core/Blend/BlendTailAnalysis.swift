import Foundation

struct BlendVocalTiming: Hashable, Sendable {
    enum Role: String, Codable, Hashable, Sendable { case main, adlib }
    struct Span: Codable, Hashable, Sendable {
        var startMs: Double
        var endMs: Double
        var role: Role
    }
    var confidence: Double
    var spans: [Span]
}

struct BlendTail {
    struct Estimate {
        var atMs: Double
        var confidence: Double
    }
    struct Coda {
        var startMs: Double
        var endMs: Double
        var confidence: Double
    }
    var audibleEndMs: Double
    var vocalEnd: Estimate?
    var coda: Coda?
    var fadeStart: Estimate?
    var lastBeat: Estimate?
}

enum BlendTailAnalysis {
    /// Только внутренняя пауза с возвратом музыки, без догадок по тишине на краю файла.
    static func protectedPauseEnd(_ a: BlendAnalysis) -> Double? {
        guard a.gridStable, let sections = a.sections else { return nil }
        for i in sections.indices.dropLast().reversed() {
            let section = sections[i], next = sections[i + 1].bar
            guard section.role == .pause, section.confidence >= 0.7, next > section.bar else { continue }
            let end = BlendPlanner.barTime(a, next)
            if end > a.startMs, end < a.endMs { return end }
        }
        return nil
    }

    /// Проверка EOF в планировщике независима от длины звучащего материала.
    static func fitsMaterial(_ a: BlendAnalysis, _ b: BlendAnalysis, outMs: Double, endAMs: Double,
                             inMs: Double, usedB: Double, automatic: Bool) -> Bool {
        guard outMs >= 0, outMs < a.endMs, endAMs > outMs, inMs >= 0, usedB > 0,
              inMs + usedB <= b.endMs + 0.1, inMs + usedB > b.startMs else { return false }
        guard automatic, let pause = protectedPauseEnd(a) else { return true }
        return outMs >= pause
    }

    private static let window = 6
    private static let steady = 0.65
    private static let minRhythm = 0.12

    private static func average(_ values: [Double], _ range: Range<Int>) -> Double {
        values[range].reduce(0, +) / Double(range.count)
    }

    private static func median(_ values: [Double]) -> Double {
        let sorted = values.sorted()
        let i = sorted.count / 2
        return sorted.count.isMultiple(of: 2) ? (sorted[i - 1] + sorted[i]) / 2 : sorted[i]
    }

    private static func rhythmOf(_ a: BlendAnalysis) -> [Double] {
        let n = [a.bars.energy.count, a.bars.low.count, a.bars.mid.count, a.bars.onsets.count].min() ?? 0
        return (0..<n).map { min(a.bars.low[$0], a.bars.onsets[$0]) }
    }

    private static func vocalEnd(_ a: BlendAnalysis, _ timing: BlendVocalTiming?) -> BlendTail.Estimate? {
        guard let timing, (0.75...1).contains(timing.confidence),
              timing.spans.allSatisfy({ $0.startMs >= 0 && $0.startMs < $0.endMs && $0.endMs <= a.endMs }),
              let end = timing.spans.filter({ $0.role == .main }).map(\.endMs).max()
        else { return nil }
        return .init(atMs: end, confidence: timing.confidence)
    }

    private static func fadeOf(_ a: BlendAnalysis, _ rhythm: [Double], _ vocalEnd: BlendTail.Estimate?) -> BlendTail.Estimate? {
        let n = rhythm.count
        for i in max(window, n - 24)...(n - 4) {
            if let vocalEnd, BlendPlanner.barTime(a, i + 1) < vocalEnd.atMs { continue }
            if a.phrases.contains(where: { $0.kind == .drop && $0.bar > i && $0.bar < n }) { continue }
            let base = average(rhythm, (i - window)..<i)
            if base < minRhythm { continue }
            let first = average(rhythm, i..<(i + 2)) / base
            let last = average(rhythm, (n - 2)..<n) / base
            if first < 0.55 || first > 0.88 || last > 0.46 || first - last < 0.32 { continue }
            var low = first
            var rebound = false
            for j in (i + 1)..<(n - 1) {
                let pair = average(rhythm, j..<(j + 2)) / base
                if pair > low + 0.12 || rhythm[j] > base * 1.08 { rebound = true; break }
                low = min(low, pair)
            }
            if !rebound { return .init(atMs: BlendPlanner.barTime(a, i), confidence: 0.8) }
        }
        return nil
    }

    static func analyze(_ a: BlendAnalysis, vocals: BlendVocalTiming? = nil) -> BlendTail {
        let vocalEnd = vocalEnd(a, vocals)
        var tail = BlendTail(audibleEndMs: a.endMs, vocalEnd: vocalEnd)
        let rhythm = rhythmOf(a)
        let n = rhythm.count
        let span = BlendPlanner.barMs(a)
        guard a.gridStable, a.bpmConf >= 0.55, span.isFinite, span > 0,
              a.firstBeatMs.isFinite, n >= window + 4, rhythm.allSatisfy(\.isFinite)
        else { return tail }
        let ref = median(rhythm)
        guard ref >= minRhythm else { return tail }
        let last = (1..<n).reversed().first { rhythm[$0] >= ref * steady && rhythm[$0 - 1] >= ref * steady }
        if let last { tail.lastBeat = .init(atMs: BlendPlanner.barTime(a, last), confidence: 0.75) }
        if let fade = fadeOf(a, rhythm, vocalEnd), let lastBeat = tail.lastBeat, fade.atMs <= lastBeat.atMs {
            tail.fadeStart = fade
        }
        guard let vocalEnd else { return tail }
        let origin = BlendPlanner.barTime(a, 0)
        let first = max(0, ceil((vocalEnd.atMs - origin) / span))
        let limit = tail.fadeStart.map { (($0.atMs - origin) / span).rounded() } ?? Double(n)
        guard first <= Double(n), limit <= Double(n), limit - first >= 4,
              !a.phrases.contains(where: { $0.kind == .drop && Double($0.bar) >= first && $0.bar < n })
        else { return tail }
        let baseline = median(Array(a.bars.energy.prefix(n)))
        guard baseline >= minRhythm else { return tail }
        let (start, end) = (Int(first), Int(limit))
        guard (start..<end).allSatisfy({ rhythm[$0] >= ref * steady && a.bars.energy[$0] >= baseline * 0.55 }) else { return tail }
        tail.coda = .init(startMs: BlendPlanner.barTime(a, start), endMs: BlendPlanner.barTime(a, end),
                          confidence: min(0.85, vocalEnd.confidence))
        return tail
    }

    static func rhythmicEntries(_ a: BlendAnalysis) -> [Int?] {
        let rhythm = rhythmOf(a)
        guard a.gridStable, rhythm.count >= 2, rhythm.allSatisfy(\.isFinite) else { return [] }
        let ref = median(rhythm)
        guard ref >= minRhythm else { return [] }
        var result = [Int?](repeating: nil, count: rhythm.count)
        var next: Int?
        for i in (0..<(rhythm.count - 1)).reversed() {
            if rhythm[i] >= ref * steady && rhythm[i + 1] >= ref * steady { next = i }
            result[i] = next
        }
        return result
    }
}
