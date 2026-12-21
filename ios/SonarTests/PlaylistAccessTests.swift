import XCTest
@testable import Sonar

final class PlaylistAccessTests: XCTestCase {
    private struct Vectors: Decodable {
        struct Example: Decodable {
            let tier: PlaylistAccess.Mode
            let size, playable: Int
            let space: Int?
            let remove, promoted: [Int]?
        }
        let version: Int
        let cases: [Example]
    }

    func testSharedOrder() throws {
        let file = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("shared/playlist-access-v1.json")
        let vectors = try JSONDecoder().decode(Vectors.self, from: Data(contentsOf: file))
        XCTAssertEqual(vectors.version, 1)
        for v in vectors.cases {
            let ids = (0..<v.size).map { $0 + 1 }.filter { !(v.remove ?? []).contains($0) }.map(String.init)
            let access = PlaylistAccess(orderedIDs: ids, mode: v.tier)
            XCTAssertEqual(access.space, v.space)
            XCTAssertEqual(access.playable, v.playable)
            let active = ids.filter(access.allows)
            XCTAssertEqual(active, Array(ids.prefix(v.playable)))
            if let promoted = v.promoted {
                XCTAssertEqual(active.compactMap(Int.init).filter { $0 > 500 }, promoted)
            }
        }
    }
}
