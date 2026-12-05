import XCTest
@testable import Sonar

// Альбомы и исполнители офлайн — порт `windows/src/lib/offline-groups.test.ts` на тех же данных. Менять в обоих местах.

final class OfflineGroupsTests: XCTestCase {
    private func tr(_ ref: String, _ artist: String, _ album: String?, artists: [String]? = nil, cover: String? = nil) -> Track {
        Track(ref: ref, title: "t", artist: artist,
              artists: (artists ?? [artist]).map { ArtistRef(ref: "a:\($0)", name: $0, avatarURL: nil) },
              album: album.map { AlbumRef(ref: "al:\($0)", title: $0) },
              durationMs: 1, coverURL: cover, url: nil, explicit: false, available: true, plays: nil, tags: nil)
    }

    func testAlbumsOneAlbumTwoServicesOneGroup() {
        let got = OfflineGroups.albums([
            tr("sc:1", "Кино", "Группа крови", cover: "c1"),
            tr("ym:2", "кино", "группа крови"),
            tr("ym:3", "Аквариум", "Радио Африка"),
            tr("sc:4", "Кино", nil),
        ])
        XCTAssertEqual(got.map(\.title), ["Группа крови", "Радио Африка"])
        XCTAssertEqual(got.map(\.subtitle), ["Кино", "Аквариум"])
        XCTAssertEqual(got.map { $0.tracks.map(\.ref) }, [["sc:1", "ym:2"], ["ym:3"]])
        XCTAssertEqual(got[0].cover, "c1")
    }

    func testArtistsFeatGoesToEveryoneRepeatedNameOnce() {
        let got = OfflineGroups.artists([tr("1", "A", nil, artists: ["A", "B", "a"]), tr("2", "B", "X")])
        XCTAssertEqual(got.map(\.title), ["B", "A"])
        XCTAssertEqual(got.map { $0.tracks.map(\.ref) }, [["1", "2"], ["1"]])
    }

    func testArtistsWithoutListUseArtistString() {
        let solo = Track(ref: "1", title: "t", artist: "Solo", artists: [], album: nil, durationMs: 1, coverURL: nil, url: nil,
                         explicit: false, available: true, plays: nil, tags: nil)
        XCTAssertEqual(OfflineGroups.artists([solo]).map(\.title), ["Solo"])
    }

    func testTiesSortByTitle() {
        let got = OfflineGroups.albums([tr("1", "Я", "Яблоко"), tr("2", "А", "Арбуз")])
        XCTAssertEqual(got.map(\.title), ["Арбуз", "Яблоко"])
    }

    func testGroupIdRoundTripKeyWithColonIntact() {
        let id = OfflineGroups.id(.album, "a:b|c")
        let parsed = OfflineGroups.parse(id)
        XCTAssertEqual(parsed?.kind, .album)
        XCTAssertEqual(parsed?.key, "a:b|c")
        XCTAssertNil(OfflineGroups.parse("pl_123"))
        XCTAssertNil(OfflineGroups.parse("offline:playlist:x"))
    }

    func testFindGroupByIdAndSilentWhenGone() {
        let tracks = [tr("1", "Кино", "Звезда"), tr("2", "Кино", "Звезда")]
        let album = OfflineGroups.albums(tracks)[0]
        XCTAssertEqual(OfflineGroups.find(tracks, id: OfflineGroups.id(.album, album.key))?.tracks.count, 2)
        XCTAssertEqual(OfflineGroups.find(tracks, id: OfflineGroups.id(.artist, "кино"))?.title, "Кино")
        XCTAssertNil(OfflineGroups.find(tracks, id: OfflineGroups.id(.artist, "нет такого")))
    }
}
