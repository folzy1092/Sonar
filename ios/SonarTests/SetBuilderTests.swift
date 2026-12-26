import XCTest
@testable import Sonar

// Сет-билдер (docs/PACK_2.md §1) — порт `set-builder.test.ts`, менять — в обоих местах. Общий пример —
// `windows/src/player/blend/set-builder.fixture.json`: порядок на iPhone обязан совпасть с ПК.

final class SetBuilderTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Expected: Decodable {
            let order: [String]
            let jumps: Int
        }
        let input: [SetInput]
        let expected: [String: Expected]
        let chain: [String: Expected]
    }

    private func fixture() throws -> Fixture {
        let url = Bundle(for: Self.self).url(forResource: "set-builder.fixture", withExtension: "json")
            ?? URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/player/blend/set-builder.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    private func tr(_ ref: String, _ bpm: Double, _ key: Int?, _ loudness: Double) -> SetInput {
        SetInput(ref: ref, bpm: bpm, key: key, loudness: loudness)
    }

    private func none(_ ref: String) -> SetInput {
        SetInput(ref: ref, bpm: nil, key: nil, loudness: nil)
    }

    func testCamelotDistance() {
        XCTAssertEqual(SetBuilder.camelotDistance(0, 0), 0)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 21), 0)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 7), 1)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 5), 1)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 2), 2)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 6), 6)
        XCTAssertEqual(SetBuilder.camelotDistance(0, 16), 2)
        XCTAssertNil(SetBuilder.camelotDistance(nil, 0))
    }

    func testBpmHalfAndDouble() {
        XCTAssertEqual(SetBuilder.bpmDiffPct(128, 64), 0)
        XCTAssertEqual(SetBuilder.bpmDiffPct(70, 140), 0)
        XCTAssertEqual(SetBuilder.bpmDiffPct(100, 104), 4, accuracy: 1e-9)
        XCTAssertEqual(SetBuilder.bpmDiffPct(0, 120), 0)
    }

    func testCurves() {
        XCTAssertEqual(SetBuilder.curveTarget(.flat, 3, 5, lo: 0.2, hi: 0.8, mean: 0.5), 0.5)
        XCTAssertEqual(SetBuilder.curveTarget(.rise, 4, 5, lo: 0.2, hi: 0.8, mean: 0.5), 0.8, accuracy: 1e-9)
        XCTAssertEqual(SetBuilder.curveTarget(.fall, 0, 5, lo: 0.2, hi: 0.8, mean: 0.5), 0.8, accuracy: 1e-9)
        XCTAssertEqual(SetBuilder.curveTarget(.wave, 2, 5, lo: 0.2, hi: 0.8, mean: 0.5), 0.8, accuracy: 1e-9)
        XCTAssertEqual(SetBuilder.curveTarget(.wave, 4, 5, lo: 0.2, hi: 0.8, mean: 0.5), 0.2, accuracy: 1e-9)
    }

    func testFixtureSameOrderAsPC() throws {
        let f = try fixture()
        for curve in SetCurve.allCases {
            let previous = SetBuilder.build(f.input, curve: curve, ranking: .twoStep)
            let old = try XCTUnwrap(f.expected[curve.rawValue], curve.rawValue)
            XCTAssertEqual(previous.rows.map(\.ref), old.order, curve.rawValue)
            XCTAssertEqual(previous.jumps, old.jumps, curve.rawValue)
            let r = SetBuilder.build(f.input, curve: curve)
            let want = try XCTUnwrap(f.chain[curve.rawValue], curve.rawValue)
            XCTAssertEqual(r.rows.map(\.ref), want.order, curve.rawValue)
            XCTAssertEqual(r.jumps, want.jumps, curve.rawValue)
            XCTAssertLessThanOrEqual(r.jumps, previous.jumps)
            XCTAssertEqual(r.rows.first, previous.rows.first)
        }
    }

    func testEqualCostsDoNotMoveTracksOrUnknownTail() {
        let tracks = (0..<96).map { tr("sc:\($0)", 128, 0, -10) }
        let input = [none("x"), tracks[0]] + tracks + [none("y"), none("x")]
        for mode in [SetBuilder.Ranking.greedy, .twoStep, .chain] {
            let r = SetBuilder.build(input, curve: .wave, ranking: mode)
            XCTAssertEqual(r.rows.map(\.ref), tracks.map(\.ref) + ["x", "y"])
            XCTAssertEqual(r.jumps, 0)
        }
    }

    func testWithoutAnalysisGoesLast() throws {
        let r = SetBuilder.build(try fixture().input, curve: .flat)
        XCTAssertEqual(r.rows.suffix(2).map(\.ref), ["sc:4", "ym:10"])
        XCTAssertTrue(r.rows.suffix(2).allSatisfy { !$0.analyzed && !$0.jump })
        XCTAssertEqual(r.analyzed, 10)
    }

    func testOneTrack() {
        let r = SetBuilder.build([tr("a", 120, 0, -10)], curve: .rise)
        XCTAssertEqual(r.rows, [SetRow(ref: "a", bpm: 120, key: 0, analyzed: true, jump: false)])
        XCTAssertEqual(r.jumps, 0)
    }

    func testAllWithoutAnalysisKeepsOrder() {
        let r = SetBuilder.build([none("a"), none("b"), none("c")], curve: .wave)
        XCTAssertEqual(r.rows.map(\.ref), ["a", "b", "c"])
        XCTAssertEqual(r.analyzed, 0)
    }

    func testSameBpmKeyDecides() {
        let input = [tr("c", 125, 0, -10), tr("fs", 125, 6, -10), tr("g", 125, 7, -10), tr("d", 125, 2, -10)]
        XCTAssertEqual(SetBuilder.build(input, curve: .flat).rows.map(\.ref), ["c", "g", "d", "fs"])
    }

    func testFlatStartsNearMean() {
        let input = [tr("a", 120, 0, -20), tr("b", 124, 0, -10), tr("c", 128, 0, -4)]
        XCTAssertEqual(SetBuilder.build(input, curve: .flat).rows.first?.ref, "b")
    }

    func testDuplicatesOnce() {
        let r = SetBuilder.build([tr("a", 120, 0, -10), tr("a", 120, 0, -10), none("b"), none("b")], curve: .flat)
        XCTAssertEqual(r.rows.map(\.ref), ["a", "b"])
    }

    func testJump() {
        XCTAssertEqual(SetBuilder.build([tr("a", 120, 0, -10), tr("b", 150, 0, -10)], curve: .flat).jumps, 1)
        XCTAssertEqual(SetBuilder.build([tr("a", 120, 0, -10), tr("b", 122, 7, -10)], curve: .flat).jumps, 0)
    }
}
