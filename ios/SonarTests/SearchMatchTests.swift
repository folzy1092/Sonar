import Foundation
import XCTest
@testable import Sonar

/// Общие примеры с windows/src/lib/search-match.test.ts.
final class SearchMatchTests: XCTestCase {
    private func row(_ ref: String, _ title: String, _ artist: String = "Синтетика", _ album: String = "") -> Track {
        var value = makeTrack("sc:\(ref)", artist, title: title)
        value.album = AlbumRef(ref: "scalb:1", title: album)
        return value
    }

    func testLayoutTransliterationAndSingleEdit() {
        let pool = [row("live", "Аврора (Live)"), row("alt", "Avrora"), row("title", "Аврора"), row("uk", "Привіт"),
                    row("en", "Hello"), row("artist", "Фонарь", "Аврора"), row("album", "Апрель", "Север", "Дорога в ночь")]
        XCTAssertEqual(OfflineSearch.match(pool, query: "аврора", limit: 1).first?.ref, "sc:title")
        XCTAssertEqual(OfflineSearch.match(pool, query: "avrora", limit: 1).first?.ref, "sc:alt")
        let cases = ["авроар": "title", "авроа": "title", "авррора": "title", "аврораа": "title",
                     "аврона": "title", "fdhjhf": "title", "руддщ": "en", "ghbdsn": "uk",
                     "privit": "uk", "pryvit": "uk", "sever doroga": "album"]
        for (query, ref) in cases {
            XCTAssertTrue(OfflineSearch.match(pool, query: query).contains { $0.ref == "sc:\(ref)" }, query)
        }
        XCTAssertFalse(OfflineSearch.match([row("1", "Schastye")], query: "Счастье").isEmpty)
        XCTAssertFalse(OfflineSearch.match([row("1", "Жёлтый дождь")], query: "zheltyy dozhd").isEmpty)
        XCTAssertTrue(OfflineSearch.match([row("1", "Дом")], query: "дым").isEmpty)
        XCTAssertTrue(OfflineSearch.match([row("1", "Аврора 2023")], query: "Аврора 2024").isEmpty)
        XCTAssertTrue(OfflineSearch.match(pool, query: "!!!").isEmpty)
        XCTAssertTrue(OfflineSearch.match(pool, query: "  ").isEmpty)
    }

    func testProviderKeepsTiesAndUnrelatedHitsAndExactNameBeatsFeaturing() {
        let names = ["Звезда feat. Север", "Остров", "Север", "Зима", "Север (Live)", "Север"]
        let artists = names.enumerated().map { Artist(ref: "sca:\($0.offset)", name: $0.element) }
        let rows = names.enumerated().map { row("\($0.offset)", $0.element) }
        let albums = names.enumerated().map { makeAlbum("scalb:\($0.offset)", "Берег", title: $0.element) }
        let playlists = names.enumerated().map { ServicePlaylist(ref: "scpl:\($0.offset)", title: $0.element,
                                                                  owner: "Берег", trackCount: 2) }
        let expected = [2, 5, 0, 4, 1, 3]
        let result = SearchMatch("Север").ordered(.init(tracks: rows, artists: artists, albums: albums, playlists: playlists))
        XCTAssertEqual(result.tracks, expected.map { rows[$0] })
        XCTAssertEqual(result.artists, expected.map { artists[$0] })
        XCTAssertEqual(result.albums, expected.map { albums[$0] })
        XCTAssertEqual(result.playlists, expected.map { playlists[$0] })
    }

    func testSuggestionsDoNotReplaceExactInput() {
        let options = ["Аврора живьём", "Аврора"]
        XCTAssertNil(Autocomplete.suggest(options, typed: "аврора"))
        XCTAssertEqual(Autocomplete.suggest(["Аврора feat. Север", "Аврора"], typed: "fdhjhf"),
                       .init(full: "Аврора", tail: "", relayout: true))
        XCTAssertEqual(Autocomplete.suggest(["Привыт live", "Привіт"], typed: "ghbdsn"),
                       .init(full: "Привіт", tail: "", relayout: true))
        for typed in ["авроар", "avrora"] {
            XCTAssertEqual(Autocomplete.suggest(options, typed: typed), .init(full: "Аврора", tail: "", relayout: true))
        }
    }

