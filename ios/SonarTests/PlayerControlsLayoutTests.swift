import XCTest
@testable import Sonar

/// Кнопки полного плеера (`Features/Player/ControlsLayout.swift`, PACK_3 §3): одна раскладка в обоих режимах,
/// Т всегда справа, всё влезает даже на iPhone SE. Порядок — общий с ПК (`controls-layout.test.ts`).
final class PlayerControlsLayoutTests: XCTestCase {
    /// iPhone SE / mini: 375 pt минус поля плеера 2 × 28 — и под обложкой, и в тексте (кнопки не переезжают).
    private let narrowestRow: CGFloat = 375 - 56

    func testLyricsOpenPicksCompactRow() {
        XCTAssertEqual(PlayerControlsLayout.current(lyricsOpen: true), .compact)
        XCTAssertEqual(PlayerControlsLayout.current(lyricsOpen: false), .regular)
    }

    func testOrderMatchesDesktop() {
        XCTAssertEqual(PlayerControlsLayout.transport.map(\.rawValue), ["repeat", "previous", "play", "next", "shuffle"])
        XCTAssertEqual(PlayerControlsLayout.trackGroup.map(\.rawValue), ["like", "add", "download"])
        XCTAssertEqual(PlayerControlsLayout.screenGroup.map(\.rawValue), ["lyrics", "sound"])
    }

    func testEveryButtonHasOnePlace() {
        let all = PlayerControlsLayout.transport + PlayerControlsLayout.trackGroup + PlayerControlsLayout.screenGroup
        XCTAssertEqual(Set(all).count, all.count)
        XCTAssertEqual(Set(all), Set(PlayerControlsLayout.Button.allCases))
        XCTAssertEqual(PlayerControlsLayout.screenGroup.first, .lyrics, "Т — в правой группе")
    }

    func testCompactIsSmallerButTheSameShape() {
        let compact = PlayerControlsLayout.compact, regular = PlayerControlsLayout.regular
        XCTAssertEqual(regular.rowHeight, 64)
        XCTAssertEqual(compact.rowHeight, 52)
        XCTAssertLessThan(compact.playSide, regular.playSide)
        XCTAssertLessThan(compact.playScale, regular.playScale)
        XCTAssertLessThanOrEqual(compact.groupHeight, regular.groupHeight)
        XCTAssertLessThan(regular.playSide, regular.rowHeight, "⏯ — круг внутри капсулы")
    }

    func testBothModesFitNarrowestPhone() {
        for layout in [PlayerControlsLayout.regular, .compact] {
            XCTAssertLessThanOrEqual(layout.transportMinimumWidth, narrowestRow)
            XCTAssertLessThanOrEqual(layout.groupsMinimumWidth, narrowestRow)
        }
    }

    func testButtonsStayTappable() {
        // Apple HIG: цель касания не меньше 44 pt
        for layout in [PlayerControlsLayout.regular, .compact] {
            XCTAssertGreaterThanOrEqual(layout.groupHeight, 44)
            XCTAssertGreaterThanOrEqual(layout.playSide, 44)
            XCTAssertGreaterThanOrEqual(layout.skipIcon + PlayerControlsLayout.skipPad, 44)
            XCTAssertGreaterThanOrEqual(max(layout.toggleIcon + PlayerControlsLayout.togglePad,
                                            PlayerControlsLayout.toggleHit), 44)
        }
    }
}
