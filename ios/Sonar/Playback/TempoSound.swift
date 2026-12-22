import Foundation

/// Same normalised bar features and distance as fixed-tempo-wave.ts and TempoSound.kt.
struct TempoSound: Sendable {
    let attack, bass, body, power, change: Double
    let bpm: Double?

    init?(_ a: BlendAnalysis) {
        let b = a.bars
        let n = min(b.onsets.count, b.low.count, b.mid.count, b.energy.count)
        guard n > 0 else { return nil }
        func mean(_ xs: [Double]) -> Double { xs.prefix(n).reduce(0, +) / Double(n) }
        attack = mean(b.onsets)
        bass = mean(b.low)
        body = mean(b.mid)
        power = mean(b.energy)
        var variation = 0.0
        for i in 1 ..< n { variation += abs(b.onsets[i] - b.onsets[i-1]) }
        change = variation / Double(max(1, n-1))
        guard power > 0, [attack, bass, body, power, change].allSatisfy({ (0...1).contains($0) }) else { return nil }
        bpm = a.gridStable && a.bpm.isFinite && a.bpm > 0 && (0.6...1).contains(a.bpmConf) ? a.bpm : nil
    }

    private func distance(_ b: Self) -> Double {
        0.35 * abs(attack - b.attack) + 0.25 * abs(bass - b.bass) + 0.15 * abs(body - b.body) +
            0.1 * abs(power - b.power) + 0.15 * abs(change - b.change)
    }

    func rank(_ candidate: Self, current: Self? = nil) -> Double? {
        func gap(_ a: Self) -> Double {
            guard let av = a.bpm, let bv = candidate.bpm else { return 0.12 }
            return abs(log2(av / bv))
        }
        let latest = current ?? self
        let sound = distance(candidate)
        guard sound <= 0.22, gap(self) <= 0.45, gap(latest) <= 0.35 else { return nil }
        return sound + 0.2 * latest.distance(candidate) + 0.2 * gap(self) + 0.3 * gap(latest)
    }
}
