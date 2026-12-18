import XCTest
@testable import Sonar

final class FirstArtistsTests: XCTestCase {
    private func credit(_ n: Int, name: String = "Same", prefix: String = "sca") -> ArtistRef {
        ArtistRef(ref: "\(prefix):\(n)", name: name, avatarURL: nil)
    }

    private func track(_ n: Int, _ credits: [ArtistRef], available: Bool = true) -> Track {
        Track(ref: "sc:\(n)", title: "Track \(n)", artist: "Uploader", artists: credits, album: nil, durationMs: 200_000,
              coverURL: nil, url: nil, explicit: false, available: available, plays: nil, tags: nil)
    }

    func testCountsOnlyUniqueTracksAndValidCredits() {
        let a = credit(1), b = credit(2), unknown = credit(0), different = credit(7, prefix: "yma")
        let rows = StarterArtistCatalog.liked([
            track(1, [a, b, b, unknown]), track(1, [a, b]), track(2, [b, different]), track(3, [a], available: false),
        ], source: .sc)
        XCTAssertEqual(rows.map(\.id), [b.ref, a.ref])
        XCTAssertEqual(rows.first?.example, "Track 1")
    }

    func testSameNameRemainsASeparateArtist() {
        let a = credit(1), b = credit(2)
        let rows = StarterArtistCatalog.matches(
            [Artist(ref: a.ref, name: a.name, avatarURL: nil, followers: nil, url: nil)],
            tracks: [track(2, [a, b])], source: .sc
        )
        XCTAssertEqual(rows.map(\.id), [a.ref, b.ref])
        XCTAssertEqual(rows.map(\.example), ["Track 2", "Track 2"])
    }
}
