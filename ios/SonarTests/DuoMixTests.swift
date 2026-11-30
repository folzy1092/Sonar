import XCTest
@testable import Sonar

// «Микс на двоих» (docs/PACK_2.md §11) — порт `windows/src/lib/duo-mix.test.ts`. Общий пример —
// `windows/src/lib/duo-mix.fixture.json`: хэш, генератор, сид и порядок микса сходятся с ПК.

final class DuoMixTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/duo-mix.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    private func tracks(_ v: JSONValue) -> [DuoTrack] {
        v.items.map {
            DuoTrack(ref: $0["ref"].string ?? "", title: $0["title"].string ?? "", artist: $0["artist"].string ?? "",
                     coverURL: $0["cover_url"].string, durationMs: $0["duration_ms"].int ?? 0)
        }
    }

    func testHashMatchesPC() throws {
        for c in try fixture()["hash"].items {
            XCTAssertEqual(Int(DuoMix.fnv1a(c["s"].string ?? "")), c["h"].int, c["s"].string ?? "")
        }
    }

    func testRngMatchesPC() throws {
        let r = try fixture()["rng"]
        let next = DuoMix.rng(UInt32(r["seed"].int ?? 0))
        for want in r["first"].items {
            XCTAssertEqual(next(), want.number ?? -1, accuracy: 1e-15)
        }
    }

    func testSeedMatchesPC() throws {
        let s = try fixture()["seed"]
        XCTAssertEqual(DuoMix.seed(day: s["day"].string ?? "", s["a"].string ?? "", s["b"].string ?? ""), s["expect"].string)
    }

    func testMixMatchesPC() throws {
        for c in try fixture()["cases"].items {
            let i = c["input"]
            var near: [String: [String]] = [:]
            if case let .object(map) = i["near"] {
                for (k, v) in map { near[k] = v.items.compactMap(\.string) }
            }
            let input = DuoInput(day: i["day"].string ?? "", me: i["me"].string ?? "", friend: i["friend"].string ?? "",
                                 mine: tracks(i["mine"]), theirs: tracks(i["theirs"]),
                                 theirArtists: i["theirArtists"].items.compactMap(\.string), near: near,
                                 extra: tracks(i["extra"]), never: i["never"].items.compactMap(\.string))
            let got = DuoMix.mix(input, size: c["size"].int ?? DuoMix.size).map(\.ref)
            XCTAssertEqual(got, c["expect"].items.compactMap(\.string), c["name"].string ?? "")
        }
    }

    func testKeyKeepsLettersAndDigits() {
        XCTAssertEqual(DuoMix.key("  Тест-Артист 2 "), "тестартист2")
        XCTAssertEqual(DuoMix.key("!!!"), "")
    }
}
