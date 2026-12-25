// swiftc -swift-version 6 -parse-as-library Sonar/Playback/PlaybackRenderAccess.swift scripts/test-render-access.swift -o /tmp/sonar-render-access && /tmp/sonar-render-access
import Foundation

@main
struct RenderAccessCheck {
    static func main() {
        var count = 0
        func check(_ fact: Bool) { precondition(fact); count += 1 }
        for account: String? in [nil, "", "A", "B"] {
            for mask in 0..<16 {
                let dev = mask & 1 != 0, room = mask & 2 != 0
                let remote = mask & 4 != 0, allowed = mask & 8 != 0
                let facts = PlaybackRenderAccess.Facts(accountID: account, verifiedDev: dev,
                    inRoom: room, remoteActive: remote, buildAllowed: allowed)
                let expected = account == "A" && dev && !room && !remote && allowed
                check(facts.permits(account: "A") == expected)
                check(facts.permits() == ((account == "A" || account == "B") && dev && !room && !remote && allowed))
                check(PlaybackRenderAccess.blocksLocalStart(remoteActive: remote, inRoom: room) == (remote && !room))
            }
        }
        for mask in 0..<16 {
            let playing = mask & 1 != 0, loading = mask & 2 != 0
            let render = mask & 4 != 0, room = mask & 8 != 0
            check(PlaybackRenderAccess.pausesOnRemoteActivation(playing: playing, loading: loading,
                hasRender: render, inRoom: room) == (playing || (!room && (loading || render))))
        }
        print("RENDER_ACCESS \(count)/\(count) pure admission checks; no device claim")
    }
}
