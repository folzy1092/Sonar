import XCTest
@testable import Sonar

/// Выбор строк для карточки (Core/Lyrics/LyricPick.swift): до четырёх, по порядку текста, отмена всё сбрасывает.
@MainActor
final class LyricPickTests: XCTestCase {
    private func line(_ id: Int, _ text: String) -> LyricLine {
        LyricLine(id: id, start: Double(id), end: Double(id + 1), text: text, words: [])
    }

    func testStartAndToggleKeepTextOrder() {
        let pick = LyricPick()
        pick.start(5)
        pick.toggle(2)
        pick.toggle(7)
        XCTAssertTrue(pick.on)
        XCTAssertEqual(pick.picked, [2, 5, 7])
        pick.toggle(5)
        XCTAssertEqual(pick.picked, [2, 7])
    }

    func testLimitIsFourLines() {
        let pick = LyricPick()
        pick.start()
        for i in 0..<6 { pick.toggle(i) }
        XCTAssertEqual(pick.picked, [0, 1, 2, 3])
        XCTAssertEqual(pick.picked.count, LyricCardLayout.maxLines)
    }

    func testCancelClearsEverything() {
        let pick = LyricPick()
        pick.start(1)
        pick.cancel()
        XCTAssertFalse(pick.on)
        XCTAssertEqual(pick.picked, [])
    }

    func testTextsSkipEmptyAndOutOfRange() {
        let pick = LyricPick()
        pick.start()
        for i in [0, 1, 2, 9] { pick.toggle(i) }
        let lines = [line(0, "Первая"), line(1, ""), line(2, "  Третья "), line(3, "Четвёртая")]
        XCTAssertEqual(pick.texts(in: lines), ["Первая", "  Третья "])
    }

    func testCardFileNameDropsForbiddenSigns() {
        XCTAssertEqual(LyricCardRender.name(artist: "AC/DC", title: "What?  Now: \"Live\""),
                       "Sonar - AC DC - What Now Live")
    }
}
