import XCTest
@testable import Sonar

final class SetTransitionTests: XCTestCase {
    private func slot(_ ref: String, _ index: Int) -> SetTransition.Slot {
        var track = makeTrack(ref, "A")
        track.url = "https://example.invalid/stream"
        track.coverURL = "https://example.invalid/art"
        return .init(track, index: index, sourceRef: ref, itemID: "item-\(index)")
    }

    func testAcceptsOnlyActualSlotsAndReplaysStoredCurves() throws {
        let a = BlendFixtures.track("sc:1"), b = BlendFixtures.track("sc:2", bpm: 127)
        var run = SetTransitionRun(source: "sonar:pl_2:1", slots: [slot(a.ref, 4), slot(a.ref, 7), slot(b.ref, 3)])
        for kind in BlendKind.allCases {
            let plan = BlendFixtures.planOf(kind)
            let curves = BlendMix.curvesFor(plan, nyquist: 24000)
            run.accepted(from: 1, to: 4, a: a, b: b, plan: plan, curves: curves)
            run.accepted(from: 1, to: 0, a: a, b: b, plan: plan, curves: curves)
            XCTAssertTrue(run.pairs.isEmpty)
            run.accepted(from: 1, to: 2, a: a, b: b, plan: plan, curves: curves)
            let pair = try XCTUnwrap(run.pairs.first)
            XCTAssertEqual(pair.a.index, 7)
            XCTAssertEqual(pair.b.itemID, "item-3")
            XCTAssertEqual(pair.second.bpm, 127)
            XCTAssertEqual(pair.curves, curves)
            let clip = try TransitionClip(pair.plan, curves: pair.curves, bpmA: pair.first.bpm, bpmB: pair.second.bpm,
                                          barA: pair.first.barMs, barB: pair.second.barMs)
            XCTAssertEqual(clip.cue, clip.points[1 + plan.inAtBar * 64].frame)
            XCTAssertEqual(clip.points[1].frame, TransitionClip.rate * 12)
            XCTAssertEqual(clip.frames - clip.points[clip.points.count - 2].frame, TransitionClip.rate * 15)
            XCTAssertEqual(clip.first.curves, pair.curves)
            XCTAssertEqual(clip.second.curves, pair.curves)
            run = SetTransitionRun(source: nil, slots: run.slots)
        }
    }

    func testReplayPreservesPlaybackPathIncludingOlderArchives() throws {
        let a = BlendFixtures.track("sc:1"), b = BlendFixtures.track("sc:2")
        var run = SetTransitionRun(source: nil, slots: [slot(a.ref, 0), slot(b.ref, 1)])
        let plan = BlendFixtures.planOf(.bass)
        let curves = BlendMix.curvesFor(plan, nyquist: 24_000)
        for route: Bool? in [nil, true, false] {
            run.accepted(from: 0, to: 1, a: a, b: b, plan: plan, curves: curves, directReturn: route)
            let pair = try XCTUnwrap(run.pairs.first)
            let saved = try JSONEncoder().encode(pair)
            XCTAssertEqual(try JSONDecoder().decode(SetTransition.self, from: saved).directReturn, route)
        }
    }

    func testMapOnlyAfterActualPairAndLastOriginalOccurrence() {
        let a = BlendFixtures.track("sc:1"), b = BlendFixtures.track("sc:2")
        let plan = BlendFixtures.planOf(.bass)
        var run = SetTransitionRun(source: nil, slots: [slot(a.ref, 0), slot(b.ref, 1)])
        let id = UUID()
        XCTAssertNil(run.finishedID(id, ended: true, automatic: false, order: [0,1], pos: 1))
        run.accepted(from: 0, to: 1, a: a, b: b, plan: plan, curves: BlendMix.curvesFor(plan, nyquist: 24000))
        XCTAssertNil(run.finishedID(id, ended: false, automatic: false, order: [0,1], pos: 1))
        XCTAssertNil(run.finishedID(id, ended: false, automatic: true, order: [0,2,1], pos: 1))
        XCTAssertNil(run.finishedID(id, ended: false, automatic: true, order: [0,1], pos: 2))
        XCTAssertEqual(run.finishedID(id, ended: false, automatic: true, order: [0,1,2], pos: 2), id)
        XCTAssertEqual(run.finishedID(id, ended: true, automatic: false, order: [0,1], pos: 1), id)
        XCTAssertNil(run.finishedID(nil, ended: true, automatic: false, order: [0,1], pos: 1))
    }

    func testArchiveAndDuplicateIsolation() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let one = SetTransitionArchive(directory: root.appendingPathComponent("one"))
        let two = SetTransitionArchive(directory: root.appendingPathComponent("two"))
        let a = BlendFixtures.track("sc:1"), b = BlendFixtures.track("sc:2")
        let plan = BlendFixtures.planOf(.bass)
        var run = SetTransitionRun(source: nil, slots: [slot(a.ref, 4), slot(a.ref, 7), slot(b.ref, 3)])
        for index in [1,0,1] {
            run.accepted(from: index, to: 2, a: a, b: b, plan: plan, curves: BlendMix.curvesFor(plan, nyquist: 24000))
        }
        XCTAssertEqual(run.pairs.map(\.a.index), [4,7])
        _ = try one.change(run.pairs[0], save: true)
        _ = try one.change(run.pairs[1], save: true)
        let next = try SetTransitionArchive(directory: one.directory).read()
        XCTAssertEqual(next, run.pairs.reversed())
        XCTAssertTrue(try two.read().isEmpty)
        XCTAssertFalse(String(decoding: try JSONEncoder().encode(next), as: UTF8.self).contains("example.invalid"))
        XCTAssertEqual(try one.change(run.pairs[1], save: false), [run.pairs[0]])
        let file = try XCTUnwrap(FileManager.default.contentsOfDirectory(at: one.directory, includingPropertiesForKeys: nil).first)
        let damaged = Data("{}".utf8)
        try damaged.write(to: file)
        XCTAssertThrowsError(try one.change(run.pairs[1], save: true))
        XCTAssertEqual(try Data(contentsOf: file), damaged)
    }
}
