import Foundation

// Зеркало windows/src/player/blend/sections.ts. Для сравнения повторов используем исходную
// хрому каждого такта. Похожего уровня громкости для подтверждения припева недостаточно.
enum BlendSections {
    private struct Span {
        let bar: Int
        let count: Int
        let level: Double
        let rises: Int
        let change: Double
    }

    private static func distance(_ bars: BlendBars, _ chroma: [[Float]], _ a: Int, _ b: Int, _ n: Int) -> Double {
        var total = 0.0
        var known = 0
        for k in 0..<n {
            let x = chroma[a + k], y = chroma[b + k]
            var aa = 0.0, bb = 0.0, ab = 0.0
            for j in 0..<12 {
                aa += Double(x[j]) * Double(x[j])
                bb += Double(y[j]) * Double(y[j])
                ab += Double(x[j]) * Double(y[j])
            }
            if aa <= 0 || bb <= 0 { continue }
            total += 1 - ab / (aa * bb).squareRoot() + 0.5 * abs(bars.energy[a + k] - bars.energy[b + k])
                + 0.4 * abs(bars.onsets[a + k] - bars.onsets[b + k])
            known += 1
        }
        return Double(known) >= Double(n) * 0.75 ? total / Double(known) : .infinity
    }

    static func sectionsOf(_ bars: BlendBars, chroma: [[Float]], phrases: [BlendPhrase]) -> [BlendSection] {
        var out = phrases.map { BlendSection(bar: $0.bar, role: .unknown, confidence: 0) }
        let count = bars.energy.count
        guard phrases.count >= 3, chroma.count == count, chroma.allSatisfy({ $0.count == 12 }),
              bars.low.count == count, bars.onsets.count == count else { return out }
        var spans = [Span]()
        for (i, phrase) in phrases.enumerated() {
            let bar = phrase.bar
            let end = i + 1 < phrases.count ? phrases[i + 1].bar : count
            guard bar >= 0, end > bar, end <= count else { return out }
            var level = 0.0
            var rises = 0
            for j in bar..<end {
                level += 0.55 * bars.energy[j] + 0.25 * bars.onsets[j] + 0.2 * bars.low[j]
                if j > bar && bars.energy[j] > bars.energy[j - 1] { rises += 1 }
            }
            spans.append(Span(bar: bar, count: end - bar, level: level / Double(end - bar),
                              rises: rises, change: bars.energy[end - 1] - bars.energy[bar]))
        }
        guard let peak = spans.map(\.level).max(), peak >= 0.1 else { return out }
        var repeats = [Double](repeating: 0, count: spans.count)
        for (i, x) in spans.enumerated() {
            if x.count < 4 { continue }
            if x.level < 0.42 * peak {
                if i == 0 || i == spans.count - 1 {
                    out[i] = .init(bar: x.bar, role: i == 0 ? .intro : .outro, confidence: 0.85)
                } else if spans[i - 1].level > 0.5 * peak && spans[i + 1].level > 0.5 * peak {
                    out[i] = .init(bar: x.bar, role: .pause, confidence: 0.8)
                }
            } else if x.change >= 0.25 * peak, Double(x.rises) >= 0.6 * Double(x.count - 1),
                      i + 1 < spans.count, spans[i + 1].level >= x.level {
                out[i] = .init(bar: x.bar, role: .build, confidence: 0.8)
            } else if i >= 2 {
                // Соседнее звено петли пропускаем. Для длинных треков окно ограничено 32 фразами.
                for j in max(0, i - 32)...(i - 2) {
                    let y = spans[j]
                    guard y.count == x.count, out[j].role == .unknown, abs(y.level - x.level) <= 0.12 * peak else { continue }
                    let delta = distance(bars, chroma, x.bar, y.bar, x.count)
                    if delta > 0.15 { continue }
                    let score = BlendMath.jsRound(min(0.95, 0.9 - delta) * 100) / 100
                    repeats[i] = max(repeats[i], score)
                    repeats[j] = max(repeats[j], score)
                }
            }
        }

        let low = (0.42 * peak)...(0.72 * peak)
        let loud = spans.indices.contains { repeats[$0] > 0 && spans[$0].level >= 0.82 * peak }
        let quiet = spans.indices.contains { repeats[$0] > 0 && low.contains(spans[$0].level) }
        guard loud, quiet else { return out }
        for (i, x) in spans.enumerated() where repeats[i] > 0 {
            if x.level >= 0.82 * peak { out[i] = .init(bar: x.bar, role: .chorus, confidence: repeats[i]) }
            else if low.contains(x.level) { out[i] = .init(bar: x.bar, role: .verse, confidence: repeats[i]) }
        }
        return out
    }

    /// Два сильных такта после подъёма. Одного удара недостаточно.
    static func climaxEnd(_ a: BlendAnalysis) -> Int {
        guard a.gridStable else { return 0 }
        let energy = a.bars.energy
        var end = 0
        for phrase in a.phrases where phrase.kind == .drop {
            let i = phrase.bar
            guard i >= 2, i < energy.count - 1 else { continue }
            let level = min(energy[i], energy[i + 1])
            let before = (energy[i - 2] + energy[i - 1]) / 2
            if level >= 0.7 && level >= before + 0.2 { end = max(end, i + 2) }
        }
        return end
    }

    /// Даже срез по самому началу подтверждённого припева или паузы теряет баллы.
    static func cutFactor(_ sections: [BlendSection]?, anchor: Int, end: Int) -> Double {
        guard let sections, anchor < end else { return 1 }
        for i in sections.indices.reversed() {
            if (i + 1 < sections.count ? sections[i + 1].bar : end) <= anchor { break }
            let s = sections[i]
            if s.confidence >= 0.7 && (s.role == .chorus || s.role == .pause) { return 0.15 }
        }
        return 1
    }
}
