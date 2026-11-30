import XCTest
@testable import Sonar

/// Карточка строк (Core/Share/LyricCardLayout.swift): та же раскладка, что у ПК, по общему примеру.
final class LyricCardLayoutTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Weights: Decodable {
            let cjk: Double
            let space: Double
            let other: Double
        }
        struct Case: Decodable {
            let name: String
            let format: LyricCardLayout.Format
            let lines: [String]
            let expect: LyricCardLayout.Result
        }
        let measure: Weights
        let cases: [Case]
    }

    /// `site/src/lib/lyric-card.fixture.json` рядом с репо (на CI — тот же чекаут).
    private func fixture() throws -> Fixture {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("site/src/lib/lyric-card.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    private static func isCJK(_ v: UInt32) -> Bool {
        (0x3000 ... 0x9FFF).contains(v) || (0xAC00 ... 0xD7AF).contains(v) || (0xFF00 ... 0xFFEF).contains(v)
    }

    /// Условная ширина из примера — та же, что в тесте ПК.
    private func measure(_ w: Fixture.Weights) -> LyricCardLayout.Measure {
        { text, size in
            text.unicodeScalars.reduce(0) { sum, s in
                sum + (s == " " ? w.space : Self.isCJK(s.value) ? w.cjk : w.other) * size
            }
        }
    }

    func testFixtureMatchesPC() throws {
        let f = try fixture()
        for c in f.cases {
            XCTAssertEqual(LyricCardLayout.layout(c.lines, format: c.format, measure: measure(f.measure)), c.expect, c.name)
        }
    }

    func testEveryRowFitsWidth() throws {
        let f = try fixture()
        let m = measure(f.measure)
        for c in f.cases {
            let r = LyricCardLayout.layout(c.lines, format: c.format, measure: m)
            for row in r.plates.joined() { XCTAssertLessThanOrEqual(m(row, r.size), LyricCardLayout.textWidth, c.name) }
        }
    }

    func testCJKWithoutSpacesKeepsEveryCharacter() throws {
        let text = "夜に駆ける君の声が聞こえる今でもずっと忘れないよ"
        let rows = LyricCardLayout.wrap(text, size: 64, width: LyricCardLayout.textWidth, measure: measure(try fixture().measure))
        XCTAssertGreaterThan(rows.count, 1)
        XCTAssertEqual(rows.joined(), text)
    }

    func testBlankSelectionIsEmpty() {
        let r = LyricCardLayout.layout(["", "  "], format: .feed) { s, size in Double(s.count) * size }
        XCTAssertEqual(r, LyricCardLayout.Result(size: 64, plates: [], truncated: false))
    }
}
