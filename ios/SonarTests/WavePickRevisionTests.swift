import Foundation
import XCTest
@testable import Sonar

final class WavePickRevisionTests: XCTestCase {
    func testRejectsAbandonedLookupsEvenAfterReverting() throws {
        let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/wave-options-revision.tsv")
        let fixture = try String(contentsOf: path, encoding: .utf8)
        for row in fixture.split(separator: "\n") where !row.hasPrefix("#") {
            let fields = row.split(separator: " ")
            let from = try XCTUnwrap(Int(fields[0]))
            let to = try XCTUnwrap(Int(fields[1]))
            var version = WavePickRevision()
            let stamps = fields.dropFirst(3).map { version.observe(String($0)) }
            XCTAssertEqual(stamps[from] == stamps[to], fields[2] == "true", String(row))
        }
    }
}
