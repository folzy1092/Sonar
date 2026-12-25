/// Explicit device-local diagnostic mode. Do not write to SettingsStore, sync or portable profiles.
/// The request is sampled on a real track boundary, so an already accepted overlap may finish.
/// A room keeps its server-owned timing; ordinary playback is sequential, with no second player
/// or queued native successor. It can have a pause at the boundary, and does not prove a fix.
enum PlaybackSerialPolicy {
    static let requestKey = "diag.serialPlayback"

    static func atBoundary(requested: Bool, inRoom: Bool) -> Bool {
        requested && !inRoom
    }

    static func blocksNewAdmission(active: Bool, requested: Bool) -> Bool {
        active || requested
    }

    static func gapless(requested: Bool, serial: Bool) -> Bool {
        requested && !serial
    }

    static func overlap(requested: Double, serial: Bool) -> Double {
        serial ? 0 : requested
    }
}
