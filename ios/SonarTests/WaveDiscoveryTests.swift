import Foundation
import XCTest
@testable import Sonar

final class WaveDiscoveryTests: XCTestCase {
    func testSharedFixture() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/wave-discovery.tsv")
        let fixture = try String(contentsOf: url, encoding: .utf8)
        let rows = fixture.split(separator: "\n").filter { !$0.hasPrefix("#") }
        XCTAssertFalse(rows.isEmpty)
        for row in rows {
            let fields = row.split(separator: " ")
            let values = fields.dropFirst().compactMap { Int($0) }
            XCTAssertEqual(values.count, 5)
            let ranked = (0..<(values[1] + values[2])).map { i in
                WaveDiscovery.Choice(reference: String(i), artist: String(i), seed: nil, known: i < values[1],
                                     fresh: false, forgotten: (1...3).contains(i))
            }
            let out = WaveDiscovery(String(fields[0])).order(ranked, count: values[0], served: [:], tail: [],
                                                             artistCap: 2, sessionCap: 4, seedCap: 4)
            XCTAssertEqual(out.count, values[3], String(row))
            XCTAssertEqual(out.filter { $0 >= values[1] }.count, values[4], String(row))
            XCTAssertEqual(Set(out).count, out.count, String(row))
        }
    }

    func testFreshBeforeBackfillAndConstraints() {
        let specs = [("a", "A", false, true), ("a", "A", false, true), ("b", "B", true, true),
                     ("c", "A", false, true), ("d", "D", false, false), ("e", "E", false, true), ("f", "F", false, false)]
        let ranked = specs.map { WaveDiscovery.Choice(reference: $0.0, artist: $0.1, seed: nil,
                                                       known: $0.2, fresh: $0.3, forgotten: false) }
        XCTAssertEqual(WaveDiscovery.high.order(ranked, count: 10, served: ["E": 4], tail: ["A"],
                                                artistCap: 2, sessionCap: 4, seedCap: 4), [2, 0, 4, 3, 6])
    }
}
