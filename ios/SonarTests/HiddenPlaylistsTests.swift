import XCTest
@testable import Sonar

/// «Скрыть от других» у своего плейлиста (`privacy.hidden_playlists`): переключение id и синк массив ⇄ строка.
@MainActor
final class HiddenPlaylistsTests: XCTestCase {
    private func settings() -> SettingsStore {
        SettingsStore(storage: UserDefaults(suiteName: "hidden-playlists-\(UUID().uuidString)")!)
    }

    func testToggleAddsAndRemovesWithoutDuplicates() {
        let first = HiddenPlaylists.toggled([], id: "a")
        XCTAssertEqual(first.ids, ["a"])
        XCTAssertTrue(first.hidden)
        let second = HiddenPlaylists.toggled(first.ids, id: "b")
        XCTAssertEqual(second.ids, ["a", "b"])
        let third = HiddenPlaylists.toggled(second.ids, id: "a")
        XCTAssertEqual(third.ids, ["b"])
        XCTAssertFalse(third.hidden)
        // повторы в исходном списке не размножаются
        XCTAssertEqual(HiddenPlaylists.toggled(["a", "a", "b"], id: "c").ids, ["a", "b", "c"])
        XCTAssertEqual(HiddenPlaylists.toggled(["a", "a", "b"], id: "a").ids, ["b"])
    }

    func testToggleWritesSettingAndSyncs() {
        let s = settings()
        XCTAssertFalse(HiddenPlaylists.isHidden("p1", in: s))
        XCTAssertTrue(HiddenPlaylists.toggle("p1", in: s))
        XCTAssertTrue(HiddenPlaylists.isHidden("p1", in: s))
        XCTAssertTrue(SyncPolicy.settingSyncs(HiddenPlaylists.key), "ключ едет синком, как остальная приватность")
        // на сервер уходит массив строк, как пишет ПК
        let adapter = SettingsSyncAdapter(settings: s)
        XCTAssertEqual(adapter.snapshot(journal: SyncJournal())[SyncKey("setting", HiddenPlaylists.key)], .array([.string("p1")]))
        XCTAssertFalse(HiddenPlaylists.toggle("p1", in: s))
        XCTAssertEqual(adapter.snapshot(journal: SyncJournal())[SyncKey("setting", HiddenPlaylists.key)], .array([]))
    }

    func testIncomingArrayFromPCBecomesString() {
        let s = settings()
        let adapter = SettingsSyncAdapter(settings: s)
        let change = SyncChange(type: "setting", key: HiddenPlaylists.key, value: .array([.string("x"), .int(3), .string("x"), .string("y")]), rev: 1)
        XCTAssertTrue(adapter.apply(change, journal: SyncJournal()))
        XCTAssertTrue(HiddenPlaylists.isHidden("x", in: s))
        XCTAssertTrue(HiddenPlaylists.isHidden("y", in: s))
        XCTAssertEqual(HiddenPlaylists.ids(s.value(HiddenPlaylists.key)), ["x", "y"])
        // пустой массив с ПК — «никто не скрыт»
        XCTAssertTrue(adapter.apply(SyncChange(type: "setting", key: HiddenPlaylists.key, value: .array([]), rev: 2), journal: SyncJournal()))
        XCTAssertEqual(HiddenPlaylists.ids(s.value(HiddenPlaylists.key)), [])
        XCTAssertEqual(HiddenPlaylists.decode("не json"), [])
    }

    func testIncomingGarbageIsNotApplied() {
        let s = settings()
        HiddenPlaylists.toggle("keep", in: s)
        let adapter = SettingsSyncAdapter(settings: s)
        for junk in [JSONValue.int(5), .bool(true), .object([:])] {
            let change = SyncChange(type: "setting", key: HiddenPlaylists.key, value: junk, rev: 3)
            XCTAssertFalse(adapter.apply(change, journal: SyncJournal()))
        }
        XCTAssertEqual(HiddenPlaylists.ids(s.value(HiddenPlaylists.key)), ["keep"], "мусор не стирает список")
    }
}
