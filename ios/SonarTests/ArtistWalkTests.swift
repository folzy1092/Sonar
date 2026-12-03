import XCTest
@testable import Sonar

/// «Прогулка» от исполнителя: те же правила, что у ПК `lib/artist-map/walk.test.ts`.
final class ArtistWalkTests: XCTestCase {
    private func track(_ ref: String, available: Bool = true) -> Track {
        Track(ref: ref, title: "T\(ref)", artist: "A", artists: [ArtistRef(ref: "sca:1", name: "A")], album: nil,
              durationMs: 1000, coverURL: nil, url: nil, explicit: false, available: available, plays: nil, tags: nil)
    }

    private func artist(_ ref: String) -> Artist {
        Artist(ref: ref, name: "N\(ref)", avatarURL: nil, followers: nil, url: nil)
    }

    func testNextStopTakesFirstFreshNeighborOfLastStop() {
        var walk = ArtistWalk()
        walk.arrive("a", neighbors: [artist("b"), artist("c")])
        XCTAssertEqual(walk.nextStop()?.ref, "b")
        walk.arrive("b", neighbors: [artist("a"), artist("d")])
        XCTAssertEqual(walk.nextStop()?.ref, "d", "назад к пройденной не идём")
    }

    func testDeadEndStepsBackAlongTrail() {
        var walk = ArtistWalk()
        walk.arrive("a", neighbors: [artist("b"), artist("c")])
        walk.arrive("b", neighbors: [artist("a")])
        XCTAssertEqual(walk.nextStop()?.ref, "c", "у последней все пройдены — соседи предыдущей")
        walk.mark("c")
        XCTAssertNil(walk.nextStop(), "идти некуда — конец")
        XCTAssertNil(ArtistWalk().nextStop())
    }

    func testEmptyRefIsNotAStop() {
        var walk = ArtistWalk()
        walk.arrive("a", neighbors: [artist(""), artist("b")])
        XCTAssertEqual(walk.nextStop()?.ref, "b")
    }

    func testPickSkipsServedDuplicatesAndKeepsLimit() {
        var walk = ArtistWalk()
        let list = ["1", "2", "2", "3", "4", "5", "6"].map { track($0) }
        XCTAssertEqual(walk.pick(list).map(\.ref), ["1", "2", "3", "4"])
        XCTAssertEqual(walk.pick(list).map(\.ref), ["5", "6"], "сыгранные второй раз не попадают")
        XCTAssertEqual(walk.pick(list, limit: 2), [])
    }

    func testPickDropsUnavailableAndSkipped() {
        var walk = ArtistWalk()
        let list = [track("1"), track("2", available: false), track("3"), track("4")]
        XCTAssertEqual(walk.pick(list, skip: { $0.ref == "3" }).map(\.ref), ["1", "4"])
    }
}
