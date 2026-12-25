// swiftc -swift-version 6 -parse-as-library Sonar/Playback/PlaybackLegacyOwnership.swift scripts/test-legacy-playback-ownership.swift -o /tmp/sonar-legacy-ownership && /tmp/sonar-legacy-ownership
import Foundation

@main struct Regression {
    static func main() {
        final class Item {}
        let old = Item(), live = Item()
        let a = ObjectIdentifier(old), b = ObjectIdentifier(live)
        typealias P = PlaybackLegacyOwnership
        let selection = P.Selection(generation: 7, slot: 0, queue: 4, trackIndex: 2, ref: "sc:repeat")
        let pending = P.PendingSeek(selection: selection, seconds: 0.5)
        var cases = 0
        func check(_ condition: @autoclosure () -> Bool, _ label: String) {
            precondition(condition(), label); cases += 1
        }
        check(P.seek(logical: a, native: a, selection: selection) == .exactItem, "exact item")
        check(P.seek(logical: a, native: b, selection: selection) == .discard, "logical A/native B")
        check(P.seek(logical: a, native: nil, selection: selection) == .discard, "logical A/native none")
        check(P.seek(logical: nil, native: a, selection: selection) == .deferred, "retained old native item cannot receive new seek")
        check(P.seek(logical: nil, native: nil, selection: selection) == .deferred, "restore pending")
        check(P.seek(logical: nil, native: a, selection: nil) == .discard, "no selected track")
        check(pending.target(for: selection) == 0.5, "subsecond explicit pending survives")
        for changed in [P.Selection(generation: 8, slot: 0, queue: 4, trackIndex: 2, ref: "sc:repeat"),
                        .init(generation: 7, slot: 1, queue: 4, trackIndex: 2, ref: "sc:repeat"),
                        .init(generation: 7, slot: 0, queue: 5, trackIndex: 2, ref: "sc:repeat"),
                        .init(generation: 7, slot: 0, queue: 4, trackIndex: 3, ref: "sc:repeat")] {
            check(pending.target(for: changed) == nil, "same ref but different owner/row cannot inherit seek")
        }
        check(pending.target(for: nil) == nil, "no selected row")
        let duplicate = P.Selection(generation: 7, slot: 0, queue: 4, trackIndex: 3, ref: "sc:repeat")
        let parked = P.parkedSeek(pending, selection: selection, fallback: 42)
        check(parked?.target(for: selection) == 0.5, "park preserves latest subsecond explicit seek")
        check(parked?.target(for: duplicate) == nil, "duplicate ref cannot inherit parked seek")
        check(P.parkedSeek(nil, selection: selection, fallback: 0.25)?.target(for: selection) == 0.25,
              "consumed subsecond start remains exact after parking")
        check(P.parkedSeek(nil, selection: selection, fallback: 0) == nil, "zero default requires no extra seek")
        check(P.parkedSeek(.init(selection: selection, seconds: 0), selection: selection, fallback: 42)?.target(for: selection) == 0,
              "explicit reset overrides fallback")
        let originalOrder = [3, 5, 2, 1], shuffledOrder = [2, 1, 5, 3]
        let beforeShuffle = P.Selection(generation: 7, slot: 0, queue: 4, trackIndex: originalOrder[2], ref: "sc:repeat")
        let afterShuffle = P.Selection(generation: 7, slot: 0, queue: 4, trackIndex: shuffledOrder[0], ref: "sc:repeat")
        check(beforeShuffle == afterShuffle && pending.target(for: afterShuffle) == 0.5, "harmless shuffle preserves exact row")
        func tick(logical: ObjectIdentifier? = b, native: ObjectIdentifier? = b, observed: ObjectIdentifier = b,
                  callbackSlot: Int = 0, activeSlot: Int = 0, sampled: Int = 8, generation: Int = 8, actual: Double = 0.25) -> Double? {
            P.tick(logical: logical, native: native, observed: observed, callbackSlot: callbackSlot,
                   activeSlot: activeSlot, sampledGeneration: sampled, currentGeneration: generation, actualSeconds: actual)
        }
        // Simulate A's queued wake reporting its old position near EOF, after physical slot 0 was
        // reused by B. The wake's 99-second CMTime is deliberately not an input to the policy.
        let staleCallback = 99.0
        let selected = tick()
        check(selected == 0.25 && selected != staleCallback, "reuse accepts B clock, never old callback time")
        check(tick(logical: a, native: b, observed: a) == nil, "native advanced while sampling")
        check(tick(observed: a) == nil, "sampled old item")
        check(tick(callbackSlot: 1) == nil, "inactive slot")
        check(tick(sampled: 7) == nil, "stale generation")
        check(tick(native: nil) == nil, "native item removed")
        check(tick(actual: .nan) == nil, "invalid sample")
        check(tick(actual: -1) == nil, "negative sample")
        withExtendedLifetime((old, live)) {}
        print("\(cases)/\(cases) legacy ownership cases passed")
    }
}
