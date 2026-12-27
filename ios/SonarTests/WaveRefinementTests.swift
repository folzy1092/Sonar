import XCTest
@testable import Sonar

@MainActor
final class WaveRefinementTests: XCTestCase {
    func testFeedbackChangesCandidatesAndUndoHonoursNeverAndSource() throws {
        let artist = makeTrack("sc:1", "Alpha")
        let candidates = [
            makeTrack("sc:2", "ALPHA"), makeTrack("sc:3", "Other", title: "Track (feat. ALPHA)"),
            makeTrack("sc:4", "Upload", title: "Alpha - First Track"), makeTrack("sc:5", "Omega"),
            makeTrack("ym:6", "Other"), makeTrack("sc:7", "Beta"), makeTrack("sc:8", "Duet feat. Omega")
        ]
        var feedback = WaveFeedback()
        func pick() -> Set<String> {
            let filter = WaveFilter(recent: Set(candidates.map(\.ref)), discovery: .high,
                                    neverArtists: feedback.artists.union(["omega"]), service: .soundcloud)
            return Set(WaveMath.pick(candidates, taste: Taste(), origin: WaveOrigin(), session: WaveSession(),
                                     filter: filter, relaxed: true, noise: { 0 }).map(\.ref))
        }
        let first = pick()
        XCTAssertTrue(first.contains("sc:2"))
        XCTAssertTrue(first.isDisjoint(with: ["sc:5", "ym:6", "sc:8"]))
        let ticket = try XCTUnwrap(feedback.reduce(artist))
        XCTAssertEqual(pick(), ["sc:7"])
        XCTAssertTrue(feedback.undo(ticket))
        XCTAssertEqual(pick(), first)
        XCTAssertNotNil(feedback.reduce(artist))
        XCTAssertFalse(feedback.undo(ticket))
        XCTAssertEqual(pick(), ["sc:7"])
    }

    func testManualCopyAndAcceptedDeckSurviveFilteringAndStaleUndo() {
        let order = [6, 0, 1, 2, 3, 4, 5]
        let edit = WaveUpcomingEdit(order: order, pos: 1, automatic: [1, 2, 4], hold: true) { _ in true }
        XCTAssertEqual(edit.after, [6, 0, 1, 3, 5])
        XCTAssertEqual(edit.removed, [2, 4])
        XCTAssertEqual(edit.restored(order: edit.after + [7], pos: 1, hold: true) { _ in true }, order + [7])
        XCTAssertNil(edit.restored(order: edit.after, pos: 2, hold: true) { _ in true })
        XCTAssertNil(edit.restored(order: [6, 0, 1, 5, 3], pos: 1, hold: false) { _ in true })
        XCTAssertNil(edit.restored(order: edit.after, pos: 1, hold: true) { $0 != 4 })
    }

    func testHundredPortionsPerDiscoveryLevelAndCrossPortionRepeats() {
        for level in [WaveDiscovery.low, .medium, .high] {
            var session = WaveSession()
            var all: [Track] = []
            var unknown = 0
            for round in 0..<100 {
                let pool = (0..<20).map { i in makeTrack("sc:\(round)_\(i)", "artist \(round) \(i)", plays: 9000) }
                let taste = Taste(likedArtists: Set(pool.prefix(10).map(\.artistKey)))
                let filter = WaveFilter(exclude: session.served, discovery: level, service: .soundcloud)
                let batch = WaveMath.portion(pool, taste: taste, origin: WaveOrigin(), session: session, filter: filter, noise: { 0 })
                XCTAssertEqual(batch.count, 10)
                XCTAssertFalse(level.hasShortage(batch, taste: taste))
                for track in batch { session.serve(track) }
                all += batch
                unknown += batch.filter { !taste.isKnown($0) }.count
            }
            print("K05-\(level) \(unknown)/\(all.count)")
            XCTAssertEqual(unknown, level == .low ? 100 : level == .medium ? 400 : 700)
            XCTAssertEqual(Set(all.map(\.ref)).count, 1_000)
            XCTAssertEqual(WaveRepeats.violations(all.map(WaveRepeats.keys), exempt: []), 0)
        }
    }

    func testShortageHonoursLegacyDefaultsAndFreshIsNotUnknown() {
        XCTAssertEqual(WaveDiscovery("obsolete"), .medium)
        XCTAssertEqual(WaveMode.stored("new"), .own)
        let fresh = (1...10).map { makeTrack("ym:\($0)", "Artist \($0)") }
        let taste = Taste(likedArtists: Set(fresh.map(\.artistKey)))
        let filter = WaveFilter(discovery: .high, fresh: Set(fresh.map(\.ref)), service: .yandex)
        let batch = WaveMath.portion(fresh, taste: taste, origin: WaveOrigin(), session: WaveSession(mode: .fresh), filter: filter, noise: { 0 })
        XCTAssertEqual(batch.count, 10)
        XCTAssertTrue(WaveDiscovery.high.hasShortage(batch, taste: taste))
        XCTAssertFalse(WaveDiscovery.high.hasShortage(batch, taste: Taste()))
    }

    func testSourceBoundaryAndExplicitRelaxation() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        let history = PlayHistory(file: dir.appendingPathComponent("history.json"))
        let source = FakeSource()
        let seed = makeTrack("sc:1", "One")
        library.toggleLike(seed)
        source.similarByRef[seed.ref] = (2...18).map { makeTrack("sc:\($0)", "Act \($0)", plays: 15000) }
        let wave = MyWave(source: source, library: library, history: history, log: nil, random: { 0 })
        let choice = WaveSourceChoice()
        wave.sourceChoice = choice
        choice.select(.yandex)
        let revision = choice.revision
        do {
            _ = try await wave.start(seed: nil)
            XCTFail("Другой сервис без выбора не используется")
        } catch {
            XCTAssertEqual(error.localizedDescription, MixOptions.noSourceMatch)
        }
        XCTAssertEqual(choice.service, .yandex)
        choice.select(nil)
        let result = try await wave.start(seed: nil)
        XCTAssertFalse(result.isEmpty)
        XCTAssertNotNil(wave.reasons[result[0].ref])
        choice.select(.yandex)
        XCTAssertGreaterThan(choice.revision, revision)
        choice.reset()
        XCTAssertNil(choice.service)
    }
}
