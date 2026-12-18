import Foundation

struct BlendFixedTempoTarget: Equatable, Sendable {
    let bpm: Double
    let seedRef: String
    let seedRate: Double

    init?(_ seed: BlendAnalysis, effectiveRate: Double) {
        guard Self.reliable(seed), (0.5...2).contains(effectiveRate), (seed.bpm * effectiveRate).isFinite else { return nil }
        bpm = seed.bpm * effectiveRate
        seedRef = seed.ref
        seedRate = effectiveRate
    }

    private static func reliable(_ a: BlendAnalysis) -> Bool {
        a.gridStable && a.bpm.isFinite && a.bpm > 0 && (0.6...1).contains(a.bpmConf)
    }

    func rate(for a: BlendAnalysis) -> Double? {
        guard Self.reliable(a) else { return nil }
        if a.ref == seedRef { return seedRate }
        let rate = bpm / a.bpm
        // Unlike pairwise beat matching, the session never infers half/double time from a number alone.
        return abs(rate - 1) <= 0.06 + 1e-9 ? rate : nil
    }

    static func userPitch(linked: Bool, ownRate: Double, pitch: Double) -> Double {
        linked ? 12 * log2(ownRate) : pitch
    }
}
