import XCTest
@testable import Sonar

/// Свой «потянуть вниз — обновить» (COMMUNITY Э9 п.1): дуга, поворот, порог, крутилка.
final class PullRefreshMathTests: XCTestCase {
    private let threshold = PullRefreshMath.threshold

    func testArcGrowsToFullAtThreshold() {
        XCTAssertEqual(PullRefreshMath.arc(0), 0)
        XCTAssertEqual(PullRefreshMath.arc(-30), 0, "прокрутка вверх — не вытягивание")
        XCTAssertEqual(PullRefreshMath.arc(threshold / 2), PullRefreshMath.fullArc / 2, accuracy: 1e-9)
        XCTAssertEqual(PullRefreshMath.arc(threshold), PullRefreshMath.fullArc, accuracy: 1e-9)
        XCTAssertEqual(PullRefreshMath.arc(threshold * 3), PullRefreshMath.fullArc, accuracy: 1e-9, "дальше порога не растёт")
        XCTAssertEqual(PullRefreshMath.fullArc * 360, 300, accuracy: 1e-9, "дуга ~300°")
    }

    func testAngleProportionalToPull() {
        XCTAssertEqual(PullRefreshMath.angle(0), 0)
        XCTAssertEqual(PullRefreshMath.angle(threshold / 4), PullRefreshMath.turn / 4, accuracy: 1e-9)
        XCTAssertEqual(PullRefreshMath.angle(threshold * 2), PullRefreshMath.turn, accuracy: 1e-9)
    }

    func testReadyAtThreshold() {
        XCTAssertFalse(PullRefreshMath.isReady(threshold - 1))
        XCTAssertTrue(PullRefreshMath.isReady(threshold))
        XCTAssertEqual(PullRefreshMath.headScale(threshold - 1), 1)
        XCTAssertEqual(PullRefreshMath.headScale(threshold + 5), PullRefreshMath.readyHeadScale)
        XCTAssertEqual(PullRefreshMath.readyHeadScale, 1.3, accuracy: 1e-9)
    }

    func testRefreshOnlyWhenReadyEnabledAndIdle() {
        XCTAssertTrue(PullRefreshMath.shouldRefresh(pull: threshold + 10, enabled: true, loading: false))
        XCTAssertFalse(PullRefreshMath.shouldRefresh(pull: threshold - 10, enabled: true, loading: false), "не дотянул")
        XCTAssertFalse(PullRefreshMath.shouldRefresh(pull: threshold + 10, enabled: false, loading: false), "офлайн")
        XCTAssertFalse(PullRefreshMath.shouldRefresh(pull: threshold + 10, enabled: true, loading: true), "уже грузится")
    }

    func testOpacityAndSpin() {
        XCTAssertEqual(PullRefreshMath.opacity(0), 0)
        XCTAssertEqual(PullRefreshMath.opacity(threshold / 2), 1, accuracy: 1e-9)
        XCTAssertEqual(PullRefreshMath.spinAngle(elapsed: 0, from: 90), 90, accuracy: 1e-9, "крутилка продолжает с угла отпускания")
        XCTAssertEqual(PullRefreshMath.spinAngle(elapsed: PullRefreshMath.spinPeriod / 4, from: 0), 90, accuracy: 1e-9)
        XCTAssertEqual(PullRefreshMath.spinAngle(elapsed: PullRefreshMath.spinPeriod, from: 30), 30, accuracy: 1e-9, "полный оборот")
    }
}
