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

    func testVisibilityEndsWithGestureAndNeverShowsDisabled() {
        let overpull = threshold * 2
        XCTAssertTrue(PullRefreshMath.isVisible(pull: overpull, enabled: true, interacting: true, loading: false))
        XCTAssertFalse(PullRefreshMath.isVisible(pull: overpull, enabled: true, interacting: false, loading: false),
                       "native rebound cannot revive the overlay")
        XCTAssertTrue(PullRefreshMath.isVisible(pull: 0, enabled: true, interacting: false, loading: true))
        XCTAssertFalse(PullRefreshMath.isVisible(pull: overpull, enabled: false, interacting: true, loading: true))
        XCTAssertFalse(PullRefreshMath.isVisible(pull: PullRefreshMath.showFrom, enabled: true, interacting: true, loading: false))
    }

    func testArrowHeadIsCenteredSymmetricAndFitsStrokeAtEveryPhase() {
        let diameter = 22.0
        for step in 1...120 {
            let arc = PullRefreshMath.fullArc * Double(step) / 120
            for scale in [1.0, PullRefreshMath.readyHeadScale, 2.0] {
                let arrow = PullRefreshMath.arrowGeometry(diameter: diameter, arc: arc, head: scale)
                // Rotation does not change distance from the center; include half the 2.2pt stroke.
                for point in [arrow.arcEnd, arrow.tip, arrow.innerWing, arrow.outerWing] {
                    XCTAssertLessThanOrEqual(hypot(Double(point.x), Double(point.y)) + 1.1, diameter / 2)
                }
                let inner = hypot(Double(arrow.innerWing.x - arrow.tip.x), Double(arrow.innerWing.y - arrow.tip.y))
                let outer = hypot(Double(arrow.outerWing.x - arrow.tip.x), Double(arrow.outerWing.y - arrow.tip.y))
                XCTAssertEqual(inner, outer, accuracy: 1e-8)
                let endToTip = hypot(Double(arrow.tip.x - arrow.arcEnd.x), Double(arrow.tip.y - arrow.arcEnd.y))
                XCTAssertGreaterThan(endToTip, 0)
                // Tangency: the tip extends along the arc direction, not radially away.
                let dot = Double(arrow.arcEnd.x) * Double(arrow.tip.x - arrow.arcEnd.x)
                    + Double(arrow.arcEnd.y) * Double(arrow.tip.y - arrow.arcEnd.y)
                XCTAssertEqual(dot, 0, accuracy: 1e-8)
            }
        }
    }
}
