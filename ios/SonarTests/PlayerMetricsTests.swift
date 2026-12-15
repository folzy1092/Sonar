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

    func testCoverRoomOnKnownScreens() {
        // (высота, верхняя зона, нижняя зона); ширина поля обложки — 390 − поля плеера 2 × 18, как в `FullPlayerView.belowInset`
        let screens: [(CGFloat, CGFloat, CGFloat)] = [(667, 20, 0), (812, 47, 34), (844, 47, 34), (932, 59, 34)]
        for (height, top, bottom) in screens {
            let room = PlayerMetrics.coverRoom(screenHeight: height, safeTop: top, safeBottom: bottom)
            let side = CoverColumn.coverSide(area: CGSize(width: 390 - 36, height: room), style: .standard) ?? 0
            if height == 667 {
                // iPhone SE: честно не влезает — 210 pt при запасе под исполнителем 24; не подгоняем числа (отчёт Э1)
                XCTAssertEqual(side, 210, accuracy: 0.001, "экран 667")
            } else {
                XCTAssertGreaterThanOrEqual(side, 220, "экран \(height): сторона обложки «Обычный» \(side) pt")
            }
        }
        // 844: 844 − 34 − 159 − 27 − 136 − 24 = 464; шапка кончается на 47 + 11 + 44 = 102; 362 − 36 = 326
        XCTAssertEqual(PlayerMetrics.coverRoom(screenHeight: 844, safeTop: 47, safeBottom: 34), 362)
    }
}
