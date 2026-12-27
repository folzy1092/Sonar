import Foundation
import XCTest
@testable import Sonar

final class BlendSectionsTests: XCTestCase {
    private struct Block: Decodable {
        var first: Double
        var last: Double
        var density: Double
        var group: Int
        var role: BlendSection.Role

        init(_ first: Double, _ last: Double, _ density: Double, _ group: Int) {
            self.first = first
            self.last = last
            self.density = density
            self.group = group
            role = .unknown
        }

        init(from decoder: Decoder) throws {
            var row = try decoder.unkeyedContainer()
            first = try row.decode(Double.self)
            last = try row.decode(Double.self)
            density = try row.decode(Double.self)
            group = try row.decode(Int.self)
            role = try row.decode(BlendSection.Role.self)
        }
    }

    private func load() throws -> [Block] {
        struct Fixture: Decodable { var blocks: [Block] }
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/sections.fixture.json")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url)).blocks
    }

    private func describe(_ blocks: [Block], known: Int = 8) -> [BlendSection] {
        var bars = BlendBars(energy: [], low: [], mid: [], onsets: [])
        var chroma = [[Float]]()
        var phrases = [BlendPhrase]()
        for block in blocks {
            phrases.append(.init(bar: bars.energy.count, kind: .body))
            for i in 0..<8 {
                let x = block.first + (block.last - block.first) * Double(i) / 7
                bars.energy.append(x)
                bars.low.append(0.88 * x)
                bars.mid.append(0.7 * x)
                bars.onsets.append(block.density)
                var v = [Float](repeating: 0, count: 12)
                if i < known { v[block.group * 3 + i % 2] = 1 }
                chroma.append(v)
            }
        }
        return BlendSections.sectionsOf(bars, chroma: chroma, phrases: phrases)
    }

    func testAllRolesAndConfidenceMatchTheCommonFixture() throws {
        let blocks = try load()
        let result = describe(blocks)
        XCTAssertEqual(result.map(\.role), blocks.map(\.role))
        XCTAssertEqual(result.map(\.bar), blocks.indices.map { 8 * $0 })
        XCTAssertTrue(result.allSatisfy { (0.7...1).contains($0.confidence) })
    }

    func testLoopSinglePeakAndQuietRecordingRemainUnknown() throws {
        let quiet = try load().map { Block($0.first / 12, $0.last / 12, $0.density / 12, $0.group) }
        let loop = Array(repeating: Block(0.6, 0.6, 0.7, 1), count: 10)
        let peak = [Block(0.6, 0.6, 0.5, 1), Block(1, 1, 0.9, 2), Block(0.63, 0.63, 0.52, 3)]
        for blocks in [quiet, loop, peak] {
            XCTAssertTrue(describe(blocks).allSatisfy { $0.role == .unknown && $0.confidence == 0 })
        }
    }

    func testSimilarEnvelopeOrIncompleteChromaIsNotARepeat() throws {
        var blocks = try load()
        XCTAssertFalse(describe(blocks, known: 5).contains { $0.role == .chorus || $0.role == .verse })
        XCTAssertEqual(describe(blocks, known: 6).map(\.role), blocks.map(\.role))
        blocks[6].group = 3
        XCTAssertFalse(describe(blocks).contains { $0.role == .chorus })
    }

    func testSingleInstrumentalDropProtectsTwoSustainedBars() throws {
        var a = BlendFixtures.track("a")
        a.phrases = [.init(bar: 0, kind: .body), .init(bar: 62, kind: .drop)]
        a.bars.energy = Array(repeating: 0.3, count: 62) + [0.95, 0.95]
        let opts = BlendFixtures.opts { $0.timing = .auto; $0.cutSec = 8 }
        func plans() -> [TransitionPlan] { BlendPlanner.plan(a, BlendFixtures.track("b"), opts: opts) }
        let top = plans()
        XCTAssertTrue(top.contains { $0.cutOutMs > 0 })
        for p in top where p.cutOutMs > 0 { XCTAssertLessThanOrEqual(try XCTUnwrap(p.parts[.cut]), 0.15) }
        XCTAssertEqual(top.first?.cutOutMs, 0)
        XCTAssertGreaterThan(try XCTUnwrap(top.first?.parts[.cut]), 0.15)
        a.bars.energy[63] = 0.3
        XCTAssertTrue(plans().contains { $0.cutOutMs > 0 && ($0.parts[.cut] ?? 0) > 0.15 })
    }

    func testLastWordChorusAndBreakReduceCutScore() throws {
        var a = BlendFixtures.track("a")
        let b = BlendFixtures.track("b")
        let opts = BlendFixtures.opts { $0.timing = .auto; $0.cutSec = 8 }
        let baseline = BlendPlanner.plan(a, b, opts: opts)
        XCTAssertTrue(baseline.contains { $0.cutOutMs > 0 })
        func compare(_ plans: [TransitionPlan]) throws {
            XCTAssertEqual(plans.first?.cutOutMs, 0)
            for p in baseline where p.cutOutMs > 0 {
                if let other = plans.first(where: { $0.kind == p.kind && $0.outMs == p.outMs && $0.inMs == p.inMs }) {
                    XCTAssertLessThan(try XCTUnwrap(other.parts[.cut]), try XCTUnwrap(p.parts[.cut]))
                }
            }
        }
        var words = opts
        words.vocalsA = .init(confidence: 0.95, spans: [.init(startMs: 117000, endMs: 119800, role: .main)])
        try compare(BlendPlanner.plan(a, b, opts: words))
        for role in [BlendSection.Role.chorus, .pause] {
            a.sections = [.init(bar: 56, role: role, confidence: 0.9)]
            try compare(BlendPlanner.plan(a, b, opts: opts))
        }
        a.sections = [.init(bar: 56, role: .unknown, confidence: 0)]
        XCTAssertEqual(BlendPlanner.plan(a, b, opts: opts), baseline)
        a.sections = [.init(bar: 56, role: .chorus, confidence: 0.69)]
        XCTAssertEqual(BlendPlanner.plan(a, b, opts: opts), baseline)
    }

    func testNoPenaltyAtExactEndAndNoOverrideOfRequestedTime() {
        let sections = [BlendSection(bar: 48, role: .chorus, confidence: 0.95),
                        BlendSection(bar: 56, role: .outro, confidence: 0.95)]
        XCTAssertEqual(BlendSections.cutFactor(sections, anchor: 48, end: 64), 0.15)
        XCTAssertEqual(BlendSections.cutFactor(sections, anchor: 55, end: 64), 0.15)
        XCTAssertEqual(BlendSections.cutFactor(sections, anchor: 56, end: 64), 1)
        XCTAssertEqual(BlendSections.cutFactor(sections, anchor: 64, end: 64), 1)
        var a = BlendFixtures.track("a")
        let b = BlendFixtures.track("b")
        let opts = BlendFixtures.opts { $0.timing = .startBefore(seconds: 24); $0.cutSec = 8 }
        let baseline = BlendPlanner.plan(a, b, opts: opts)
        XCTAssertFalse(baseline.isEmpty)
        a.sections = [sections[0]]
        XCTAssertEqual(BlendPlanner.plan(a, b, opts: opts), baseline)
    }
}