    func testProviderDuplicateRefKeepsExactNameThenStableOrder() {
        let rows = [row("1", "Океан (Live)"), row("2", "Зима"), row("3", "Снег", "Океан"),
                    row("4", "Север"), row("1", "Океан")]
        let artists = rows.map { Artist(ref: $0.ref, name: $0.title) }
        let albums = rows.map { makeAlbum($0.ref, $0.artist, title: $0.title) }
        let results = SearchMatch("Океан").ordered(.init(tracks: rows, artists: artists, albums: albums))
        XCTAssertEqual(results.tracks.map(\.title), ["Океан", "Снег", "Зима", "Север"])
        XCTAssertEqual(results.artists.map(\.name), ["Океан", "Зима", "Снег", "Север"])
        XCTAssertEqual(results.albums.map(\.title), ["Океан", "Снег", "Зима", "Север"])
    }

    func testSingleLetterAndPunctuation() {
        let rows = [row("1", "Ёж"), row("2", "Фонарь", "ё"), row("3", "…Е!"), row("4", "🕯е"), row("5", "Это", "Тьма")]
        XCTAssertEqual(OfflineSearch.match(rows, query: "е").map(\.ref), ["sc:3", "sc:4", "sc:2", "sc:1"])
    }

    func testExactLastRowBeforeLimitAndOnlyMatchingFilesChecked() {
        var data = (0..<10_000).map { row(String($0), "Северный берег \($0)") }
        data.append(row("exact", "Северный берег"))
        var checked = [String]()
        let result = OfflineSearch.match(data, query: "Северный берег", limit: 20) {
            checked.append($0)
            return $0 != "sc:0"
        }
        XCTAssertEqual(result.count, 20)
        XCTAssertEqual(result.first?.ref, "sc:exact")
        XCTAssertEqual(result.last?.ref, "sc:19")
        XCTAssertEqual(checked.count, 21)
        XCTAssertEqual(checked.first, "sc:exact")
    }

    func testRepeatedRefsWithDifferentMetadataUseBestRowBeforeLimit() {
        let source = ["Аврора", "Аврора!", "Авроар", "А", "…а…", "A", "!Ё", "ё", "Ёж", "12", "Avrora", "Север", "Ветер", "Море", ""]
        var data = (0..<11_071).map { i in row(String(i % 39), source[i % source.count], source[i % 7], source[i % 11]) }
        data.append(row("11111", "Северный ветер"))
        // Индексы исходных записей из orderMatches → uniqueByRef → slice(0, 17) на ПК.
        let expected: [String: [Int]] = [
            "Северный ветер": [11071],
            "авроар": [2, 17, 32, 47, 62, 77, 92, 107, 122, 137, 152, 167, 182, 9, 13, 16, 24],
            "!": [],
            "а": [3, 4, 18, 19, 33, 34, 48, 49, 63, 64, 78, 79, 93, 94, 108, 109, 123],
            "ё": [6, 7, 21, 22, 36, 37, 51, 52, 66, 67, 81, 82, 96, 97, 111, 112, 126],
            "е": [6, 7, 21, 22, 36, 37, 51, 52, 66, 67, 81, 82, 96, 97, 111, 112, 126],
            "A": [5, 20, 35, 50, 65, 80, 95, 110, 125, 140, 155, 170, 185, 12, 16, 19, 27],
            "12": [9, 24, 39, 54, 69, 84, 99, 114, 129, 144, 159, 174, 189, 20, 31, 53, 64],
            "Avrora": [10, 25, 40, 55, 70, 85, 100, 115, 130, 145, 160, 175, 190, 21, 32, 54, 65],
            "fdhjhf": [0, 1, 7, 8, 11, 12, 14, 15, 16, 21, 22, 23, 28, 29, 30, 31, 33],
            "ветер": [12, 27, 42, 57, 72, 87, 102, 117, 132, 147, 162, 177, 192, 11071],
            "се": [11, 26, 41, 56, 71, 86, 101, 116, 131, 146, 161, 176, 191, 11071],
            "море": [13, 28, 43, 58, 73, 88, 103, 118, 133, 148, 163, 178, 193],
        ]
        for (query, indices) in expected {
            XCTAssertEqual(OfflineSearch.match(data, query: query, limit: 17), indices.map { data[$0] }, query)
        }
    }

    @MainActor
    func testCancelledSearchNeverPublishesPartialResult() async {
        let tracks = (0..<1000).map { row(String($0), "Море") }
        let result = await OfflineSearch.background {
            var calls = 0
            let matches = OfflineSearch.match(tracks, query: "море") { _ in
                calls += 1
                if calls == 10 { withUnsafeCurrentTask { $0?.cancel() } }
                return true
            }
            return (matches, calls)
        }
        XCTAssertTrue(result.0.isEmpty)
        XCTAssertEqual(result.1, 10)
    }
}
