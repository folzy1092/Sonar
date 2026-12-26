// swiftc -swift-version 6 -parse-as-library Sonar/Playback/PlaybackRenderAccess.swift scripts/test-render-access.swift -o /tmp/sonar-render-access && /tmp/sonar-render-access
import Foundation

@main
struct RenderAccessCheck {
    static func main() {
        var count = 0
        func check(_ fact: Bool) { precondition(fact); count += 1 }
        let initial = PlaybackRenderAccess.LocalPair(queue: 7, order: [0, 1, 2], position: 0,
            trackCount: 3, naturalNext: 1, overlap: 3, recap: false, sleepAtEnd: false)
        check(initial != nil)
        // Состояние, перечитанное после подготовки. Две разные записи могут иметь одинаковый ref.
        for mask in 0..<256 {
            let queue = mask & 1 == 0 ? 7 : 8
            let order = mask & 2 == 0 ? [0, 1, 2] : [0, 2, 1]
            let next: Int? = mask & 4 == 0 ? 1 : (mask & 8 == 0 ? nil : 0)
            let current = PlaybackRenderAccess.LocalPair(queue: queue, order: order, position: 0,
                trackCount: mask & 16 == 0 ? 3 : 1, naturalNext: next,
                overlap: mask & 32 == 0 ? 3 : 0, recap: mask & 64 != 0, sleepAtEnd: mask & 128 != 0)
            check((current == initial) == (mask == 0 || mask == 8))
        }
        let moved = PlaybackRenderAccess.LocalPair(queue: 7, order: [2, 0, 1], position: 1,
            trackCount: 3, naturalNext: 2, overlap: 3, recap: false, sleepAtEnd: false)
        check(initial == moved)
        for bad in [Double.infinity, .nan, -.infinity, -1, 0] {
            check(PlaybackRenderAccess.LocalPair(queue: 7, order: [0, 1], position: 0, trackCount: 2,
                naturalNext: 1, overlap: bad, recap: false, sleepAtEnd: false) == nil)
        }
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
