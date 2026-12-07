import XCTest
@testable import Sonar

// Ссылки на плейлист и альбом (docs/PACK_2.md §7) — порт `windows/src/lib/list-share.test.ts`, правила менять в обоих
// местах. Общий пример — `site/src/lib/list-share.fixture.json`: тело запроса, ссылки и снимки сходятся с ПК.

final class ListShareTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("site/src/lib/list-share.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    func testBodyMatchesPC() throws {
        for c in try fixture()["body"].items {
            let items = c["tracks"].items.map {
                ListShare.item(ref: $0["ref"].string, title: $0["title"].string, artist: $0["artist"].string,
                               durationMs: $0["duration_ms"].number, cover: $0["cover_url"].string)
            }
            let got = ListShare.body(kind: c["kind"].string ?? "", name: c["title"].string ?? "", items: items,
                                     artist: c["artist"].string, cover: c["cover"].string,
                                     playlistID: c["playlist_id"].string)
            let want: JSONValue? = c["expect"] == .null ? nil : c["expect"]
            XCTAssertEqual(got, want, c["name"].string ?? "")
        }
    }

    func testLinksMatchPC() throws {
        for c in try fixture()["links"].items {
            XCTAssertEqual(ListShare.code(from: c["input"].string ?? ""), c["code"].string, c["input"].string ?? "")
        }
    }

    func testUrlsMatchPC() throws {
        for c in try fixture()["urls"].items {
            let url = ListShare.url(code: c["code"].string ?? "", lang: c["lang"].string ?? "ru")
            XCTAssertEqual(url?.absoluteString, c["url"].string)
        }
    }

    func testSnapshotsMatchPC() throws {
        for c in try fixture()["snapshots"].items {
            let got = ListShare.snapshot(c["raw"]).map(ListShare.json)
            let want: JSONValue? = c["expect"] == .null ? nil : c["expect"]
            XCTAssertEqual(got, want, c["name"].string ?? "")
        }
    }

    func testTotalOnlyWhenCut() {
        let items = (1...201).map { ListShare.item(ref: "ym:\($0)", title: "Т\($0)", artist: "", durationMs: nil, cover: nil) }
        let body = ListShare.body(kind: "playlist", name: "Много", items: items)
        XCTAssertEqual(body?["total"].int, 201)
        XCTAssertEqual(body?["tracks"].items.count, 200)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мало", items: Array(items.prefix(3)))?["total"].int)
    }

    func testLiveSource() {
        XCTAssertEqual(ListShare.liveSource("pl_01HXYZ-abc"), "pl:pl_01HXYZ-abc")
        XCTAssertEqual(ListShare.liveSource("a:b_c-D9"), "pl:a:b_c-D9")
        XCTAssertNil(ListShare.liveSource(nil))
        XCTAssertNil(ListShare.liveSource(""))
        XCTAssertNil(ListShare.liveSource("pl 1/.."))
        XCTAssertNil(ListShare.liveSource("плейлист"))
        // `pl:` + id — не длиннее 80: 77 знаков id ещё можно, 78 — уже нет
        XCTAssertEqual(ListShare.liveSource(String(repeating: "a", count: 77)), "pl:" + String(repeating: "a", count: 77))
        XCTAssertNil(ListShare.liveSource(String(repeating: "a", count: 78)))
    }

    func testBodySourceOnlyForPlaylist() {
        let items = [ListShare.item(ref: "sc:42", title: "Песня", artist: "Группа", durationMs: nil, cover: nil)]
        XCTAssertEqual(ListShare.body(kind: "playlist", name: "Мой", items: items, playlistID: "pl_1")?["source"].string, "pl:pl_1")
        XCTAssertNil(ListShare.body(kind: "album", name: "Альбом", items: items, playlistID: "pl_1")?["source"].string)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мой", items: items, playlistID: "pl 1")?["source"].string)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мой", items: items)?["source"].string)
    }

    func testPlaylistIDOfSource() {
        XCTAssertEqual(ListShare.playlistID(ofSource: "pl:pl_1"), "pl_1")
        XCTAssertNil(ListShare.playlistID(ofSource: "pl:"))
        XCTAssertNil(ListShare.playlistID(ofSource: "x:pl_1"))
        XCTAssertNil(ListShare.playlistID(ofSource: nil))
    }

    func testSharedSetRoundTrip() {
        XCTAssertEqual(ListShare.parseShared(nil), [])
        XCTAssertEqual(ListShare.parseShared("мусор"), [])
        XCTAssertEqual(ListShare.parseShared("{\"a\":1}"), [])
        XCTAssertEqual(ListShare.parseShared("[\"a\",1,\"b\",\"a\"]"), ["a", "b"])
        let many = (1...600).map { "pl_\($0)" }
        let kept = ListShare.parseShared(ListShare.encodeShared(many))
        XCTAssertEqual(kept.count, 500)
        XCTAssertEqual(kept.first, "pl_101")
        XCTAssertEqual(kept.last, "pl_600")
    }

    @MainActor
    func testLiveRememberAndForget() throws {
        let suite = "ListShareLiveTests"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let live = ListShareLive(defaults: defaults)
        live.remember(source: "pl:pl_1")
        live.remember(source: "pl:pl_1")
        live.remember(source: nil)
        XCTAssertTrue(live.isShared("pl_1"))
        XCTAssertEqual(ListShare.parseShared(defaults.string(forKey: ListShareLive.storageKey)), ["pl_1"])
        XCTAssertTrue(ListShareLive(defaults: defaults).isShared("pl_1"))
        live.forget("pl_1")
        XCTAssertFalse(live.isShared("pl_1"))
        XCTAssertEqual(ListShare.parseShared(defaults.string(forKey: ListShareLive.storageKey)), [])
    }

    @MainActor
    func testLiveClearWipesDefaultsAndIds() throws {
        let suite = "ListShareLiveClearTests"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let live = ListShareLive(defaults: defaults)
        live.remember(source: "pl:pl_1")
        live.remember(source: "pl:pl_2")
        XCTAssertNotNil(defaults.string(forKey: ListShareLive.storageKey))
        live.clear()
        XCTAssertFalse(live.isShared("pl_1"))
        XCTAssertFalse(live.isShared("pl_2"))
        XCTAssertNil(defaults.object(forKey: ListShareLive.storageKey))
        XCTAssertFalse(ListShareLive(defaults: defaults).isShared("pl_1"))
        // после очистки снова можно запоминать
        live.remember(source: "pl:pl_3")
        XCTAssertTrue(live.isShared("pl_3"))
        // очередь пуста — сброс ничего не делает и не падает
        live.flushPending()
    }

    /// Плейлист удалён на другом устройстве (синк `remove`) — живая ссылка про него забывается.
    @MainActor
    func testSyncedRemoveForgetsSharedPlaylist() {
        let store = PlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        let playlist = SonarPlaylist(id: "pl_live_forget", name: "Тест", tracks: [], hidden: false, sourceRef: nil,
                                     createdAt: 1, updatedAt: 1)
        store.applySynced(upsert: [playlist])
        ListShareLive.shared.remember(source: "pl:pl_live_forget")
        defer { ListShareLive.shared.forget("pl_live_forget") }
        XCTAssertTrue(ListShareLive.shared.isShared("pl_live_forget"))
        store.applySynced(upsert: [], remove: ["pl_live_forget"])
        XCTAssertFalse(ListShareLive.shared.isShared("pl_live_forget"))
        XCTAssertNil(store.playlist("pl_live_forget"))
    }

    func testSnapshotTracksPlayable() throws {
        let snap = try XCTUnwrap(ListShare.snapshot(.object([
            "kind": .string("album"), "name": .string("А"),
            "tracks": .array([.object(["ref": .string("sc:5"), "title": .string("Т"), "artist": .string("Кто")])]),
        ])))
        let t = try XCTUnwrap(ListShare.tracks(snap).first)
        XCTAssertEqual(t.ref, "sc:5")
        XCTAssertEqual(t.durationMs, 0)
        XCTAssertTrue(t.available)
        XCTAssertEqual(ListShare.source("Ab3xY9z"), "sonar:p/Ab3xY9z")
    }
}
