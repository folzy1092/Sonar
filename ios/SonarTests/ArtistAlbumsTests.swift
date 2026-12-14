import XCTest
@testable import Sonar

/// Релизы на странице исполнителя — те же случаи, что `windows/src/lib/artist-albums.test.ts`.
final class ArtistAlbumsTests: XCTestCase {
    private func al(_ ref: String, _ title: String, kind: String? = nil, year: Int? = 2020, count: Int = 10) -> Album {
        Album(ref: ref, title: title, artist: "A", artists: [], coverURL: nil, year: year, released: nil,
              trackCount: count, url: nil, kind: kind)
    }

    private func refs(_ list: [Album]) -> [String] {
        list.map(\.ref)
    }

    func testDuplicatesAreDroppedKeepingFirst() {
        let r = ArtistAlbums.group([al("1", "Utopia", kind: "album"), al("2", "  utopia ", kind: "album"), al("3", "UTOPIA", kind: "album")])
        XCTAssertEqual(refs(r.albums), ["1"])
    }

    func testDifferentTrackCountOrYearAreNotDuplicates() {
        let r = ArtistAlbums.group([
            al("1", "Utopia", kind: "album"),
            al("2", "Utopia", kind: "album", count: 19),
            al("3", "Utopia", kind: "album", year: 2023),
        ])
        XCTAssertEqual(refs(r.albums), ["1", "2", "3"])
    }

    func testDifferentKindIsNotDuplicate() {
        let r = ArtistAlbums.group([al("1", "Utopia", kind: "album"), al("2", "Utopia", kind: "compilation")])
        XCTAssertEqual(refs(r.albums), ["1", "2"])
    }

    func testWithoutKindNothingIsMerged() {
        let r = ArtistAlbums.group([al("1", "Utopia"), al("2", "Utopia"), al("3", "Utopia", kind: nil)])
        XCTAssertEqual(refs(r.albums), ["1", "2", "3"])
    }

    func testZeroTrackCountIsNotMergedEvenWithKind() {
        let r = ArtistAlbums.group([al("1", "Utopia", kind: "album", count: 0), al("2", "Utopia", kind: "album", count: 0)])
        XCTAssertEqual(refs(r.albums), ["1", "2"])
    }

    func testSinglesAndEpGoToSinglesAlbumsAndCompilationsStay() {
        let r = ArtistAlbums.group([
            al("1", "A", kind: "album"),
            al("2", "B", kind: "single", count: 1),
            al("3", "C", kind: "ep", count: 5),
            al("4", "D", kind: "compilation"),
        ])
        XCTAssertEqual(refs(r.albums), ["1", "4"])
        XCTAssertEqual(refs(r.singles), ["2", "3"])
    }

    func testDuplicateSinglesAreDropped() {
        let r = ArtistAlbums.group([al("1", "S", kind: "single", count: 1), al("2", "s", kind: "single", count: 1)])
        XCTAssertEqual(refs(r.singles), ["1"])
        XCTAssertTrue(r.albums.isEmpty)
    }

    func testWithoutKindEverythingIsAlbums() {
        let r = ArtistAlbums.group([al("1", "A"), al("2", "B", kind: nil), al("3", "C")])
        XCTAssertEqual(r.albums.count, 3)
        XCTAssertTrue(r.singles.isEmpty)
    }

    func testOrderIsKeptInBothGroups() {
        let r = ArtistAlbums.group([
            al("1", "S1", kind: "single", count: 1),
            al("2", "A1"),
            al("3", "S2", kind: "ep", count: 4),
            al("4", "A2"),
        ])
        XCTAssertEqual(refs(r.albums), ["2", "4"])
        XCTAssertEqual(refs(r.singles), ["1", "3"])
    }

    func testEmptyGivesTwoEmptyGroups() {
        let r = ArtistAlbums.group([])
        XCTAssertTrue(r.albums.isEmpty)
        XCTAssertTrue(r.singles.isEmpty)
    }

    func testKindSurvivesCodingAndOldRecordsStillDecode() throws {
        let album = al("spalb:1", "X", kind: "ep", count: 4)
        let back = try JSONDecoder().decode(Album.self, from: JSONEncoder().encode(album))
        XCTAssertEqual(back, album)
        XCTAssertEqual(back.kind, "ep")
        let old = Data(#"{"ref": "spalb:abc", "title": "X", "artist": "", "artists": [], "track_count": 0}"#.utf8)
        XCTAssertNil(try JSONDecoder().decode(Album.self, from: old).kind, "старые записи без поля читаются")
    }
}
