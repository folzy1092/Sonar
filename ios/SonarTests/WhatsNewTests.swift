import XCTest
@testable import Sonar

// «Что нового» накопительно — в обоих местах с ПК (`windows/src/lib/update-core.ts`, `mergeChanges`). Общий пример —
// `windows/src/lib/update-changes.fixture.json`: те же записи, границы версий и ожидания, что в vitest.
final class WhatsNewTests: XCTestCase {
    func testInstalledRangeCardIncludesOnlyTheOneFontFix() throws {
        let data = Data(#"{"build":11,"version":"1.2.0","notes_scope":"installed_range","notes":"Исправлено:\n- Исправлен шрифт.","pinned":true}"#.utf8)
        let manifest = try XCTUnwrap(UpdateManifest.parse(data))
        guard case let .available(release) = UpdateStatus.from(manifest: manifest, installedBuild: 10) else {
            return XCTFail("No update")
        }
        XCTAssertTrue(release.hasRangeNotes)
        XCTAssertEqual(release.whatsNew.flatMap { $0.items }, ["Исправлен шрифт."])
    }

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

    func testRemovedSectionNames() {
        for name in ["Удалено", "удалено:", "Убрано", "Убраны", "Убрали", "Removed", "removed.", "deleted"] {
            XCTAssertEqual(WhatsNew.kind(of: name), .removed, name)
        }
        XCTAssertEqual(ChangeKind.displayOrder, [.added, .fixed, .changed, .removed])
    }

    /// Тело релиза CI: инструкция установки не попадает в пункты, тип коммита срезается и раскладывает по разделам.
    func testNoteLinesDropInstallTextAndSplitByCommitType() {
        let body = "Sonar 0.4.0 (1197) для iPhone. Ставится через ESign / Feather своей парой P12 + mobileprovision;\nдальше Sonar обновляется сам (Профиль → Автообновление)\n\n- fix(ios): a\n- feat: b\n- docs: c"
        XCTAssertEqual(WhatsNew.noteLines(body), NoteLines(added: ["B"], changed: [], fixed: ["A"]))
        // служебные и слияния — мимо; перф и обычный текст — «Изменено»; «iPhone …» не превращается в «IPhone …»
        let more = "- ci: x [skip ci]\n- Merge branch main\n- perf(player): быстрее старт\n- Обычная правка\n- fix: iPhone не падает"
        XCTAssertEqual(WhatsNew.noteLines(more), NoteLines(added: [], changed: ["Быстрее старт", "Обычная правка"], fixed: ["iPhone не падает"]))
        // нет строк списка — берём строки как есть, кроме инструкции установки
        XCTAssertEqual(WhatsNew.noteLines("Новый плеер\nСтавится через ESign").changed, ["Новый плеер"])
        XCTAssertTrue(WhatsNew.noteLines("").isEmpty)
    }

    /// Экран «Что нового»: заметки объявленной сборки без записи в истории раскладываются по разделам.
    func testWhatsNewFromCINotes() {
        let release = UpdateRelease(build: 5, version: "0.4.0", title: nil, pageURL: UpdateFeed.releasesPageURL,
                                    notes: "Ставится через ESign\n- fix: a\n- feat: b")
        XCTAssertEqual(release.whatsNew, [
            MergedChanges(kind: .added, items: ["B"]),
            MergedChanges(kind: .fixed, items: ["A"]),
        ])
    }

    /// Сервер пишет notes с заголовками разделов: пункты идут в раздел заголовка, он сильнее типа коммита.
    func testNoteLinesWithSectionHeaders() {
        let notes = "Добавлено:\n- X\n- fix: Ф\n\nИсправлено:\n- Y\n\nИзменено:\n- Ч\n- feat: Н\n\nУдалено:\n- Z\n- docs: служебное"
        XCTAssertEqual(WhatsNew.noteLines(notes), NoteLines(added: ["X", "Ф"], changed: ["Ч", "Н"], fixed: ["Y"], removed: ["Z"]))
        // заголовок без двоеточия, «Убраны:» → removed, «Changes» → changed; вступление без маркера отброшено
        let loose = "Sonar 0.5.0 для iPhone.\nУбраны:\n- Старый экран\nChanges\n- Новый вид\nremoved.\n- Ещё"
        XCTAssertEqual(WhatsNew.noteLines(loose), NoteLines(added: [], changed: ["Новый вид"], fixed: [], removed: ["Старый экран", "Ещё"]))
        // без заголовков — по типу коммита, как раньше
        XCTAssertEqual(WhatsNew.noteLines("- feat: a\n- fix: b"), NoteLines(added: ["A"], changed: [], fixed: ["B"]))
        XCTAssertFalse(WhatsNew.noteLines("Удалено:\n- Z").isEmpty)
    }

    /// История с сервера без `sections`: заголовки в notes раскладывают пункты, в том числе в «Удалено»;
    /// «Что нового» для объявленной сборки без записи в истории показывает все четыре раздела.
    func testNotesWithHeadersReachRemovedGroup() {
        let notes = "Добавлено:\n- Плеер\n\nУдалено:\n- Старый экран"
        let release = UpdateRelease(build: 9, version: "0.5.0", title: nil, pageURL: UpdateFeed.releasesPageURL, notes: notes)
        XCTAssertEqual(release.whatsNew, [
            MergedChanges(kind: .added, items: ["Плеер"]),
            MergedChanges(kind: .removed, items: ["Старый экран"]),
        ])
    }
}
