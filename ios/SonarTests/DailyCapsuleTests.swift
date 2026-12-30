import XCTest
@testable import Sonar

// «Капсула дня» — порт `windows/src/lib/daily-capsule.test.ts`. Общий пример —
// `windows/src/lib/daily-capsule.fixture.json`: выбор и порядок сходятся с ПК.

final class DailyCapsuleTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/daily-capsule.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    private func tracks(_ v: JSONValue) -> [DuoTrack] {
        v.items.map {
            DuoTrack(ref: $0["ref"].string ?? "", title: $0["title"].string ?? "", artist: $0["artist"].string ?? "",
                     coverURL: $0["cover_url"].string, durationMs: $0["duration_ms"].int ?? 0)
        }
    }

    private func track(_ ref: String) -> Track {
        DuoTrack(ref: ref, title: ref, artist: "A \(ref)", coverURL: nil, durationMs: 1000).track
    }

    func testFixtureMatchesPC() throws {
        let cases = try fixture()["cases"].items
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            let input = c["input"]
            let got = DailyCapsule.pick(day: input["day"].string ?? "", stale: tracks(input["stale"]),
                                        near: tracks(input["near"]), pool: tracks(input["pool"]),
                                        never: input["never"].items.compactMap(\.string))
            let want = c["expect"].items.map { "\($0["ref"].string ?? "")/\($0["slot"].string ?? "")" }
            XCTAssertEqual(got.map { "\($0.track.ref)/\($0.slot.rawValue)" }, want, c["name"].string ?? "")
        }
    }

    func testSameDaySameCapsule() {
        let list = (0..<30).map { DuoTrack(ref: "sc:\($0)", title: "", artist: "a\($0)", coverURL: nil, durationMs: 0) }
        let a = DailyCapsule.pick(day: "2026-12-03", stale: list, near: [], pool: list, never: [])
        let b = DailyCapsule.pick(day: "2026-12-03", stale: list, near: [], pool: list, never: [])
        XCTAssertEqual(a, b)
        XCTAssertEqual(a.count, 15)
        XCTAssertEqual(Set(a.map { $0.track.ref }).count, 15)
    }

    func testNearSelectionPrefersNonLeadingDiscoveriesWithoutLosingSlots() {
        let day = "2026-12-03"
        func list(_ prefix: String, _ count: Int) -> [DuoTrack] {
            (0..<count).map { DuoTrack(ref: "\(prefix):\($0)", title: "", artist: "\(prefix)\($0)", coverURL: nil, durationMs: 0) }
        }
        let stale = list("sc", 6), near = list("ym", 12), pool = list("yt", 3)
        let baseline = DailyCapsule.pick(day: day, stale: stale, near: near, pool: pool, never: [])
        let visible = Set(baseline.filter { $0.slot == .near }.prefix(DailyCapsule.visibleNearCount).map { $0.track.ref })
        let ordered = near.filter { visible.contains($0.ref) } + near.filter { !visible.contains($0.ref) }
        let avoid = Set(ordered.prefix(DailyCapsule.visibleNearCount).map(\.ref))
        let before = DailyCapsule.pick(day: day, stale: stale, near: ordered, pool: pool, never: [])
        XCTAssertEqual(before, baseline)
        let diverse = DailyCapsule.pick(day: day, stale: stale, near: ordered, pool: pool, never: [], avoidNear: avoid)
        XCTAssertEqual(before.filter { avoid.contains($0.track.ref) }.count, 4)
        XCTAssertTrue(diverse.allSatisfy { !avoid.contains($0.track.ref) })
        XCTAssertEqual(diverse.map(\.slot), before.map(\.slot))
        XCTAssertEqual(diverse.count, 15)
        XCTAssertEqual(Set(diverse.map { $0.track.ref }).count, 15)
        XCTAssertEqual(diverse, DailyCapsule.pick(day: day, stale: stale, near: ordered, pool: pool, never: [], avoidNear: avoid))
        let short = Array(ordered.prefix(2)), all = Set(short.map(\.ref))
        XCTAssertEqual(DailyCapsule.pick(day: day, stale: stale, near: short, pool: pool, never: [], avoidNear: all),
                       DailyCapsule.pick(day: day, stale: stale, near: short, pool: pool, never: []))
    }

    func testStaleOrderSkipsRecentAndPutsNeverPlayedFirst() {
        let day = 86_400_000
        let now = 100 * day
        let liked = ["a", "b", "c", "d"].map(track)
        let last: [String: Int] = ["a": now - 5 * day, "b": now - 60 * day, "c": now - 40 * day]
        let order = DailyCapsule.staleOrder(liked: liked, last: { last[$0] }, now: now)
        XCTAssertEqual(order.map(\.ref), ["d", "b", "c"])
    }

    func testDayIsLocal() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 3 * 3600)!
        // 2026-12-03 22:30 UTC — в UTC+3 уже 4-е
        let date = Date(timeIntervalSince1970: 1_796_337_000)
        XCTAssertEqual(DailyCapsule.day(date, calendar: calendar), "2026-12-04")
    }
}
