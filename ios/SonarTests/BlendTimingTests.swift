import Foundation
import XCTest
@testable import Sonar

final class BlendTimingTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Vocal: Decodable { let startMs: Double; let endMs: Double }
        struct Vector: Decodable {
            let name: String
            let mode: String
            let vocals: Bool?
            let fade: Bool?
            let lateDrop: Bool?
            let longIntro: Bool?
            let seconds: Double?
            let rateA: Double?
            let cut: Double?
            let expectedReason: BlendTimingReason?
            let outMs: Double?
            let endAMs: Double?
        }
        let vocalEnd: Vocal
        let fade: [Double]
        let cases: [Vector]
    }

    private func track(_ ref: String, _ rhythm: [Double]) -> BlendAnalysis {
        let n = rhythm.count
        return BlendAnalysis(
            version: blendAnalysisVersion, ref: ref, durationMs: Double(n) * 2000 + 1000, startMs: 0,
            endMs: Double(n) * 2000, bpm: 120, bpmConf: 0.9, beatMs: 500, firstBeatMs: 0, downbeat: 0,
            gridStable: true, key: 0, keyConf: 0.8, loudness: -10,
            bars: .init(energy: Array(repeating: 0.8, count: n), low: rhythm,
                        mid: Array(repeating: 0.3, count: n), onsets: rhythm), phrases: [])
    }

    func testSharedTimingVectors() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/timing.fixture.json")
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        for v in fixture.cases {
            var a = track("a", v.fade == true ? Array(repeating: 0.5, count: 104) + fixture.fade : Array(repeating: 0.5, count: 112))
            let b = track("b", (0..<120).map { v.longIntro == true && $0 < 30 ? 0.01 : 0.5 })
            if v.lateDrop == true { a.phrases.append(.init(bar: 102, kind: .drop)) }
            let timing: BlendTiming = switch v.mode {
            case "auto": .auto
            case "startBefore": .startBefore(seconds: try XCTUnwrap(v.seconds, v.name))
            default: .cutLimit
            }
            let vocals: BlendVocalTiming? = v.vocals == true ? .init(confidence: 0.9, spans: [
                .init(startMs: fixture.vocalEnd.startMs, endMs: fixture.vocalEnd.endMs, role: .main)
            ]) : nil
            let cutSec = v.cut ?? 30
            let plans = BlendPlanner.plan(a, b, opts: .init(
                type: .smooth, lengthSec: 8, cutSec: cutSec, tempoTolPct: 8, keyShift: true,
                rateA: v.rateA ?? 1, rateB: 1, linkedA: false, linkedB: false, timing: timing, vocalsA: vocals))
            let best = try XCTUnwrap(plans.first, v.name)
            XCTAssertEqual(best.timingReason, v.expectedReason, v.name)
            if let out = v.outMs { XCTAssertEqual(best.outMs, out, v.name) }
            if let end = v.endAMs { XCTAssertEqual(best.endAMs, end, v.name) }
            // «Начать за N с» может уйти от конца A дальше «Можно срезать», но начало B режет только он
            XCTAssertTrue(plans.allSatisfy { $0.cutInMs <= cutSec * 1000 }, v.name)
            if v.mode != "startBefore" { XCTAssertTrue(plans.allSatisfy { $0.cutOutMs <= cutSec * 1000 }, v.name) }
        }
    }
}
