import XCTest
@testable import Sonar

/// Числа вида «Д4» (`PlayerMetrics`, docs/PLAYER_D4.md): сумма низа и запас места под обложку на всех экранах.
final class PlayerMetricsTests: XCTestCase {
    func testStackHeightIs159() {
        XCTAssertEqual(PlayerMetrics.Bottom.stackHeight, 159)
    }

    func testCapsuleHeightIs48() {
        XCTAssertEqual(PlayerMetrics.Bottom.capsuleHeight, 48)
        XCTAssertEqual(PlayerMetrics.Bottom.IconCapsule.columns, 5)
    }

    func testTitleBlockIsTwoLines() {
        // 2 × 30 + 2 + 22 + 40 + 12
        XCTAssertEqual(PlayerMetrics.titleBlockHeight, 136)
    }

    func testCoverHeaderAndTitleShadows() {
        // капсула контекста не ближе 12 + 44 к краю экрана; радиус тени SwiftUI — половина CSS-размытия
        XCTAssertEqual(PlayerMetrics.CoverHeader.contextSideInset, 56)
        XCTAssertEqual(PlayerMetrics.Title.shadow1Radius, 1.5)
        XCTAssertEqual(PlayerMetrics.Title.shadow2Radius, 8)
    }

    func testBottomInsetIs186() {
        // капсула на 2 pt ниже безопасной зоны (§2.1): 844 − 624 − 34 = 186
        XCTAssertEqual(PlayerMetrics.LyricsField.bottomInset, 186)
    }

    func testLyricsFieldTopIs124On844() {
        // слой текста начинается у верхней безопасной зоны (47): 47 + 9 + 52 + 16 = 124
        let safeTop: CGFloat = 47
        XCTAssertEqual(PlayerMetrics.LyricsHeader.topOffset + PlayerMetrics.LyricsHeader.height
            + PlayerMetrics.LyricsField.belowHeader, 77)
        XCTAssertEqual(safeTop + PlayerMetrics.LyricsField.topInset, 124)
    }

    func testLyricsFieldBottomIs624On844() {
        // слой кончается у нижней безопасной зоны (34): 844 − 34 − 186 = 624
        let field = PlayerMetrics.LyricsField.self
        let bottom = 844 - 34 - field.layerBottomInset(chromeHidden: false, waveSlider: false, safeBottom: 34)
        XCTAssertEqual(bottom, 624)
        // затухание 56 кончается на 624: 568…624
        XCTAssertEqual(field.bottomFade, 56)
        // «Волновой» ползунок 34 вместо полосы 4: блок выше на 30
        XCTAssertEqual(field.layerBottomInset(chromeHidden: false, waveSlider: true, safeBottom: 34), 216)
        // кнопки спрятаны — как было
        XCTAssertEqual(field.layerBottomInset(chromeHidden: true, waveSlider: false, safeBottom: 34), 120)
        // экран без нижней зоны (iPhone SE): капсула не уходит за край, отступ на 2 больше
        XCTAssertEqual(PlayerMetrics.Bottom.capsuleOverlap(safeBottom: 0), 0)
        XCTAssertEqual(PlayerMetrics.Bottom.capsuleOverlap(safeBottom: 34), 2)
        XCTAssertEqual(field.layerBottomInset(chromeHidden: false, waveSlider: false, safeBottom: 0), 188)
    }

    func testLyricsFieldSidesAndLines() {
        XCTAssertEqual(PlayerMetrics.LyricsField.sideInset, 14)
        XCTAssertEqual(PlayerMetrics.LyricsField.lineSpacing, 18)
        XCTAssertEqual(PlayerMetrics.LyricsField.font, 32)
        // размер L из настроек текста — 32 pt (rem 2 × 16)
        XCTAssertEqual(LyricsSize.l.points, PlayerMetrics.LyricsField.font)
    }

    func testLyricsHeaderCapsuleIsCappedBy56() {
        XCTAssertEqual(PlayerMetrics.headerCapsuleMaxWidth(screenWidth: 390), 390 - 2 * 56)
        // размер плеера ещё не измерен — предела нет (капсула не схлопывается в ноль)
        XCTAssertEqual(PlayerMetrics.headerCapsuleMaxWidth(screenWidth: 0), .infinity)
        XCTAssertEqual(PlayerMetrics.widthLimit(screenWidth: 390, inset: PlayerMetrics.Title.chipWidthInset), 342)
        XCTAssertEqual(PlayerMetrics.widthLimit(screenWidth: 0, inset: PlayerMetrics.Title.chipWidthInset), .infinity)
        // одна константа 56 на обе шапки
        XCTAssertEqual(PlayerMetrics.LyricsHeader.sideInset, PlayerMetrics.CoverHeader.contextSideInset)
        XCTAssertEqual(PlayerMetrics.Title.previewSeconds, 10)
        // капсула 52 (круг 40 + поля 6) и ⋮ 44 делят центр по высоте
        XCTAssertEqual(PlayerMetrics.LyricsHeader.height, 52)
        XCTAssertEqual(PlayerMetrics.LyricsHeader.cover + 2 * PlayerMetrics.LyricsHeader.leading, 52)
    }

    func testCoverRoomOnKnownScreens() {
        // (высота, верхняя зона, нижняя зона); ширина поля обложки — 390 − поля плеера 2 × 18, как в `FullPlayerView.belowInset`
        let screens: [(CGFloat, CGFloat, CGFloat)] = [(667, 20, 0), (812, 47, 34), (844, 47, 34), (932, 59, 34)]
        for (height, top, bottom) in screens {
            let room = PlayerMetrics.coverRoom(screenHeight: height, safeTop: top, safeBottom: bottom)
            let side = CoverColumn.coverSide(area: CGSize(width: 390 - 36, height: room), style: .standard) ?? 0
            XCTAssertGreaterThanOrEqual(side, 220, "экран \(height): сторона обложки «Обычный» \(side) pt")
            XCTAssertLessThanOrEqual(side + 2 * CoverColumn.verticalInset(height: room, style: .standard), room)
        }
        XCTAssertEqual(CoverColumn.verticalInset(height: 240, style: .standard), 10)
        XCTAssertEqual(CoverColumn.verticalInset(height: 240, style: .vinyl), 18)
        XCTAssertEqual(CoverColumn.verticalInset(height: 356, style: .standard), 18)
        XCTAssertEqual(CoverColumn.coverSide(area: CGSize(width: 339, height: 190), style: .standard), 190)
        // Обложка добавляет 2 pt к полосе и 4 pt над транспортом.
        XCTAssertEqual(PlayerMetrics.coverRoom(screenHeight: 844, safeTop: 47, safeBottom: 34), 356)
    }
}
