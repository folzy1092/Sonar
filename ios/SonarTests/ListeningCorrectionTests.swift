import XCTest
@testable import Sonar

@MainActor
final class ListeningCorrectionTests: XCTestCase {
    @MainActor private final class Profile {
        var owner = ListeningOwner.guest
    }

    func testSameSongSameInstantRestoreAndOriginalForSync() throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func stores() -> (PlayHistory, PlayLog) {
            let history = PlayHistory(file: root.appendingPathComponent("history.json"), now: { now })
            let log = PlayLog(file: root.appendingPathComponent("plays.json"))
            history.log = log
            return (history, log)
        }
        let (history, log) = stores()
        let a = makeTrack("sc:1", "Artist", durationMs: 100_000)
        history.record(a)
        history.ended(a, listenedMs: 90_000, manualSkip: false)
        history.record(a)
        history.ended(a, listenedMs: 100_000, manualSkip: false)
        let old = log.read
        let original = log.originalRows
        XCTAssertEqual(history.signals.count, 4)
        XCTAssertNotEqual(original[0].occurrence, original[1].occurrence)
        XCTAssertTrue(log.correct(index: 0, expected: old, ms: 21_333, excluded: true, now: now))
        XCTAssertFalse(log.correct(index: 1, expected: old, ms: nil, excluded: true))
        XCTAssertEqual(log.rows.map(\.ms), [21_333, 100_000])
        XCTAssertEqual(log.originalRows.map(\.ms), [90_000, 100_000])
        XCTAssertEqual(history.recommendationSignals, Array(history.signals.suffix(2)))
        XCTAssertEqual(history.recommendationRecent, [a])
        XCTAssertEqual(log.recommendationRows, [original[1]])
        let (again, data) = stores()
        XCTAssertEqual(again.recommendationSignals, history.recommendationSignals)
        XCTAssertEqual(data.rows, log.rows)
        XCTAssertTrue(data.correct(index: 1, expected: data.read, ms: nil, excluded: true))
        XCTAssertEqual(again.recent, [a])
        XCTAssertEqual(again.signals.count, 4)
        XCTAssertTrue(again.recommendationRecent.isEmpty)
        XCTAssertTrue(again.finishedRefs(limit: 10).isEmpty)
        XCTAssertTrue(again.allPlayedRefs().isEmpty)
        XCTAssertTrue(again.taste(liked: []).plays.isEmpty)
        XCTAssertTrue(data.correct(index: 0, expected: data.read, ms: nil, excluded: false))
        XCTAssertEqual(data.rows[0], original[0])
        XCTAssertEqual(again.finishedRefs(limit: 10), [a.ref])
        XCTAssertEqual(again.recommendationRecent, [a])
    }

    func testSpansTrimExtendOverlapAndRefusalAfterProfileChange() {
        let dir = tempDirectory(), profile = Profile()
        defer { try? FileManager.default.removeItem(at: dir) }
        let log = PlayLog(file: dir.appendingPathComponent("plays.json"), owner: { profile.owner })
        let t = Date(timeIntervalSince1970: 1_800_000_000)
        let spans = [PlaySpan(start: t, end: t + 10), PlaySpan(start: t + 60, end: t + 70)]
        log.started(makeTrack("sc:1", "A"), at: t + 10, listenedMs: 20_000, spans: spans)
        log.started(makeTrack("sc:2", "B"), at: t + 65, listenedMs: 10_000, spans: [.init(start: t + 65, end: t + 75)])
        XCTAssertFalse(log.correct(index: 0, expected: log.read, ms: 0, excluded: false))
        XCTAssertFalse(log.correct(index: 0, expected: log.read, ms: 30_001, excluded: false, now: t + 80))
        XCTAssertTrue(log.correct(index: 0, expected: log.read, ms: 30_000, excluded: false, now: t + 80))
        XCTAssertEqual(log.rows[0].spans, [spans[0], .init(start: t + 60, end: t + 80)])
        XCTAssertEqual(ListeningCalendar.measured(log.rows).map(\.ms), [30_000, 0])
        XCTAssertTrue(log.correct(index: 0, expected: log.read, ms: 4_000, excluded: true))
        XCTAssertEqual(log.rows[0].spans, [.init(start: t, end: t + 4)])
        XCTAssertEqual(ListeningCalendar.measured(log.rows).map(\.ms), [4_000, 10_000])
        XCTAssertEqual(log.originalRows[0].spans, spans)
        let stale = log.read
        profile.owner = .account(String(repeating: "f", count: 64))
        log.started(makeTrack("sc:1", "A"), at: t + 10, listenedMs: 20_000, spans: spans)
        XCTAssertFalse(log.correct(index: 0, expected: stale, ms: 10_000, excluded: true))
        XCTAssertEqual(log.recommendationRows.count, 1)
        XCTAssertNil(log.recommendationVersion)
        profile.owner = .guest
        XCTAssertEqual(log.rows[0].ms, 4000)
    }

    func testRenderReadsDoNotLoadJournalAndUnknownCorrectionCannotReadCache() async throws {
        let root = tempDirectory(), profile = Profile(), source = FakeSource()
        defer { try? FileManager.default.removeItem(at: root) }
        var reads = 0
        let log = PlayLog(file: root.appendingPathComponent("plays.json"), owner: { profile.owner }, readData: { url in
            reads += 1
            return try Data(contentsOf: url)
        })
        let library = LibraryStore(file: root.appendingPathComponent("library.json"))
        let history = PlayHistory(file: root.appendingPathComponent("history.json"), owner: { profile.owner })
        history.log = log
        XCTAssertEqual(log.cachedRecommendationVersion, .unknown)
        XCTAssertEqual(reads, 0)
        let a = makeTrack("sc:1", "A", artistRef: "sca:1")
        history.record(a)
        source.similarByRef[a.ref] = [makeTrack("sc:2", "A")]
        source.topByArtist["sca:1"] = [makeTrack("sc:3", "A")]
        let home = HomeFeed(source: source, library: library, history: history, file: root.appendingPathComponent("home.json"), owner: { profile.owner })
        let capsule = CapsuleStore(file: root.appendingPathComponent("capsule.json"), owner: { profile.owner }, journal: log)
        await home.refresh()
        capsule.refresh(library: library, feed: home, history: history, log: log)
        XCTAssertFalse(home.forYou.isEmpty)
        XCTAssertFalse(capsule.tracks.isEmpty)
        let warmed = reads
        for _ in 0..<1000 {
            _ = home.forYou; _ = home.discoveries; _ = home.releases; _ = home.loading; _ = capsule.tracks
        }
        XCTAssertEqual(reads, warmed)
        let other = ListeningOwner.account(String(repeating: "d", count: 64))
        profile.owner = other
        XCTAssertEqual(log.cachedRecommendationVersion, .unknown)
        XCTAssertTrue(home.forYou.isEmpty && capsule.tracks.isEmpty)
        XCTAssertEqual(reads, warmed, "rendering the new owner must not read its archive")
        // A corrupt archive cannot be silently interpreted as an uncorrected journal.
        let directory = try XCTUnwrap(other.directory(in: root))
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("invalid".utf8).write(to: directory.appendingPathComponent("plays.json"))
        await home.refresh()
        capsule.refresh(library: library, feed: home, history: history, log: log)
        XCTAssertEqual(log.cachedRecommendationVersion, .unknown)
        XCTAssertTrue(home.forYou.isEmpty && capsule.tracks.isEmpty)
        XCTAssertEqual(reads, warmed + 1)
    }

    func testScopedFeedAndCapsuleRejectStaleRecommendationsAndLateResponse() async throws {
        let root = tempDirectory(), profile = Profile(), source = FakeSource()
        defer { try? FileManager.default.removeItem(at: root) }
        let file = root.appendingPathComponent("home.json")
        let capsuleFile = root.appendingPathComponent("capsule.json")
        let library = LibraryStore(file: root.appendingPathComponent("library.json"))
        let history = PlayHistory(file: root.appendingPathComponent("history.json"), owner: { profile.owner })
        let log = PlayLog(file: root.appendingPathComponent("plays.json"), owner: { profile.owner })
        history.log = log
        let a = makeTrack("sc:1", "A", artistRef: "sca:1")
        history.record(a)
        source.similarByRef[a.ref] = [makeTrack("sc:2", "A")]
        source.topByArtist["sca:1"] = [makeTrack("sc:3", "A")]
        func feed() -> HomeFeed {
            HomeFeed(source: source, library: library, history: history, file: file, owner: { profile.owner })
        }
        let home = feed()
        let capsule = CapsuleStore(file: capsuleFile, owner: { profile.owner }, journal: log)
        await home.refresh()
        capsule.refresh(library: library, feed: home, history: history, log: log)
        XCTAssertFalse(home.forYou.isEmpty)
        XCTAssertFalse(capsule.tracks.isEmpty)
        XCTAssertEqual(home.forYou, feed().forYou)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        let another = ListeningOwner.account(String(repeating: "b", count: 64))
        profile.owner = another
        XCTAssertTrue(home.forYou.isEmpty && capsule.tracks.isEmpty)
        XCTAssertNil(home.updatedAt)
        profile.owner = .guest
        XCTAssertTrue(log.correct(index: 0, expected: log.read, ms: nil, excluded: true))
        XCTAssertTrue(home.forYou.isEmpty && capsule.tracks.isEmpty && feed().forYou.isEmpty)
        await home.refresh()
        XCTAssertTrue(home.forYou.isEmpty)
        XCTAssertTrue(log.correct(index: 0, expected: log.read, ms: nil, excluded: false))
        source.beforeSimilar = { _ in
            await MainActor.run { profile.owner = another }
        }
        await home.refresh(force: true)
        XCTAssertTrue(home.forYou.isEmpty && !home.loading)
        XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(another.directory(in: root)).appendingPathComponent("home.json").path))
        profile.owner = .guest
        XCTAssertTrue(feed().forYou.isEmpty)
    }
}
