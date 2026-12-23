import Foundation

/// QA transport only. Source frames refer to decoded file frames, never byte offsets.
struct SingleOutputPairPlan: Sendable {
    let firstFrames, secondFrames: Int64
    let firstRate, secondRate: Double
    let outgoingFadeFrames, incomingFadeFrames: Int64
    let transitionStart, duration: Double

    init?(firstFrames: Int64, firstRate: Double, secondFrames: Int64, secondRate: Double, overlap: Double) {
        guard firstFrames > 0, secondFrames > 0, firstFrames <= Int64(UInt32.max),
              secondFrames <= Int64(UInt32.max), (8_000...96_000).contains(firstRate),
              (8_000...96_000).contains(secondRate), overlap.isFinite, (0...6).contains(overlap) else { return nil }
        self.firstFrames = firstFrames
        self.secondFrames = secondFrames
        self.firstRate = firstRate
        self.secondRate = secondRate
        let span = min(overlap, Double(firstFrames) / firstRate, Double(secondFrames) / secondRate)
        let a = min(firstFrames, Int64((span * firstRate).rounded()))
        let b = min(secondFrames, Int64((span * secondRate).rounded()))
        // A single frame can't define both endpoints of a ramp; use a plain join instead.
        outgoingFadeFrames = a >= 2 && b >= 2 ? a : 0
        incomingFadeFrames = a >= 2 && b >= 2 ? b : 0
        transitionStart = Double(firstFrames - outgoingFadeFrames) / firstRate
        duration = transitionStart + Double(secondFrames) / secondRate
    }

    struct Cursor: Equatable, Sendable {
        let firstAt, secondAt, secondDelay: Int64
    }

    /// The two player timelines start together; all B indices/delays use B's file rate, not A's or the hardware rate.
    func cursor(at seconds: Double) -> Cursor? {
        guard seconds.isFinite, seconds >= 0, seconds < duration else { return nil }
        return .init(firstAt: min(firstFrames, Int64((seconds * firstRate).rounded())),
                     secondAt: min(secondFrames - 1, Int64((max(0, seconds - transitionStart) * secondRate).rounded())),
                     secondDelay: Int64((max(0, transitionStart - seconds) * secondRate).rounded()))
    }

    static func gains(at fraction: Double) -> (outgoing: Float, incoming: Float) {
        let t = min(1, max(0, fraction))
        if t == 0 { return (1, 0) }
        if t == 1 { return (0, 1) }
        let angle = t * (.pi / 2)
        return (Float(cos(angle)), Float(sin(angle)))
    }
}

/// Fail closed on ambiguous or externally changed output. The transport supplies snapshots, not labels alone.
enum SingleOutputNotificationPolicy {
    static func ignoreCategoryChange(categoryOnly: Bool, currentValid: Bool,
                                     routeSame: Bool, previousConsistent: Bool) -> Bool {
        categoryOnly && currentValid && routeSame && previousConsistent
    }

    static func ignoreStartupConfiguration(playing: Bool, duringOwnSetup: Bool, running: Bool,
                                           routeSame: Bool, formatSame: Bool) -> Bool {
        playing && duringOwnSetup && running && routeSame && formatSame
    }
}
