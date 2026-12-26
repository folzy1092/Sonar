import Foundation

/// Pure admission facts sampled again after an async source prepare. Account identity
/// comes from the signed-in, server-verified Dev account, not a local toggle or nickname.
enum PlaybackRenderAccess {
    struct Facts: Equatable {
        let accountID: String?
        let verifiedDev: Bool
        let inRoom: Bool
        let remoteActive: Bool
        let buildAllowed: Bool

        func permits(account expected: String? = nil) -> Bool {
            guard let accountID, !accountID.isEmpty, verifiedDev, !inRoom, !remoteActive, buildAllowed else { return false }
            return expected == nil || expected == accountID
        }
    }

    /// Remote handoff pauses an already playing local backend as before. It must
    /// also revoke an unresolved local Play intent, which has not become playing yet.
    /// Room pending loads continue to follow the server-owned timing.
    static func pausesOnRemoteActivation(playing: Bool, loading: Bool, hasRender: Bool, inRoom: Bool) -> Bool {
        playing || (!inRoom && (loading || hasRender))
    }

    static func blocksLocalStart(remoteActive: Bool, inRoom: Bool) -> Bool {
        remoteActive && !inRoom
    }
}
