import Foundation
import XCTest
@testable import Sonar

final class SetOfflineTests: XCTestCase {
    private func track(_ ref: String, _ ms: Int = 180_000) -> Track {
        makeTrack(ref, "Север", durationMs: ms)
    }

    private func snapshot(_ dir: URL, _ pairs: [(Track, String)]) -> DownloadStore.FileSnapshot {
        let entries = pairs.map { track, file in
            (track.ref, DownloadStore.Entry(track: track, file: file, quality: "AAC", bytes: 16))
        }
        return .init(directory: dir, entries: Dictionary(uniqueKeysWithValues: entries), queued: [])
    }

    func testCountsSlotsAndMapsButOnlyOnePhysicalFile() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = track("sc:1"), b = track("sc:2"), c = track("sc:3")
        let file = dir.appendingPathComponent("a")
        try Data(repeating: 1, count: 16).write(to: file)
        try FileManager.default.linkItem(at: file, to: dir.appendingPathComponent("b"))
        let files = [snapshot(dir, [(a, "a")]), snapshot(dir, [(b, "b")])]
        XCTAssertTrue(BlendAnalysisFiles.write(BlendFixtures.track(a.ref), in: dir))
        XCTAssertTrue(BlendAnalysisFiles.write(BlendFixtures.track(c.ref), in: dir))
        let report = try XCTUnwrap(SetOffline.check([3, 0, 1, 2], tracks: [a, b, c, a], excluding: [],
                                                     suggest: false, files: files, maps: dir))
        XCTAssertEqual(report.total, 4)
        XCTAssertEqual(report.ready, 3)
        XCTAssertEqual(report.bytes, 16)
        XCTAssertEqual(report.analyzed, 3)
        XCTAssertEqual(report.missing, [2])
        XCTAssertNil(report.choice)
    }

    func testRejectsMissingEmptyPartialLinkAndTruncatedAudio() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let names = ["gone", "empty", "audio.part", "link", "short", "ok"]
        let tracks = names.indices.map { track("sc:\($0)") }
        for (name, count) in [("empty", 0), ("audio.part", 16), ("short", 15), ("ok", 16)] {
            try Data(repeating: 0, count: count).write(to: dir.appendingPathComponent(name))
        }
        try FileManager.default.createSymbolicLink(at: dir.appendingPathComponent("link"),
                                                   withDestinationURL: dir.appendingPathComponent("ok"))
        let files = [snapshot(dir, Array(zip(tracks, names)))]
        let report = try XCTUnwrap(SetOffline.check([4, 3, 2, 1, 0], tracks: tracks, excluding: [],
                                                     suggest: true, files: files, maps: dir))
        XCTAssertEqual(report.missing, [4, 3, 2, 1, 0])
        XCTAssertNil(report.choice)
        XCTAssertEqual(report.bytes, 0)
        let file = dir.appendingPathComponent("ok")
        let stamp = try XCTUnwrap(files[0].stamp(tracks[5].ref))
        try Data(repeating: 1, count: 16).write(to: file, options: .atomic)
        XCTAssertNotEqual(stamp, files[0].stamp(tracks[5].ref))
        try FileManager.default.removeItem(at: file)
        XCTAssertNil(files[0].stamp(tracks[5].ref))
    }

    func testCandidateSkipsWholeOriginalPoolAndPrefersFullMapThenDurationThenRef() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = track("sc:0"), hidden = track("sc:101")
        let b = track("sc:4", 179_000), c = track("sc:3", 181_000), d = track("sc:2", 190_000)
        var banned = track("sc:6")
        banned.available = false
        let pool = [hidden, b, c, d, banned, track("sc:7", 0), track("sc:8")]
        for item in pool {
            try Data(repeating: 0, count: 16).write(to: dir.appendingPathComponent(item.ref))
            var map = BlendFixtures.track(item.ref)
            if item.ref == "sc:8" { map = BlendFixtures.track(item.ref, nBars: 16) }
            XCTAssertTrue(BlendAnalysisFiles.write(map, in: dir))
        }
        let files = [snapshot(dir, pool.map { ($0, $0.ref) })]
        func pick() -> String? {
            SetOffline.check([0], tracks: [a], excluding: [a.ref, hidden.ref], suggest: true,
                             files: files, maps: dir)?.choice?.track.ref
        }
        XCTAssertEqual(pick(), c.ref)
        try Data("{}".utf8).write(to: dir.appendingPathComponent(BlendAnalysisFiles.name(c.ref)))
        XCTAssertEqual(pick(), b.ref)
        try FileManager.default.removeItem(at: dir.appendingPathComponent(b.ref))
        XCTAssertEqual(pick(), d.ref)
        try FileManager.default.removeItem(at: dir.appendingPathComponent(d.ref))
        XCTAssertEqual(pick(), "sc:8")
    }

    func testReplacementRecalculatesExactOrderAndKeepsDraftOnOverflowOrPin() throws {
        var draft = SetDraft()
        func items(_ ref: String) -> [SetInput] {
            ["a", ref, "a", "tail"].map { SetInput(ref: $0, bpm: nil, key: nil, loudness: nil) }
        }
        func time(_ ref: String, _ duration: Double) throws -> TimedSet {
            let input = items(ref).enumerated().map { i, item in
                SetTimeTrack(ref: item.ref, durationMs: i == 1 ? duration : 390_000, rate: 1)
            }
            return try XCTUnwrap(SetBuilderTime.build(input, curve: .wave, length: .twenty,
                                                       settings: .defaults, crossfadeMs: 0,
                                                       order: [2, 1, 0], preserveOccurrences: true))
        }
        let forecast = try XCTUnwrap(draft.select(items("b"), curve: .wave, length: .twenty))
        draft.accept(try time("b", 390_000), for: forecast)
        draft.toggle(1)
        XCTAssertFalse(draft.replace(1, input: items("c"), timed: try time("c", 80_000)))
        draft.toggle(1)
        draft.toggle(0)
        XCTAssertFalse(draft.replace(1, input: items("c"), timed: try time("c", 490_000)))
        XCTAssertEqual(draft.timed?.durationMs, 1_170_000)
        XCTAssertEqual(draft.result?.rows.map(\.ref), ["a", "b", "a"])
        XCTAssertTrue(draft.replace(1, input: items("c"), timed: try time("c", 80_000)))
        XCTAssertEqual(draft.timed?.durationMs, 860_000)
        XCTAssertEqual(draft.result?.rows.compactMap(\.slot), [2, 1, 0])
        XCTAssertEqual(draft.pins, [0])
        XCTAssertTrue(draft.replace(1, input: items("b"), timed: try time("b", 390_000)))
        XCTAssertEqual(draft.timed?.durationMs, 1_170_000)
        XCTAssertEqual(draft.result?.rows.map(\.ref), ["a", "b", "a"])
    }
}
