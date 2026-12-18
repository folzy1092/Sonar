import Foundation
import XCTest
@testable import Sonar

final class WaveStyleTests: XCTestCase {
    private func impl() throws -> [[String]] {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/wave-style.tsv")
        let fixture = try String(contentsOf: url, encoding: .utf8)
        return fixture.split(separator: "\n").filter { !$0.hasPrefix("#") }.map {
            $0.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
        }
    }

    func testSharedLanguageAndGenreFixture() throws {
        let rows = try impl()
        XCTAssertGreaterThan(rows.count, 20)
        for fields in rows {
            XCTAssertEqual(fields.count, 7)
            let original = WaveStyle.classify(fields[6].components(separatedBy: "|"))
            let style = WaveStyle.Policy(fields[1], fields[2])
            XCTAssertEqual(style.rank(fields[3], fields[4], original) ?? -1, try XCTUnwrap(Int(fields[5])), fields[0])
        }
    }

    func testCorrectionInvalidatesOriginal() throws {
        let rows = try impl()
        func lines(_ key: String) throws -> [String] {
            try XCTUnwrap(rows.first { $0[0] == key })[6].components(separatedBy: "|")
        }
        var memo = WaveStyle.Memo()
        XCTAssertEqual(memo.assess("sc:777", try lines("en-60-40")), .primary(0))
        XCTAssertEqual(memo.assess("sc:777", try lines("ru-60-40")), .primary(1))
        XCTAssertEqual(memo.assess("sc:777", []), .unknown)
    }

    /// Тот же разбор — в wave_style.rs и WaveStyleTest.kt.
    func testApostrophesStayInsideWordsInOneForm() {
        XCTAssertEqual(WaveStyle.tokens("Я пам'ятаю, памʼятаю і ПАМ’ЯТАЮ — 'rock'n'roll' l’amour ''тихо'' 42ночи"), ["я", "пам’ятаю", "пам’ятаю", "і", "пам’ятаю", "rock’n’roll", "l’amour", "тихо", "ночи"])
    }
}
