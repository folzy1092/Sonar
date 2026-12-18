import Foundation
import XCTest
@testable import Sonar

/// Общие векторы с Windows (`wall-time.test.ts`) и Android: время отрезка перехода на часах.
final class BlendWallTimeTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Vector: Decodable {
            let name: String
            let kind: BlendKind
            let sync: Bool
            let bars: Int
            let tempoA: Double
            let tempoB: Double
            let beatRatio: Double
            let fromBar: Double
            let toBar: Double
            let smoothMs: Double
            let heldMs: Double
        }
        let cases: [Vector]
    }

    func testSharedWallTimeVectors() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/wall-time.fixture.json")
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        XCTAssertFalse(fixture.cases.isEmpty)
        for v in fixture.cases {
            let plan = BlendFixtures.planOf(v.kind) {
                $0.sync = v.sync
                $0.bars = v.bars
                $0.inAtBar = 0
                $0.tempoA = v.tempoA
                $0.tempoB = v.tempoB
                $0.beatRatio = v.beatRatio
            }
            let smooth = BlendTimeline.plannedWallMs(plan, fromBar: v.fromBar, toBar: v.toBar, held: false)
            let held = BlendTimeline.plannedWallMs(plan, fromBar: v.fromBar, toBar: v.toBar, held: true)
            XCTAssertEqual(smooth, v.smoothMs, accuracy: 1e-6, v.name)
            XCTAssertEqual(held, v.heldMs, accuracy: 1e-6, v.name)
        }
    }
}
