import XCTest
@testable import Sonar

// История сборок с сервера (`GET /api/updates/ios/history`) — в обоих местах с ПК (`windows/src/lib/update-core.ts`,
// `parseServerHistory`). Общий пример — `windows/src/lib/update-history.fixture.json`: тот же ответ и те же ожидания, что в vitest.
final class UpdateHistoryTests: XCTestCase {
    private func fixture() throws -> [String: Any] {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/update-history.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
    }

    private func body(_ object: Any) throws -> Data {
        try JSONSerialization.data(withJSONObject: object, options: [.fragmentsAllowed])
    }

    func testServerAnswerBecomesEntriesNewestFirst() throws {
        let json = try fixture()
        let entries = try XCTUnwrap(ChangelogEntry.parseServerHistory(body(json["response"] as Any)))
        let expect = try XCTUnwrap(json["expect"] as? [[String: Any]])
        XCTAssertEqual(entries.count, expect.count)
        for (entry, want) in zip(entries, expect) {
            let version = want["version"] as? String
            XCTAssertEqual(entry.version, version)
            XCTAssertEqual(entry.build, want["build"] as? Int, version ?? "")
            XCTAssertEqual(entry.date, want["date"] as? String, version ?? "")
            XCTAssertEqual(entry.newItems, want["added"] as? [String], version ?? "")
            XCTAssertEqual(entry.items, want["changed"] as? [String], version ?? "")
            XCTAssertEqual(entry.fixedItems, want["fixed"] as? [String], version ?? "")
        }
    }

    func testServerEntriesFeedWhatsNewThroughChanges() throws {
        let json = try fixture()
        let entries = try XCTUnwrap(ChangelogEntry.parseServerHistory(body(json["response"] as Any)))
        var release = UpdateRelease(build: 53, version: "0.4.2", title: nil, pageURL: UpdateFeed.pageURL(build: 53), notes: "")
        release.changelog = ChangelogEntry.changes(installedBuild: 50, announcedBuild: 53, entries: entries)
        XCTAssertEqual(release.whatsNew, [
            MergedChanges(kind: .added, items: ["Друзья", "Чарты"]),
            MergedChanges(kind: .changed, items: ["Вкладки", "Плеер"]),
            MergedChanges(kind: .fixed, items: ["Крэш"]),
        ])
    }

    func testGarbageAndEmptyAnswerMeanFallbackToGitHub() throws {
        let unusable = try XCTUnwrap(try fixture()["unusable"] as? [Any])
        XCTAssertFalse(unusable.isEmpty)
        for bad in unusable {
            XCTAssertNil(ChangelogEntry.parseServerHistory(try body(bad)), "\(bad)")
        }
        XCTAssertNil(ChangelogEntry.parseServerHistory(Data("не json".utf8)))
    }
}
