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

    /// `sections.removed` сервера → «Удалено»; пункты на экране идут Добавлено → Исправлено → Изменено → Удалено, пустых нет.
    func testRemovedSectionAndGroupOrder() throws {
        let answer: [String: Any] = ["items": [[
            "build": 60, "version": "0.5.0",
            "sections": ["added": ["А"], "changed": ["Ч"], "fixed": ["Ф"], "removed": ["У"]],
        ]]]
        let entry = try XCTUnwrap(ChangelogEntry.parseServerHistory(body(answer))?.first)
        XCTAssertEqual(entry.removedItems, ["У"])
        XCTAssertEqual(entry.groups, [
            MergedChanges(kind: .added, items: ["А"]),
            MergedChanges(kind: .fixed, items: ["Ф"]),
            MergedChanges(kind: .changed, items: ["Ч"]),
            MergedChanges(kind: .removed, items: ["У"]),
        ])
        // только «Удалено» — тоже запись, остальные группы пустые и не показываются
        let only: [String: Any] = ["items": [["build": 61, "sections": ["removed": ["Старое"]]]]]
        let removedOnly = try XCTUnwrap(ChangelogEntry.parseServerHistory(body(only))?.first)
        XCTAssertEqual(removedOnly.groups, [MergedChanges(kind: .removed, items: ["Старое"])])
        var release = UpdateRelease(build: 61, version: nil, title: nil, pageURL: UpdateFeed.pageURL(build: 61), notes: "")
        release.changelog = [removedOnly]
        XCTAssertEqual(release.whatsNew, [MergedChanges(kind: .removed, items: ["Старое"])])
    }

    func testGitHubFallbackPreservesRemovedOnlyAndFiltersOtherPlatforms() throws {
        let json = [
            ["build": 63, "platform": "windows", "removed": ["Только на ПК"]],
            ["build": 62, "platform": "ios", "removed": ["Старое меню"]],
            ["build": 61, "items": ["Общее изменение"]],
        ]
        let entries = ChangelogEntry.parse(try body(json))
        XCTAssertEqual(entries.map(\.build), [62, 61])
        XCTAssertEqual(entries.first?.groups, [MergedChanges(kind: .removed, items: ["Старое меню"])])
        XCTAssertEqual(entries.last?.items, ["Общее изменение"])
    }

    /// Нет `sections` — `notes` CI: без инструкции установки, по типу коммита.
    func testNotesWithoutSectionsAreSplitByCommitType() throws {
        let notes = "Sonar 0.4.0 (1197) для iPhone. Ставится через ESign / Feather своей парой.\nдальше Sonar обновляется сам (Профиль → Автообновление)\n\n- fix(ios): a\n- feat: b\n- docs: c"
        let answer: [String: Any] = ["items": [["build": 1197, "version": "0.4.0", "notes": notes]]]
        let entry = try XCTUnwrap(ChangelogEntry.parseServerHistory(body(answer))?.first)
        XCTAssertEqual(entry.fixedItems, ["A"])
        XCTAssertEqual(entry.newItems, ["B"])
        XCTAssertEqual(entry.items, [])
        XCTAssertEqual(entry.removedItems, [])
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
