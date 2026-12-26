import Foundation
import XCTest
@testable import Sonar

final class SetEnergyTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Example: Decodable {
            let name: String
            let points: [Int]
            let count, offset: Int
            let lo, hi: Double
            let expected: [Double]
        }
        let version: Int
        let cases: [Example]
    }

    func testSharedTargets() throws {
        let url = Bundle(for: Self.self).url(forResource: "set-builder-energy.fixture", withExtension: "json")
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/set-builder-energy.fixture.json")
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        XCTAssertEqual(fixture.version, 1)
        XCTAssertGreaterThanOrEqual(fixture.cases.count, 8)
        for example in fixture.cases {
            let p = example.points
            let points = SetEnergy(p[0], p[1], p[2])
            for (i, expected) in example.expected.enumerated() {
                XCTAssertEqual(points.target(i + example.offset, count: example.count, lo: example.lo, hi: example.hi),
                               expected, accuracy: 1e-9, example.name)
            }
        }
    }

    func testManualStepsAndPresetSeeds() {
        XCTAssertEqual(SetEnergy(.flat), SetEnergy(50, 50, 50))
        XCTAssertEqual(SetEnergy(.rise), SetEnergy(0, 50, 100))
        XCTAssertEqual(SetEnergy(.wave), SetEnergy(0, 100, 0))
        XCTAssertEqual(SetEnergy(.fall), SetEnergy(100, 50, 0))
        let points = SetEnergy(-1, 53, 105)
        XCTAssertEqual(points.warmup, 0)
        XCTAssertEqual(points.peak, 55)
        XCTAssertEqual(points.finish, 100)
    }

    func testGlobalEnergyAndOffsetOnBothSidesOfPeak() throws {
        let input = [-18, -15, -12, -9, -6, -9, -12, -15, -18].enumerated().map { i, loudness in
            SetInput(ref: "sc:\(i)", bpm: 120, key: 0, loudness: Double(loudness))
        }
        let initial = [2, 1, 0, 3, 4, 7, 8, 6, 5]
        let pins: Set<Int> = [3, 4]
        let profile = try XCTUnwrap(SetEnergy.Profile(SetEnergy(.wave), input: input, count: 9))
        let slots = SetSlots.order(input, slots: initial, pins: pins, curve: .fall, rebuild: false, profile: profile)
        XCTAssertEqual(slots, Array(0..<9))
        XCTAssertTrue(SetSlots.fits(before: initial, after: slots, pins: pins))
        XCTAssertEqual(slots.sorted(), initial.sorted())
        let high = try XCTUnwrap(SetEnergy.Profile(SetEnergy(100, 0, 100), input: input, count: 9))
        let inverted = SetSlots.order(input, slots: initial, pins: pins, curve: .wave, rebuild: false, profile: high)
        XCTAssertEqual(inverted[0], 2)
        XCTAssertEqual(inverted[5], 7)
    }
}
