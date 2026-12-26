import XCTest
@testable import Sonar

// Короткая память последних треков (docs/COMMUNITY.md Э8) — порт тестов `windows/src-tauri/src/recent_cache/plan.rs`.
// Общий пример — `windows/src/lib/recent-cache.fixture.json`: кольцо, что оставить и что удалить, совпадают с ПК.

final class RecentCacheTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/recent-cache.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    private func strings(_ v: JSONValue) -> [String] {
        v.items.compactMap(\.string)
    }

    func testConstantsMatchPC() throws {
        let f = try fixture()
        XCTAssertEqual(f["limit_bytes"].int.map { Int64($0) }, RecentCachePlan.limitBytes)
        XCTAssertEqual(f["back"].int, RecentCachePlan.back)
        XCTAssertEqual(f["ahead"].int, RecentCachePlan.ahead)
    }

    func testFixtureCasesMatchPC() throws {
        let cases = try fixture()["cases"].items
        XCTAssertGreaterThanOrEqual(cases.count, 8)
        for c in cases {
            let name = c["name"].string ?? "?"
            let files = c["files"].items.map { RecentCachePlan.File(ref: $0["ref"].string ?? "", bytes: Int64($0["bytes"].int ?? 0)) }
            let got = RecentCachePlan.plan(queue: strings(c["queue"]), pos: c["pos"].int ?? -1, history: strings(c["history"]),
                                           files: files, limit: Int64(c["limit"].int ?? 0))
            XCTAssertEqual(got.ring, strings(c["ring"]), "\(name): ring")
            XCTAssertEqual(got.keep, strings(c["keep"]), "\(name): keep")
            XCTAssertEqual(got.drop, strings(c["drop"]), "\(name): drop")
        }
    }

    func testOwnedRecentFilesCountAgainstCapAndRetireWithoutLeaking() {
        let refs = ["a", "b", "c", "d", "e", "old"]
        let files = refs.map { RecentCachePlan.File(ref: $0, bytes: 10) }
        let pinned = RecentCachePlan.plan(queue: ["b", "c", "d", "e"], pos: 0, history: ["a", "b"],
            files: files, limit: 30, pinned: ["a", "b"])
        XCTAssertEqual(pinned.keep, ["b", "c", "a"])
        XCTAssertEqual(pinned.drop, ["d", "e", "old"])
        let released = RecentCachePlan.plan(queue: ["b", "c", "d", "e"], pos: 0, history: ["a", "b"],
            files: files, limit: 30, pinned: ["b"])
        XCTAssertEqual(released.keep, ["b", "c", "d"])
        XCTAssertTrue(released.drop.contains("a"))
        let cap = RecentCachePlan.plan(queue: ["b", "c", "d"], pos: 0, history: [],
            files: files, limit: 10, pinned: ["a", "b"])
        XCTAssertEqual(cap.keep, ["b", "a"], "only exact owned files may temporarily exceed cap")
        let count = RecentCachePlan.plan(queue: refs, pos: 3, history: ["a", "b", "c", "d"],
            files: files, pinned: ["a", "d"])
        XCTAssertEqual(Set(count.keep).count, count.keep.count)
        XCTAssertLessThanOrEqual(count.keep.count, 1 + RecentCachePlan.back + RecentCachePlan.ahead + 2)
    }

    func testNeverMoreThanFive() {
        let queue = (0..<20).map { "t\($0)" }
        let files = queue.map { RecentCachePlan.File(ref: $0, bytes: 1) }
        let plan = RecentCachePlan.plan(queue: queue, pos: 10, history: Array(queue[...10]), files: files)
        XCTAssertEqual(plan.keep.count, 1 + RecentCachePlan.back + RecentCachePlan.ahead)
        XCTAssertEqual(plan.drop.count, 20 - 5)
    }
}
