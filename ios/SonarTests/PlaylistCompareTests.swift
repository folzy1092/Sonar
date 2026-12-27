import XCTest
@testable import Sonar

final class PlaylistCompareTests: XCTestCase {
    private func input(_ refs: [String], limited: Bool = false) -> PlaylistCompare.Input {
        .init(name: "Список", tracks: refs.map { makeTrack($0, "Автор", title: "Песня") }, limited: limited)
    }

    func testVersionsAndRepeatedPlaces() {
        let a = input(["sc:1", "sc:2", "sc:1", "sc:3", "sc:3"])
        let b = input(["sc:2", "sp:1", "sc:1", "sp:1", "sc:1"])
        let distinct = PlaylistCompare(a, b, repeats: false)
        XCTAssertEqual(distinct[.common].map(\.ref), ["sc:1", "sc:2"])
        XCTAssertEqual(distinct[.first].map(\.ref), ["sc:3"])
        XCTAssertEqual(distinct[.second].map(\.ref), ["sp:1"])
        XCTAssertEqual(distinct[.both].map(\.ref), ["sc:1", "sc:2", "sc:3", "sp:1"])
        let all = PlaylistCompare(a, b, repeats: true)
        XCTAssertEqual(all[.common].map(\.ref), ["sc:1", "sc:2", "sc:1"])
        XCTAssertEqual(all[.first].map(\.ref), ["sc:3", "sc:3"])
        XCTAssertEqual(all[.second].map(\.ref), ["sp:1", "sp:1"])
        XCTAssertEqual(all[.both], a.tracks + b.tracks)
    }

    func testLimitBeforeDedupeAndEmptyList() {
        let a = input(Array(repeating: "sc:1", count: 500) + ["sc:2"], limited: true)
        let b = input(["sc:2"])
        let result = PlaylistCompare(a, b, repeats: false)
        XCTAssertEqual(result.excluded, 1)
        XCTAssertTrue(result[.common].isEmpty)
        XCTAssertEqual(result[.second], b.tracks)
        XCTAssertTrue(PlaylistCompare(input([]), input([]), repeats: true)[.both].isEmpty)
    }
}
