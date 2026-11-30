import XCTest
@testable import Sonar

/// Страница исполнителя (IOS_COMPACT Э6): числа на языке Sonar, сортировка «Все треки», разбор страниц, «Похожие».
final class ArtistPageTests: XCTestCase {
    private func track(_ ref: String, title: String = "T", plays: Int? = nil, ms: Int = 1000, artists: [String] = ["sca:1"]) -> Track {
        Track(ref: ref, title: title, artist: "A", artists: artists.map { ArtistRef(ref: $0, name: "N\($0)") }, album: nil,
              durationMs: ms, coverURL: nil, url: nil, explicit: false, available: true, plays: plays, tags: nil)
    }

    func testCompactNumberFollowsSonarLanguage() {
        let ru = CompactNumber.format(109_300, lang: .ru).replacingOccurrences(of: "\u{00A0}", with: " ")
        XCTAssertTrue(ru.hasPrefix("109,3"), ru)
        XCTAssertEqual(CompactNumber.format(109_300, lang: .en), "109.3K")
        XCTAssertEqual(CompactNumber.format(337, lang: .en), "337")
        XCTAssertTrue(CompactNumber.format(1_234_000, lang: .uk).hasPrefix("1,2"))
        XCTAssertTrue(CompactNumber.format(71_640, lang: .pl).hasPrefix("71,6"))
        XCTAssertFalse(CompactNumber.format(71_640, lang: .es).isEmpty)
        XCTAssertFalse(CompactNumber.format(71_640, lang: .de).isEmpty)
    }

    func testSorts() {
        let list = [
            ArtistTrack(track: track("sc:1", title: "b", plays: 5, ms: 300), released: "2024-01-01"),
            ArtistTrack(track: track("sc:2", title: "a", plays: 50, ms: 100), released: "2025-06-01"),
            ArtistTrack(track: track("sc:3", title: "c", plays: nil, ms: 200), released: nil),
        ]
        XCTAssertEqual(ArtistTrackSort.popular.apply(list).map(\.track.ref), ["sc:2", "sc:1", "sc:3"])
        XCTAssertEqual(ArtistTrackSort.newest.apply(list).map(\.track.ref), ["sc:2", "sc:1", "sc:3"])
        XCTAssertEqual(ArtistTrackSort.title.apply(list).map(\.track.ref), ["sc:2", "sc:1", "sc:3"])
        XCTAssertEqual(ArtistTrackSort.duration.apply(list).map(\.track.ref), ["sc:1", "sc:3", "sc:2"])
    }

    func testYandexTracksPageReadsReleaseDate() throws {
        let json = try JSONValue(data: Data("""
        [{"id": 1, "title": "One", "durationMs": 1000, "artists": [{"id": 7, "name": "X"}],
          "albums": [{"id": 9, "title": "Al", "releaseDate": "2023-04-05T00:00:00+03:00"}], "available": true},
         {"id": 2, "title": "Two", "durationMs": 1000, "artists": [{"id": 7, "name": "X"}],
          "albums": [{"id": 9, "title": "Al", "year": 2019}], "available": true}]
        """.utf8))
        let page = Yandex.artistTracksPage(json.items)
        XCTAssertEqual(page.map(\.released), ["2023-04-05", "2019-01-01"])
    }

    func testSimilarPutsSharedTracksFirst() {
        let tracks = [
            track("sc:1", artists: ["sca:1", "sca:2"]),
            track("sc:2", artists: ["sca:3", "sca:1"]),
            track("sc:3", artists: ["sca:1", "sca:3"]),
            track("sc:3", artists: ["sca:1", "sca:3"]), // тот же трек дважды (Любимые + история) — один раз
            track("sc:4", artists: ["sca:9"]),
        ]
        let own = SimilarArtists.fromTracks(tracks, artistRef: "sca:1")
        XCTAssertEqual(own.map(\.artist.ref), ["sca:3", "sca:2"])
        XCTAssertEqual(own.map(\.shared), [2, 1])
        let service = [Artist(ref: "sca:2", name: "dup"), Artist(ref: "sca:5", name: "new"), Artist(ref: "sca:1", name: "self")]
        XCTAssertEqual(SimilarArtists.merge(own: own.map(\.artist), service: service, artistRef: "sca:1").map(\.ref),
                       ["sca:3", "sca:2", "sca:5"])
    }

    /// Та же фикстура, что у ПК (`store/artist_saved.rs`): Любимые → чаще слушал → остальное, шапка из трека или подписки.
    func testSavedPageOrderMatchesDesktop() {
        // как ПК `liked_then_played_then_last_played_and_header_from_catalog`
        let a1 = ["sca:1"], both = ["sca:2", "sca:1"], other = ["sca:2"]
        let liked = [track("sc:3", artists: a1)]
        let recent = [track("sc:6", artists: a1), track("sc:5", artists: a1), track("sc:4", artists: other),
                      track("sc:2", artists: both)]
        let play = { (ref: String) in PlaySignal(ref: ref, artists: [], kind: .play, weight: 1, at: Date()) }
        let plays = SavedArtistPage.playCounts([
            play("sc:2"), play("sc:2"), play("sc:5"), play("sc:6"),
            PlaySignal(ref: "sc:6", artists: [], kind: .skip, weight: 1, at: Date()),
        ])
        let page = SavedArtistPage.build(artistRef: "sca:1", liked: liked, recent: recent, plays: plays, followed: nil)
        XCTAssertEqual(page?.tracks.map(\.ref), ["sc:3", "sc:2", "sc:6", "sc:5"])
        XCTAssertEqual(page?.artist.name, "Nsca:1")
        let full = Artist(ref: "sca:1", name: "A full", avatarURL: nil, followers: 5, url: nil)
        let followed = SavedArtistPage.build(artistRef: "sca:1", liked: liked, recent: recent, plays: plays, followed: full)
        XCTAssertEqual(followed?.artist.followers, 5)
        XCTAssertNil(SavedArtistPage.build(artistRef: "sca:9", liked: liked, recent: recent, plays: plays, followed: nil))
    }
}
