import XCTest
@testable import Sonar

final class SetVersionTests: XCTestCase {
    func testCuesUseFinalOrderAndClock() throws {
        let tracks = [1.0, 1.25, 0.75].map { SetTimeTrack(ref: "sc:1", durationMs: 90_000, analysis: nil, rate: $0) }
        let points = try XCTUnwrap(SetBuilderTime.points(tracks, order: [1, 0, 2], settings: .defaults, crossfadeMs: 6000))
        XCTAssertEqual(points.map(\.from), [1, 0])
        XCTAssertEqual(points.map(\.to), [0, 2])
        XCTAssertEqual(points.map(\.outMs), [82_500, 84_000])
        XCTAssertEqual(points.map(\.inMs), [0, 0])
    }

    private let key = "sonar:1:10"
    private var source: SetVersion.Source {
        let a = makeTrack("sc:1", "A"), b = makeTrack("ym:2", "B")
        return .init(key: key, tracks: [a, a, b], itemIds: ["left", "right", "third"])
    }

    private var input: [SetInput] {
        source.rows.map { .init(ref: $0.ref, bpm: 117, key: 4, loudness: -13) }
    }

    private func version(_ order: [Int] = [1, 2, 0], backup: Bool = false) throws -> SetVersion {
        let points = try XCTUnwrap(SetBuilderTime.points(
            source.rows.map { SetTimeTrack(ref: $0.ref, durationMs: Double($0.durationMs), rate: 1) },
            order: order, settings: .defaults, crossfadeMs: 6000))
        let draft = SetDraft(restoring: SetSlots.rank(input, slots: order), curve: .rise, length: .all,
                            pins: [1], energy: SetEnergy(25, 95, 5), timed: nil, transitions: points,
                            baseOrder: [2, 1, 0], basePins: [2], revision: 8)
        return SetVersion(source: source, draft: draft, replacement: nil, transitions: points, beforeRestore: backup)
    }

