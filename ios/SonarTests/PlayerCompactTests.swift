import XCTest
@testable import Sonar

/// Полный плеер компактного вида (IOS_COMPACT Э5): свайп по обложке и значок чипа источника.
final class PlayerCompactTests: XCTestCase {
    func testSwipeCountsPastThirdOrFling() {
        XCTAssertEqual(CoverSwipe.direction(dx: -130, predicted: -140, width: 360), .left, "дальше трети — следующий")
        XCTAssertEqual(CoverSwipe.direction(dx: 125, predicted: 130, width: 360), .right)
        XCTAssertNil(CoverSwipe.direction(dx: -80, predicted: -100, width: 360), "не дотянули — назад")
        XCTAssertEqual(CoverSwipe.direction(dx: -60, predicted: -400, width: 360), .left, "быстро — засчитано")
        XCTAssertNil(CoverSwipe.direction(dx: -60, predicted: 400, width: 360), "бросили в другую сторону — нет")
        XCTAssertNil(CoverSwipe.direction(dx: 0, predicted: 0, width: 360))
        XCTAssertNil(CoverSwipe.direction(dx: 300, predicted: 300, width: 0))
    }

    func testContextIcon() {
        XCTAssertEqual(PlayerContextIcon.of(context: "Любимые", isWave: false), .heart)
        XCTAssertEqual(PlayerContextIcon.of(context: "Sonar Mix", isWave: true), .wave)
        XCTAssertEqual(PlayerContextIcon.of(context: "Мой плейлист", isWave: false), .queue)
    }
}
