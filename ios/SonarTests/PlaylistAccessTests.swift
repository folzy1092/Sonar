import Foundation
import XCTest
@testable import Sonar

final class PlaylistAccessTests: XCTestCase {
    @MainActor
    func testTappingVisibleRepeatUsesItsOwnQueuePosition() throws {
        let same = makeTrack("sc:12", "Группа", title: "Повтор")
        let other = makeTrack("sc:13", "Группа", title: "Другой")
        let rows = PlaylistRows([other, same, other, same, same], allowed: [0, 1, 2, 3]) { $0.ref == same.ref }
        XCTAssertEqual(rows.visible.map(\.index), [1, 3, 4])
        XCTAssertEqual(rows.playable, [same, same])
        XCTAssertEqual(rows.position(of: rows.visible[1]), 1)
        XCTAssertNil(rows.position(of: rows.visible[2]))
        XCTAssertNil(rows.position(of: PlaylistSpot(index: 3, track: other)))
    }

    func testStoredOrderPrecedesFiltering() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/playlist-access.tsv")
        let cases = try String(contentsOf: file, encoding: .utf8).split(separator: "\n").filter { !$0.hasPrefix("#") }
        XCTAssertGreaterThanOrEqual(cases.count, 17)
        func ids(_ field: Substring) -> [String] {
            field == "-" ? [] : field.split(separator: ",").map { "row-" + String($0) }
        }
        for line in cases {
            let fields = line.split(separator: "\t")
            let gone = Set(ids(fields[2]))
            let count = try XCTUnwrap(Int(fields[1]))
            let saved = (0..<count).map { "row-" + String($0 + 1) }.filter { !gone.contains($0) }
            let limit: Int? = fields[0] == "free" ? 500 : fields[0] == "deep" ? 2000 : nil
            let access = PlaylistAccess(ids: saved, limit: limit)
            XCTAssertEqual(ids(fields[3]).filter(access.allows), ids(fields[4]), String(line))
            XCTAssertEqual(saved.filter(access.allows).count, Int(fields[5]), String(line))
            XCTAssertEqual(access.remaining, Int(fields[6]), String(line))
        }
    }
}
