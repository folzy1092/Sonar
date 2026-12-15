import XCTest
@testable import Sonar

/// Кнопки полного плеера (`Features/Player/ControlsLayout.swift`, PACK_3 §3): одна раскладка в обоих режимах,
/// капсула из пяти кнопок, всё влезает даже на iPhone SE. Состав iPhone свой (PLAYER_D4 §8), у ПК — `controls-layout.test.ts`.
final class PlayerControlsLayoutTests: XCTestCase {
    /// iPhone SE / mini: 375 pt минус поля плеера 2 × 28 — и под обложкой, и в тексте (кнопки не переезжают).
    private let narrowestRow: CGFloat = 375 - 56

    func testTransportStepsAreEqualAndBounded() {
        for layout in [PlayerControlsLayout.regular, .compact] {
            let width = layout.transportMinimumWidth + 20
            let s = layout.transportSpacing(width: width)
            // видимый шаг между значками один: ⟲–⏮ и ⏮–▶
            XCTAssertEqual(s.toggleSkip + layout.togglePadding + layout.skipPadding, s.skipPlay + layout.skipPadding, accuracy: 0.001)
            // рамки и промежутки ровно заполняют ширину
            let filled = layout.capsulePadding * 2 + layout.transportContentWidth + s.toggleSkip * 2 + s.skipPlay * 2
            XCTAssertEqual(filled, width, accuracy: 0.001)
            XCTAssertGreaterThanOrEqual(s.toggleSkip, PlayerControlsLayout.minSpacing - 0.001)
            let wide = layout.transportSpacing(width: 1000)
            XCTAssertEqual(wide.skipPlay + layout.skipPadding, PlayerControlsLayout.maxStep, accuracy: 0.001,
                           "широкий экран — капсула не растягивается")
        }
    }

    func testColumnFollowsCoverEdge() {
        let narrowest = PlayerControlsLayout.regular.columnMinimumWidth
        // высокий экран — обложка во всю ширину: колонка как раньше, 10 от поля плеера
        XCTAssertEqual(CoverColumn.inset(area: CGSize(width: 339, height: 500), style: .standard, minimum: 10, narrowest: narrowest), 10)
        // обложка ужата высотой — колонка по её краю
        let inset = CoverColumn.inset(area: CGSize(width: 390, height: 336), style: .standard, minimum: 10, narrowest: narrowest)
        XCTAssertEqual(inset, (390 - 300) / 2)
        // совсем низко — не уже кнопок
        let tight = CoverColumn.inset(area: CGSize(width: 390, height: 150), style: .standard, minimum: 10, narrowest: narrowest)
        XCTAssertEqual(390 - tight * 2, narrowest, accuracy: 0.001)
        XCTAssertEqual(CoverColumn.inset(area: CGSize(width: 390, height: 200), style: .large, minimum: 10, narrowest: narrowest), 10)
    }

    func testLyricsOpenPicksCompactRow() {
        XCTAssertEqual(PlayerControlsLayout.current(lyricsOpen: true), .compact)
        XCTAssertEqual(PlayerControlsLayout.current(lyricsOpen: false), .regular)
    }

    func testCapsuleOrder() {
        XCTAssertEqual(PlayerControlsLayout.transport.map(\.rawValue), ["repeat", "previous", "play", "next", "shuffle"])
        XCTAssertEqual(PlayerControlsLayout.capsule.map(\.rawValue), ["like", "add", "lyrics", "equalizer", "speed"])
        XCTAssertEqual(PlayerControlsLayout.capsule.count, 5)
    }

    func testEveryButtonHasOnePlace() {
        let all = PlayerControlsLayout.transport + PlayerControlsLayout.capsule
        XCTAssertEqual(Set(all).count, all.count)
        XCTAssertEqual(Set(all), Set(PlayerControlsLayout.Button.allCases))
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

    func testCapsuleFitsNarrowestPhone() {
        // 375 − поля капсулы 12 × 2
        XCTAssertLessThanOrEqual(PlayerControlsLayout.capsuleMinimumWidth, 375 - 24)
        XCTAssertEqual(PlayerControlsLayout.capsuleMinimumWidth, 240)
    }

    func testBothModesFitNarrowestPhone() {
        for layout in [PlayerControlsLayout.regular, .compact] {
            XCTAssertLessThanOrEqual(layout.transportMinimumWidth, narrowestRow)
            XCTAssertLessThanOrEqual(layout.columnMinimumWidth, narrowestRow)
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
