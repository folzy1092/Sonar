import XCTest
@testable import Sonar

// Вебхуки (docs/PACK_2.md §8) — порт `windows/src/lib/webhooks.test.ts`. Общий пример —
// `windows/src/lib/webhooks.fixture.json`: разбор, последняя доставка и короткий адрес сходятся с ПК.

final class WebhooksTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/webhooks.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    func testParseMatchesPC() throws {
        for c in try fixture()["parse"].items {
            let name = c["name"].string ?? ""
            let got = Webhooks.parse(c["raw"])
            let want = c["expect"]
            guard !want.isNull else { XCTAssertNil(got, name); continue }
            XCTAssertEqual(got?.id, want["id"].string, name)
            XCTAssertEqual(got?.events, want["events"].items.compactMap(\.string), name)
            XCTAssertEqual(got?.enabled, want["enabled"].bool, name)
            XCTAssertEqual(got?.fails, want["fails"].int, name)
            XCTAssertEqual(got?.discord, want["discord"].bool, name)
        }
    }

    func testLastResultMatchesPC() throws {
        for c in try fixture()["last"].items {
            let got = Webhooks.lastResult(status: c["status"].int, error: c["error"].string, at: c["at"].int.map(Int64.init))
            XCTAssertEqual(got.kind, c["expect"].string, "\(c)")
        }
    }

    func testShortURLMatchesPC() throws {
        for c in try fixture()["short"].items {
            XCTAssertEqual(Webhooks.shortURL(c["url"].string ?? ""), c["expect"].string)
        }
    }

    func testListIsCappedAtMax() {
        let one: JSONValue = .object(["id": .string("a1b2c3d4e5f60718"), "url": .string("https://a.example"), "events": .array([])])
        let raw: JSONValue = .object(["items": .array(Array(repeating: one, count: 5)), "max": .int(3)])
        XCTAssertEqual(Webhooks.list(raw).items.count, 3)
        XCTAssertEqual(Webhooks.list(.string("junk")).max, 3)
    }
}
