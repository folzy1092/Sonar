import XCTest
@testable import Sonar

// «Что нового» накопительно — в обоих местах с ПК (`windows/src/lib/update-core.ts`, `mergeChanges`). Общий пример —
// `windows/src/lib/update-changes.fixture.json`: те же записи, границы версий и ожидания, что в vitest.
final class WhatsNewTests: XCTestCase {
    private func fixture() throws -> [String: Any] {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/update-changes.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
    }

    private func entries(_ json: [String: Any]) -> [ReleaseChanges] {
        (json["entries"] as? [[String: Any]] ?? []).map { entry in
            ReleaseChanges(
                version: entry["version"] as? String ?? "",
                sections: (entry["sections"] as? [[String: Any]] ?? []).map {
                    ChangeSection(name: $0["name"] as? String ?? "", items: $0["items"] as? [String] ?? [])
                }
            )
        }
    }

    func testFixtureCases() throws {
        let json = try fixture()
        let all = entries(json)
        let cases = try XCTUnwrap(json["cases"] as? [[String: Any]])
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            let name = c["name"] as? String ?? ""
            let expect = (c["expect"] as? [[String: Any]] ?? []).map {
                MergedChanges(kind: ChangeKind(rawValue: $0["kind"] as? String ?? "") ?? .changed, items: $0["items"] as? [String] ?? [])
            }
            let merged = WhatsNew.merge(all, installed: c["installed"] as? String, target: c["target"] as? String)
            XCTAssertEqual(merged, expect, name)
        }
    }

    func testSectionNamesFromFixture() throws {
        let names = try XCTUnwrap(try fixture()["sectionNames"] as? [String: [String]])
        XCTAssertFalse(names.isEmpty)
        for (kind, list) in names {
            for name in list {
                XCTAssertEqual(WhatsNew.kind(of: name).rawValue, kind, name)
            }
        }
    }

    func testCompareVersions() {
        XCTAssertEqual(WhatsNew.compareVersions("0.1.0", "0.1.0"), 0)
        XCTAssertGreaterThan(WhatsNew.compareVersions("0.1.1", "0.1.0"), 0)
        XCTAssertLessThan(WhatsNew.compareVersions("0.2.0", "0.10.0"), 0)
        XCTAssertGreaterThan(WhatsNew.compareVersions("v1.0", "0.9.9"), 0)
        XCTAssertEqual(WhatsNew.compareVersions("1.0", "1.0.0"), 0)
    }

    /// Экран обновления: типизированные пункты — по своим разделам, обычные — «Изменено», пропущенные сборки слиты.
    func testReleaseMergesSkippedBuilds() {
        var release = UpdateRelease(build: 12, version: "0.2.0", title: nil, pageURL: UpdateFeed.releasesPageURL, notes: "")
        release.changelog = [
            ChangelogEntry(build: 12, date: "", version: "0.2.0", items: ["Правка"], newItems: ["Друзья"], fixedItems: ["Крэш"]),
            ChangelogEntry(build: 11, date: "", version: "0.1.9", items: [], newItems: ["друзья ", "Чарты"], fixedItems: ["Крэш"]),
        ]
        XCTAssertEqual(release.whatsNew, [
            MergedChanges(kind: .added, items: ["Друзья", "Чарты"]),
            MergedChanges(kind: .changed, items: ["Правка"]),
            MergedChanges(kind: .fixed, items: ["Крэш"]),
        ])
    }

    /// Записи объявленной сборки в истории нет — её заметки с сервера идут первыми; записей нет совсем — пусто.
    func testReleaseNotesFallbackAndEmpty() {
        var release = UpdateRelease(build: 13, version: "0.2.1", title: nil, pageURL: UpdateFeed.releasesPageURL, notes: "- Новая правка\n• Ещё одна\n")
        release.changelog = [ChangelogEntry(build: 12, date: "", version: "0.2.0", items: ["Старое"])]
        XCTAssertEqual(release.whatsNew, [MergedChanges(kind: .changed, items: ["Новая правка", "Ещё одна", "Старое"])])
        release.changelog = []
        XCTAssertEqual(release.whatsNew, [MergedChanges(kind: .changed, items: ["Новая правка", "Ещё одна"])])
        release.notes = ""
        XCTAssertEqual(release.whatsNew, [])
    }
}