    func testRepeatedRowsManualShapeAndPriorVersionSurviveReopen() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let archive = SetVersionArchive(ownerDirectory: dir, sourceKey: key)
        let copy = try version()
        let before = try version([0, 1, 2], backup: true)
        try archive.append(copy)
        try archive.append(before)
        XCTAssertThrowsError(try archive.append(copy))
        let opened = SetVersionArchive(ownerDirectory: dir, sourceKey: key)
        XCTAssertEqual(try opened.history().count, 2)
        XCTAssertTrue(try opened.read(before.id).beforeRestore)
        let record = try opened.read(copy.id)
        let restored = try XCTUnwrap(record.restored(in: source, input: input, revision: 18))
        XCTAssertEqual(restored.revision, 18)
        XCTAssertEqual(restored.result?.rows.compactMap(\.slot), [1, 2, 0])
        XCTAssertEqual(restored.pins, [1])
        XCTAssertEqual(restored.basePins, [2])
        XCTAssertEqual(restored.baseOrder, [2, 1, 0])
        XCTAssertEqual(restored.energy, SetEnergy(25, 95, 5))
        XCTAssertEqual(restored.curve, .rise)
        XCTAssertEqual(restored.restoredTransitions, copy.transitions)
        XCTAssertTrue(try SetVersionArchive(ownerDirectory: dir, sourceKey: "other").history().isEmpty)
        let guest = SetVersionArchive(ownerDirectory: dir.appendingPathComponent("guest"), sourceKey: key)
        XCTAssertTrue(try guest.history().isEmpty)
        XCTAssertThrowsError(try guest.read(copy.id))
    }

    func testChangedIdenticalOccurrenceOrMetadataCannotRetarget() throws {
        let record = try version()
        let a = makeTrack("sc:1", "A"), b = makeTrack("ym:2", "B")
        for changed in [SetVersion.Source(key: key, tracks: [a, a, b], itemIds: ["right", "left", "third"]),
                        .init(key: key, tracks: [a, a, b], itemIds: ["new", "right", "third"]),
                        .init(key: key, tracks: [a, a], itemIds: ["left", "right"]),
                        .init(key: key, tracks: [a, a, makeTrack(b.ref, "B", durationMs: 59_000)],
                              itemIds: ["left", "right", "third"])] {
            XCTAssertFalse(record.matches(changed))
            XCTAssertNil(record.restored(in: changed, input: input, revision: 19))
        }
        XCTAssertNil(record.restored(in: source, input: Array(input.reversed()), revision: 19))
    }

    func testTimedPointsMatchPlannerAndExactAdjacentOccurrences() throws {
        var rows = [SetTimeTrack]()
        for item in input {
            var map = BlendFixtures.track(item.ref, bpm: 120, nBars: 90, tailMs: 0)
            map.version = 2
            map.bars.kicks = Array(repeating: 0x1111, count: 90)
            map.phrases = [.init(bar: 0, kind: .intro), .init(bar: 16, kind: .body), .init(bar: 64, kind: .outro)]
            rows.append(.init(ref: item.ref, durationMs: map.durationMs, analysis: map, rate: 1))
        }
        var draft = SetDraft()
        let request = try XCTUnwrap(draft.select(input, curve: .wave, length: .twenty, energy: SetEnergy(5, 65, 25)))
        let timed = try XCTUnwrap(SetBuilderTime.build(rows, curve: .wave, length: .twenty, settings: .defaults,
                                                        crossfadeMs: 6000, order: [1, 2, 0], preserveOccurrences: true))
        draft.accept(timed, for: request)
        draft.toggle(0)
        let options = BlendFixtures.opts { $0.lengthSec = 10; $0.cutSec = 16; $0.tempoTolPct = 8
            $0.timing = .auto; $0.heldTempo = true
        }
        let plan = try XCTUnwrap(BlendPlanner.plan(try XCTUnwrap(rows[1].analysis),
                                                    try XCTUnwrap(rows[2].analysis), opts: options).first)
        let first = try XCTUnwrap(timed.transitions.first)
        XCTAssertEqual(first.kind, plan.kind.rawValue)
        XCTAssertEqual(first.outMs, plan.outMs)
        XCTAssertEqual(first.inMs, plan.inMs)
        let all = try XCTUnwrap(SetBuilderTime.points(rows, order: [1, 2, 0], settings: .defaults, crossfadeMs: 6000))
        XCTAssertEqual(timed.transitions, all)
        let copy = SetVersion(source: source, draft: draft, replacement: nil, transitions: timed.transitions, beforeRestore: false)
        let loaded = try JSONDecoder().decode(SetVersion.self, from: JSONEncoder().encode(copy))
        var restored = try XCTUnwrap(loaded.restored(in: source, input: input, revision: draft.revision + 1))
        XCTAssertEqual(restored.timed?.durationMs, timed.durationMs)
        XCTAssertEqual(restored.timed?.transitions, timed.transitions)
        XCTAssertEqual(restored.length, .twenty)
        XCTAssertEqual(restored.pins, [0])
        XCTAssertNotNil(restored.select(input, curve: .wave, length: .ninety, energy: draft.energy))
        restored.accept(timed, for: request)
        XCTAssertTrue(restored.calculating)
        rows[2].durationMs = 0
        rows[2].analysis = nil
        let unknown = try XCTUnwrap(SetBuilderTime.points(rows, order: [1, 2, 0], settings: .defaults, crossfadeMs: 6000))
        XCTAssertTrue(unknown.allSatisfy { $0.kind == "unknown" && $0.outMs == nil && $0.inMs == nil })
    }

    func testCorruptOrderPinsPointsAndFailedWriteDoNotReplaceHistory() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let archive = SetVersionArchive(ownerDirectory: dir, sourceKey: key)
        let copy = try version()
        try archive.append(copy)
        let data = try JSONEncoder().encode(copy)
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let mutations: [String: Any] = ["order": [0, 0, 1], "pins": [99], "energy": [10, 100, 201],
                                       "schema": 2, "transitions": [], "minutes": 90, "baseOrder": [-1]]
        for (field, value) in mutations {
            var bad = object
            bad[field] = value
            let record = try JSONDecoder().decode(SetVersion.self, from: JSONSerialization.data(withJSONObject: bad))
            XCTAssertFalse(record.valid, field)
            XCTAssertNil(record.restored(in: source, input: input, revision: 1))
        }
        let blocked = dir.appendingPathComponent("file")
        try Data([1]).write(to: blocked)
        XCTAssertThrowsError(try SetVersionArchive(ownerDirectory: blocked, sourceKey: key).append(copy))
        XCTAssertEqual(try archive.history(), [copy])
    }

    func testReplacementRequiresOriginalFileEvenWhenByteCountMatches() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("local.wav")
        try Data(repeating: 1, count: 32).write(to: url)
        let track = makeTrack("ym:5", "C")
        let entry = DownloadStore.Entry(track: track, file: url.lastPathComponent, quality: "WAV", bytes: 32)
        let files = DownloadStore.FileSnapshot(directory: dir, entries: [track.ref: entry], queued: [])
        let swap = SetVersion.Replacement(slot: 1, track: track, stamp: try XCTUnwrap(files.stamp(track.ref)))
        let saved = try JSONDecoder().decode(SetVersion.Replacement.self, from: JSONEncoder().encode(swap))
        XCTAssertEqual(SetOffline.restore(saved, files: [files], maps: dir)?.slot, 1)
        try Data(repeating: 2, count: 32).write(to: url, options: .atomic)
        XCTAssertNil(SetOffline.restore(saved, files: [files], maps: dir))
    }
}
