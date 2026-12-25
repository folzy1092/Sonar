import Foundation

/// Control-side observation shared by native and future persistent-output adapters.
/// Not an audio signal measurement. In particular a healthy graph clock does not
/// prove acoustic delivery. Unknown/stale/failing ownership must not advance UI clocks.
struct PlaybackPresentationSnapshot: Sendable, Equatable {
    enum Transport: Sendable, Equatable {
        case playing, buffering, paused, unknown
    }

    let transport: Transport
    let hasOwner: Bool
    let failed: Bool
    let elapsed: Double
    let heardRate: Float
    let targetRate: Float

    var canAdvance: Bool {
        hasOwner && !failed && transport == .playing && elapsed.isFinite
            && heardRate.isFinite && heardRate > 0
    }

    var clockRate: Double { canAdvance ? Double(heardRate) : 0 }

    /// Keep a valid measured position rather than fabricating a new zero or continuing
    /// an old backend's time. The owner chooses its previously displayed fallback.
    func displayPosition(fallback: Double) -> Double {
        elapsed.isFinite && elapsed >= 0 ? elapsed
            : fallback.isFinite && fallback >= 0 ? fallback : 0
    }
}
