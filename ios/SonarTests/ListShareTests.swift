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
                                     artist: c["artist"].string, cover: c["cover"].string)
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
