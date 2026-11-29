import XCTest
@testable import Sonar

/// Фон плеера (IOS_COMPACT Б1): счёт фоновых задач, причины «следующий не подгружен», дописывание очереди.
@MainActor
final class BackgroundHoldTests: XCTestCase {
    private final class FakeSystem: BackgroundHoldSystem {
        var begun: [String] = []
        var ended: [Int] = []
        var expirations: [Int: @MainActor @Sendable () -> Void] = [:]
        private var next = 100

        func begin(_ name: String, expired: @escaping @MainActor @Sendable () -> Void) -> Int {
            next += 1
            begun.append(name)
            expirations[next] = expired
            return next
        }

        func end(_ id: Int) { ended.append(id) }
    }

    func testNestedBeginsEndSeparately() {
        let system = FakeSystem()
        let hold = BackgroundHold(system: system)
        let a = hold.begin("track")
        let b = hold.begin("artwork")
        XCTAssertEqual(hold.count, 2)
        hold.end(b)
        XCTAssertTrue(hold.isOpen(a))
        XCTAssertFalse(hold.isOpen(b))
        hold.end(a)
        XCTAssertEqual(hold.count, 0)
        XCTAssertEqual(system.begun, ["track", "artwork"])
        XCTAssertEqual(system.ended, [102, 101])
    }

    func testSecondEndIsHarmless() {
        let system = FakeSystem()
        let hold = BackgroundHold(system: system)
        let a = hold.begin("track")
        hold.end(a)
        hold.end(a)
        XCTAssertEqual(system.ended.count, 1, "система закрывает задачу один раз")
        var held: BackgroundHold.Token? = hold.begin("track")
        hold.end(&held)
        XCTAssertNil(held)
        hold.end(&held)
        XCTAssertEqual(system.ended.count, 2)
    }

    func testExpirationClosesTaskAndLaterEndDoesNothing() {
        let system = FakeSystem()
        let hold = BackgroundHold(system: system)
        let a = hold.begin("track")
        system.expirations[101]?()
        XCTAssertFalse(hold.isOpen(a))
        XCTAssertEqual(system.ended, [101])
        hold.end(a)
        XCTAssertEqual(system.ended, [101], "после истечения — не закрываем второй раз")
    }

    // MARK: - Почему следующий не подгружен

    private func facts(hasNext: Bool = true, gapless: Bool = true, preloading: Bool = false, failure: String? = nil,
                       blend: Bool = false, durationKnown: Bool = true, topUpPending: Bool = false) -> PreloadMiss.Facts {
        .init(hasNext: hasNext, gapless: gapless, preloading: preloading, failure: failure, blend: blend,
              durationKnown: durationKnown, topUpPending: topUpPending)
    }

    func testMissReasons() {
        XCTAssertNil(PreloadMiss.reason(facts(hasNext: false)), "очередь кончилась — так и надо")
        XCTAssertEqual(PreloadMiss.reason(facts(hasNext: false, topUpPending: true)),
                       "очередь кончилась раньше, чем дописались похожие")
        XCTAssertNil(PreloadMiss.reason(facts(gapless: false)), "бесшовность выключена — пауза задумана")
        XCTAssertEqual(PreloadMiss.reason(facts(preloading: true, failure: "таймаут, -1001")),
                       "ссылка не получена: таймаут, -1001")
        XCTAssertEqual(PreloadMiss.reason(facts(preloading: true)), "ссылка ещё грузилась")
        XCTAssertEqual(PreloadMiss.reason(facts(blend: true)), "сведение не подготовило пару")
        XCTAssertEqual(PreloadMiss.reason(facts(durationKnown: false)), "длина трека неизвестна")
        XCTAssertEqual(PreloadMiss.reason(facts()), "подгрузка не успела начаться")
    }

    func testDescribeHidesLinks() {
        let error = URLError(.timedOut, userInfo: [NSURLErrorFailingURLStringErrorKey: "https://cf-hls.sndcdn.com/secret"])
        XCTAssertEqual(PreloadMiss.describe(error), "таймаут, -1001")
        XCTAssertEqual(PreloadMiss.describe(ServiceError(message: "трек удалён")), "трек удалён")
    }

    // MARK: - Когда дописывать очередь

    func testLastCallOnlyOnLastTrackNearEnd() {
        XCTAssertTrue(Autoplay.needsLastCall(left: 0, remaining: 60))
        XCTAssertTrue(Autoplay.needsLastCall(left: 0, remaining: 5))
        XCTAssertFalse(Autoplay.needsLastCall(left: 0, remaining: 61), "до конца ещё больше минуты")
        XCTAssertFalse(Autoplay.needsLastCall(left: 1, remaining: 10), "есть следующий — хватит обычного правила")
        XCTAssertFalse(Autoplay.needsLastCall(left: 0, remaining: 0), "трек уже кончился")
    }
}
