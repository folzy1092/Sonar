import XCTest
@testable import Sonar

// Коррекция наушников AutoEq (docs/PACK_2.md §2) — порт `headphones.test.ts`, менять — в обоих местах. Общий пример —
// `windows/src/player/headphones.fixture.json`: отклик в дБ на iPhone совпадает с ПК.

final class HeadphoneEQTests: XCTestCase {
    private func fixture() throws -> (profile: HeadphoneProfile, freqs: [Double], expected: [Double], rate: Double) {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/player/headphones.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        let json = try JSONValue(data: Data(contentsOf: url))
        let profile = try XCTUnwrap(HeadphoneEQ.parse(json["profile"]))
        return (profile, json["freqs"].items.compactMap(\.number), json["expected_db"].items.compactMap(\.number),
                json["sample_rate"].number ?? 48000)
    }

    func testFixtureSameResponseAsPC() throws {
        let f = try fixture()
        XCTAssertEqual(f.profile.filters.count, 10)
        let got = HeadphoneEQ.responseDb(f.profile, freqs: f.freqs, sampleRate: f.rate)
        XCTAssertEqual(got.count, f.expected.count)
        for (g, e) in zip(got, f.expected) { XCTAssertEqual(g, e, accuracy: 0.01) }
    }

    func testRejectsJunk() throws {
        let bad = [
            #"{"id":"a","name":"x","source":"s","preamp_db":-90,"filters":[{"type":"PK","fc":100,"q":1,"gain_db":1}]}"#,
            #"{"id":"a","name":"x","source":"s","preamp_db":-3,"filters":[]}"#,
            #"{"id":"a","name":"x","source":"s","preamp_db":-3,"filters":[{"type":"BP","fc":100,"q":1,"gain_db":1}]}"#,
            #"{"id":"a","name":"x","source":"s","preamp_db":-3,"filters":[{"type":"PK","fc":5,"q":1,"gain_db":1}]}"#,
        ]
        for raw in bad { XCTAssertNil(HeadphoneEQ.parse(Data(raw.utf8)), raw) }
        XCTAssertNil(HeadphoneEQ.stored(""))
    }

    func testStoredRoundTrip() throws {
        let p = try fixture().profile
        XCTAssertEqual(HeadphoneEQ.stored(HeadphoneEQ.encode(p)), p)
        XCTAssertEqual(HeadphoneEQ.encode(nil), "")
    }

    func testPeakAndPreamp() {
        let p = HeadphoneProfile(id: "a", name: "x", source: "s", form: nil, preampDb: -4,
                                 filters: [HeadphoneFilter(type: .pk, fc: 1000, q: 1, gainDb: 6)])
        XCTAssertEqual(HeadphoneEQ.responseDb(p, freqs: [1000])[0], 2, accuracy: 0.01)
        XCTAssertEqual(HeadphoneEQ.preampGain(p), pow(10, -0.2), accuracy: 1e-9)
        XCTAssertTrue(HeadphoneEQ.biquads(p, sampleRate: 1500)[0].isIdentity, "выше Найквиста — без фильтра")
        XCTAssertFalse(SyncPolicy.settingSyncs(HeadphoneEQ.key), "наушники у каждого устройства свои")
    }
}
