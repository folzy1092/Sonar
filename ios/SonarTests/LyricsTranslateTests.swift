import XCTest
@testable import Sonar

// Перевод текста с сервера (docs/PACK_2.md §3) — порт `windows/src/lyrics/core/translate.test.ts`, менять в обоих местах.

final class LyricsTranslateTests: XCTestCase {
    private let text = ["[Припев]", "", "東京の夜", "   ", "Hello", ""]

    func testCompactSkipsEmptyLines() {
        let c = LyricsTranslate.compact(text)
        XCTAssertEqual(c.sent, ["[Припев]", "東京の夜", "Hello"])
        XCTAssertEqual(c.at, [0, 2, 4])
    }

    func testExpandPutsAnswersOnTheirLines() throws {
        let at = LyricsTranslate.compact(text).at
        let r = LyricsTranslate.ServerResult(lines: [
            .init(tr: "", translit: nil), .init(tr: "Ночь в Токио", translit: "tokyo no yoru"), .init(tr: "Привет", translit: ""),
        ], same: false)
        let out = try XCTUnwrap(LyricsTranslate.expand(r, at: at, total: text.count))
        XCTAssertEqual(out.tr, ["", "", "Ночь в Токио", "", "Привет", ""])
        XCTAssertEqual(out.translit, [nil, nil, "tokyo no yoru", nil, nil, nil])
    }

    func testWrongLengthIsNotOurText() {
        XCTAssertNil(LyricsTranslate.expand(.init(lines: [.init(tr: "x", translit: nil)], same: false), at: [0, 2], total: 3))
    }

    func testCacheKeepsAnswerOnlyForSameText() {
        let cache = LyricsTranslateCache(dir: tempDirectory())
        let r = LyricsTranslate.ServerResult(lines: [.init(tr: "a", translit: nil)], same: false)
        cache.save(r, "sc:1", "ru", lines: ["hello"])
        XCTAssertEqual(cache.load("sc:1", "ru", lines: ["hello"]), r)
        XCTAssertNil(cache.load("sc:1", "ru", lines: ["other"]), "новый текст той же длины — чужой перевод не годится")
        XCTAssertNil(cache.load("sc:1", "ru", lines: ["hello", "x"]))
        XCTAssertNil(cache.load("sc:1", "en", lines: ["hello"]))
        XCTAssertEqual(LyricsTranslateCache.fingerprint(["a"]), LyricsTranslateCache.fingerprint(["a"]))
    }
}
