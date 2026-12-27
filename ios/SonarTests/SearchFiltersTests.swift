import XCTest
@testable import Sonar

@MainActor
final class SearchFiltersTests: XCTestCase {
    private let track = makeTrack("sc:1", "North", durationMs: 131_000)

    func testNoAnalysisUnknownKeyAndCMajorAreThreeStates() {
        let c = SearchFilters.Analysis(bpm: 120, key: 0)
        let missingKey = SearchFilters.Analysis(bpm: 120, key: nil)
        var choice = SearchFilters(tone: .key(0))
        XCTAssertTrue(choice.matches(track, albumYear: nil, local: false, analysis: c))
        XCTAssertFalse(choice.matches(track, albumYear: nil, local: false, analysis: missingKey))
        XCTAssertFalse(choice.matches(track, albumYear: nil, local: false, analysis: nil))
        choice.tone = .unanalyzed
        XCTAssertTrue(choice.matches(track, albumYear: nil, local: false, analysis: nil))
        XCTAssertFalse(choice.matches(track, albumYear: nil, local: false, analysis: c))
        XCTAssertFalse(choice.matches(track, albumYear: nil, local: false, analysis: missingKey))
        choice.bpm = .init(lower: 0, upper: 125)
        XCTAssertFalse(choice.valid)
        choice.tone = .any
        XCTAssertFalse(choice.matches(track, albumYear: nil, local: false, analysis: nil))
        XCTAssertTrue(choice.matches(track, albumYear: nil, local: false, analysis: missingKey))
        choice.tone = .key(24)
        XCTAssertFalse(choice.valid)
    }

    func testFiltersCombineWithoutConvertingMissingDataToZero() throws {
        let analysis = SearchFilters.Analysis(bpm: 130, key: 23)
        let filters = SearchFilters(offline: true, year: 2023, duration: .init(lower: 131, upper: 131),
                                    bpm: .init(lower: 120, upper: 130), tone: .key(23))
        XCTAssertTrue(filters.matches(track, albumYear: 2023, local: true, analysis: analysis))
        XCTAssertFalse(filters.matches(track, albumYear: 2023, local: false, analysis: analysis))
        XCTAssertFalse(filters.matches(track, albumYear: nil, local: true, analysis: analysis))
        XCTAssertFalse(filters.matches(track, albumYear: 2023, local: true, analysis: .init(bpm: 130.1, key: 23)))
        XCTAssertFalse(SearchFilters(duration: .init(lower: 130, upper: 129)).valid)
        XCTAssertFalse(SearchFilters(duration: .init(lower: 0)).matches(
            makeTrack("sc:1", "North", durationMs: 0), albumYear: nil, local: true, analysis: nil))
        let encoded = try JSONEncoder().encode(track)
        XCTAssertFalse(String(decoding: encoded, as: UTF8.self).contains("release_year"))
        var old = try JSONDecoder().decode(Track.self, from: encoded)
        XCTAssertNil(old.releaseYear)
        old.releaseYear = 2024
        XCTAssertFalse(filters.matches(old, albumYear: 2023, local: true, analysis: analysis))
        XCTAssertEqual(try JSONDecoder().decode(Track.self, from: JSONEncoder().encode(old)).releaseYear, 2024)
    }

    func testSavedQueriesSurviveRelaunchAndRejectLateWritesOrUnverifiedProfile() throws {
        let suite = "search.filters.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        var scope = (owner: "a/1", scope: SearchHistory.Scope.account("a"))
        func make() -> SearchHistory { .init(defaults: defaults) { scope } }
        let history = make()
        let filters = SearchFilters(offline: true, year: 2012, duration: .init(upper: 210), tone: .key(0))
        let item = SavedSearch(query: "Север", source: "soundcloud", kind: "tracks", filters: filters, localOnly: false)
        let local = SavedSearch(query: "Север", source: "any", kind: "all", filters: filters, localOnly: true)
        XCTAssertTrue(history.saveSearch(item, owner: "a/1"))
        XCTAssertTrue(history.saveSearch(local, owner: "a/1"))
        XCTAssertTrue(history.saveSearch(item, owner: "a/1"))
        XCTAssertEqual(make().saved(owner: "a/1"), [item, local])
        for url in ["https://example.org/item", "song https://example.org/123", "www.example.com", "sonar://play/wave", ""] {
            XCTAssertFalse(history.saveSearch(.init(query: url, source: "soundcloud", kind: "all", filters: filters, localOnly: false), owner: "a/1"))
        }
        scope = ("b/1", .account("b"))
        XCTAssertTrue(history.saved(owner: "b/1").isEmpty)
        XCTAssertFalse(history.saveSearch(item, owner: "a/1"))
        history.deleteSearch(item, owner: "a/1")
        scope = ("a/2", .unverified)
        XCTAssertFalse(history.saveSearch(item, owner: "a/2"))
        scope = ("a/3", .account("a"))
        XCTAssertEqual(history.saved(owner: "a/3"), [item, local])
        history.deleteSearch(item, owner: "a/3")
        XCTAssertEqual(make().saved(owner: "a/3"), [local])
    }

    func testNavigationResolvesFilteredOccurrenceAcrossTheFifthRow() throws {
        let list = (0..<70).map { makeTrack("sc:\($0 % 5)", "Artist \($0 % 5)") }
        let hits = SearchHit.rows(list)
        XCTAssertEqual(Set(hits.map(\.id)).count, 70)
        var selected = SearchHit.move(nil, in: hits, by: 1)
        for _ in 0..<55 { selected = SearchHit.move(selected, in: hits, by: 1) }
        XCTAssertEqual(selected, hits[55].id)
        XCTAssertEqual(hits[55].track, hits[0].track)
        let filtered = hits.filter { $0.id.row % 2 != 0 }
        let index = try XCTUnwrap(filtered.firstIndex { $0.id == selected })
        XCTAssertEqual(index, 27)
        XCTAssertEqual(SearchHit.move(selected, in: filtered, by: -1), hits[53].id)
        XCTAssertEqual(SearchHit.move(hits.last?.id, in: hits, by: 1), hits.last?.id)
        XCTAssertNil(SearchHit.move(selected, in: [], by: 1))
    }
}
