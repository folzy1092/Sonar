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

    // MARK: Карусель обложек (COMMUNITY Э9 п.3)

    func testMiniNativePanUsesDisplacementAndOnlyHorizontalFling() {
        XCTAssertTrue(MiniPageMotion.beginsHorizontally(dx: 10, dy: 2))
        XCTAssertTrue(MiniPageMotion.beginsHorizontally(dx: -10, dy: 2))
        XCTAssertFalse(MiniPageMotion.beginsHorizontally(dx: 10, dy: 9))
        XCTAssertFalse(MiniPageMotion.beginsHorizontally(dx: 0, dy: 20))
        XCTAssertFalse(MiniPageMotion.beginsHorizontally(dx: 0, dy: 0))
        for width in [140.0, 360.0, 420.0] {
            XCTAssertEqual(MiniPageMotion.release(dx: width * 0.4, dy: 2, velocity: 0, width: width), .right)
            XCTAssertEqual(MiniPageMotion.release(dx: -width * 0.4, dy: 2, velocity: 0, width: width), .left)
            XCTAssertNil(MiniPageMotion.release(dx: width * 0.2, dy: 2, velocity: 0, width: width))
            XCTAssertEqual(MiniPageMotion.release(dx: width * 0.2, dy: 2, velocity: width * 4, width: width), .right)
            XCTAssertNil(MiniPageMotion.release(dx: width * 0.2, dy: 2, velocity: -width * 8, width: width))
            XCTAssertNil(MiniPageMotion.release(dx: width * 0.4, dy: width * 0.5, velocity: width * 4, width: width))
            XCTAssertNil(MiniPageMotion.release(dx: 0, dy: 0, velocity: width * 4, width: width))
        }
    }

    func testMiniPlayerMovesOneWholePagePerGesture() {
        for width in [140.0, 360.0, 420.0] {
            let step = CoverCarousel.step(width: width)
            XCTAssertEqual(MiniPageMotion.offset(dx: -37, width: width, free: true), -37)
            XCTAssertEqual(MiniPageMotion.offset(dx: -5000, width: width, free: true), -step)
            XCTAssertEqual(MiniPageMotion.offset(dx: 5000, width: width, free: true), step)
            XCTAssertLessThan(abs(MiniPageMotion.offset(dx: -5000, width: width, free: false)), width * CoverCarousel.resistShare)
        }
        XCTAssertEqual(MiniPageMotion.offset(dx: 20, width: 0, free: true), 0)
    }

    func testCarouselFollowsFingerWhenFree() {
        XCTAssertEqual(CoverCarousel.offset(dx: -120, width: 360, free: true), -120, "1:1 за пальцем")
        XCTAssertEqual(CoverCarousel.offset(dx: 75, width: 360, free: true), 75)
    }

    func testCarouselResistsWithoutNeighbor() {
        let limit = 360 * CoverCarousel.resistShare
        let small = CoverCarousel.offset(dx: 40, width: 360, free: false)
        let big = CoverCarousel.offset(dx: 400, width: 360, free: false)
        let huge = CoverCarousel.offset(dx: 5000, width: 360, free: false)
        XCTAssertGreaterThan(small, 0)
        XCTAssertLessThan(small, 40, "сопротивление: меньше, чем палец")
        XCTAssertGreaterThan(big, small, "тянешь дальше — чуть дальше")
        XCTAssertLessThan(huge, limit, "не дальше предела")
        XCTAssertEqual(CoverCarousel.offset(dx: -400, width: 360, free: false), -big, accuracy: 1e-9, "в обе стороны одинаково")
        XCTAssertEqual(CoverCarousel.offset(dx: 0, width: 360, free: false), 0)
        XCTAssertEqual(CoverCarousel.offset(dx: 50, width: 0, free: false), 0)
    }

    func testCarouselTargetIsNeighborPage() {
        let step = CoverCarousel.step(width: 360)
        XCTAssertEqual(step, 360 + CoverCarousel.gap)
        XCTAssertEqual(CoverCarousel.target(direction: .left, free: true, width: 360), -step, "влево — правая страница встаёт на место")
        XCTAssertEqual(CoverCarousel.target(direction: .right, free: true, width: 360), step)
        XCTAssertNil(CoverCarousel.target(direction: nil, free: true, width: 360), "не засчитали — назад")
        XCTAssertNil(CoverCarousel.target(direction: .left, free: false, width: 360), "соседа нет — назад")
        XCTAssertEqual(CoverCarousel.slot(.left), 1)
        XCTAssertEqual(CoverCarousel.slot(.right), -1)
    }

    func testCarouselRebaseKeepsPicture() {
        // свайп влево на −150: правый сосед стоял на −150 + шаг — после смены трека текущая там же
        let step = CoverCarousel.step(width: 360)
        XCTAssertEqual(CoverCarousel.rebased(shift: -150, direction: .left, width: 360), -150 + step)
        XCTAssertEqual(CoverCarousel.rebased(shift: 140, direction: .right, width: 360), 140 - step)
    }

    func testCarouselSpringFollowsFingerSpeed() {
        // после смены трека: стоим на 226, едем к 0, палец летел влево со скоростью 1500
        XCTAssertEqual(CoverCarousel.relativeVelocity(-1500, from: 226, to: 0), 1500.0 / 226, accuracy: 1e-9)
        XCTAssertEqual(CoverCarousel.relativeVelocity(1500, from: 226, to: 0), 0, "палец шёл от цели — с нуля")
        XCTAssertEqual(CoverCarousel.relativeVelocity(-100_000, from: 226, to: 0), CoverCarousel.maxRelativeVelocity)
        XCTAssertEqual(CoverCarousel.relativeVelocity(-1500, from: 0, to: 0), 0, "уже на месте")
        XCTAssertEqual(CoverCarousel.duration(velocity: 0), CoverCarousel.slowDuration)
        XCTAssertEqual(CoverCarousel.duration(velocity: -10_000), CoverCarousel.fastDuration)
        XCTAssertLessThan(CoverCarousel.duration(velocity: 2000), CoverCarousel.duration(velocity: 500), "быстрее бросок — короче")
    }

    func testCarouselNeighbor() {
        XCTAssertEqual(CoverCarousel.neighborPos(.next, pos: 0, length: 3, repeat: .off), 1)
        XCTAssertNil(CoverCarousel.neighborPos(.next, pos: 2, length: 3, repeat: .off), "конец очереди без повтора")
        XCTAssertEqual(CoverCarousel.neighborPos(.next, pos: 2, length: 3, repeat: .all), 0, "повтор — по кругу")
        XCTAssertEqual(CoverCarousel.neighborPos(.next, pos: 1, length: 3, repeat: .one), 2, "свайп не держит повтор трека")
        XCTAssertNil(CoverCarousel.neighborPos(.next, pos: 0, length: 1, repeat: .all), "единственный трек — соседа нет")
        XCTAssertEqual(CoverCarousel.neighborPos(.previous, pos: 2, length: 3, repeat: .off), 1)
        XCTAssertNil(CoverCarousel.neighborPos(.previous, pos: 0, length: 3, repeat: .all), "начало очереди")
        XCTAssertNil(CoverCarousel.neighborPos(.like, pos: 1, length: 3, repeat: .off), "лайк — не смена трека")
        XCTAssertNil(CoverCarousel.neighborPos(.off, pos: 1, length: 3, repeat: .off))
        XCTAssertNil(CoverCarousel.neighborPos(.next, pos: 0, length: 0, repeat: .off))
    }

    func testCarouselPageIDKeepsDuplicates() {
        XCTAssertEqual(CoverCarousel.pageID("sc:1", slot: 1, taken: ["sc:2"]), "sc:1", "обычно — ref, вид соседа переходит в текущий")
        XCTAssertEqual(CoverCarousel.pageID("sc:1", slot: 1, taken: ["sc:1"]), "sc:1#1", "тот же трек соседом — отдельная страница")
        XCTAssertNotEqual(CoverCarousel.pageID("sc:1", slot: -1, taken: ["sc:1", "sc:1#1"]), "sc:1#1")
    }

    func testCoverTapFeedbackIsShort() {
        XCTAssertEqual(CoverTapFeedback.pressDuration + CoverTapFeedback.releaseDuration, 0.15, accuracy: 0.03)
        XCTAssertLessThan(CoverTapFeedback.scale, 1)
        XCTAssertGreaterThan(CoverTapFeedback.scale, 0.9, "лёгкое сжатие")
    }

    func testContextIcon() {
        XCTAssertEqual(PlayerContextIcon.of(context: "Любимые", isWave: false), .heart)
        XCTAssertEqual(PlayerContextIcon.of(context: "Sonar Mix", isWave: true), .wave)
        XCTAssertEqual(PlayerContextIcon.of(context: "Мой плейлист", isWave: false), .queue)
    }
}


extension PlayerCompactTests {
    func testCoverTapSequenceUsesOneBoundedWindowForConfiguredGestures() {
        XCTAssertEqual(CoverTapSequence.window, .milliseconds(420))
        XCTAssertEqual(CoverTapSequence.result(count: 1, double: false, triple: false, expired: false), .toggle)
        XCTAssertNil(CoverTapSequence.result(count: 1, double: true, triple: true, expired: false))
        XCTAssertEqual(CoverTapSequence.result(count: 1, double: true, triple: true, expired: true), .toggle)
        XCTAssertEqual(CoverTapSequence.result(count: 2, double: true, triple: false, expired: false), .double)
        XCTAssertNil(CoverTapSequence.result(count: 2, double: true, triple: true, expired: false))
        XCTAssertEqual(CoverTapSequence.result(count: 2, double: true, triple: true, expired: true), .double)
        XCTAssertEqual(CoverTapSequence.result(count: 3, double: false, triple: true, expired: false), .triple)
    }
}
