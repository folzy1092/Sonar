import XCTest
@testable import Sonar

final class ServiceCheckTests: XCTestCase {
    private struct Boom: LocalizedError {
        var errorDescription: String? { "SoundCloud: 401" }
    }

    func testSuccessMarksOk() async {
        let result = await ServiceChecker.run(connected: [.ym]) { _ in [] }
        XCTAssertEqual(result.map(\.service), [.ym])
        XCTAssertTrue(result[0].ok)
        XCTAssertNil(result[0].error)
        XCTAssertFalse(result[0].timedOut)
    }

    func testErrorKeepsServiceText() async {
        let result = await ServiceChecker.run(connected: [.sc]) { _ -> [String] in throw Boom() }
        XCTAssertEqual(result.count, 1)
        XCTAssertFalse(result[0].ok)
        XCTAssertEqual(result[0].error, "SoundCloud: 401")
        XCTAssertFalse(result[0].timedOut)
    }

    func testSlowServiceTimesOutWithoutWaiting() async {
        let clock = ContinuousClock()
        let started = clock.now
        let result = await ServiceChecker.run(connected: [.yt], timeout: .milliseconds(50)) { _ in
            try await Task.sleep(for: .seconds(30))
            return []
        }
        XCTAssertLessThan(clock.now - started, .seconds(5), "тайм-аут не должен ждать сам поиск")
        XCTAssertFalse(result[0].ok)
        XCTAssertTrue(result[0].timedOut)
        XCTAssertNil(result[0].error)
        XCTAssertGreaterThanOrEqual(result[0].ms, 50)
    }

    func testNothingConnectedChecksNothing() async {
        let calls = Counter()
        let result = await ServiceChecker.run(connected: []) { _ in
            await calls.bump()
            return []
        }
        XCTAssertTrue(result.isEmpty)
        let count = await calls.value
        XCTAssertEqual(count, 0)
    }

    func testOrderFollowsRegistryNotAnswers() async {
        // Яндекс отвечает последним, SoundCloud — первым, а список всё равно в порядке реестра.
        let connected: Set<ServiceID> = [.sp, .ym, .sc, .yt]
        let result = await ServiceChecker.run(connected: connected) { id in
            let delay: [ServiceID: Int] = [.sc: 0, .yt: 10, .sp: 20, .ym: 40]
            try await Task.sleep(for: .milliseconds(delay[id] ?? 0))
            return []
        }
        let expected = ServiceRegistry.implemented.map(\.id).filter(connected.contains)
        XCTAssertEqual(result.map(\.service), expected)
        XCTAssertEqual(result.map(\.service), [.sc, .ym, .yt, .sp])
    }

    func testServicesRunInParallel() async {
        let clock = ContinuousClock()
        let started = clock.now
        _ = await ServiceChecker.run(connected: [.sc, .ym, .yt]) { _ in
            try await Task.sleep(for: .milliseconds(300))
            return []
        }
        XCTAssertLessThan(clock.now - started, .milliseconds(1000), "три по 300 мс — параллельно, не 0.9 с")
    }

    func testStreamFailureWithLiveSearch() async {
        let result = await ServiceChecker.run(connected: [.sc], search: { _ in ["sc:1"] },
                                              stream: { _ in throw Unplayable(reason: .failed, message: "SoundCloud: 401") })
        XCTAssertFalse(result[0].ok, "API жив, а поток нет — не «работает»")
        XCTAssertEqual(result[0].stream, false)
        XCTAssertEqual(result[0].error, "SoundCloud: 401")
    }

    func testStreamStepOk() async {
        let result = await ServiceChecker.run(connected: [.sc], search: { _ in ["sc:1"] }, stream: { _ in })
        XCTAssertTrue(result[0].ok)
        XCTAssertEqual(result[0].stream, true)
    }

    func testPreviewTrackIsNotAStreamFailure() async {
        // первый трек — отрывок (свойство трека), второй играет: сервис жив
        let result = await ServiceChecker.run(connected: [.sc], search: { _ in ["sc:1", "sc:2"] }, stream: { ref in
            if ref == "sc:1" { throw Unplayable(reason: .preview, message: "отрывок") }
        })
        XCTAssertTrue(result[0].ok)
        XCTAssertEqual(result[0].stream, true)
    }

    func testVerdictLikeDesktop() {
        XCTAssertEqual(ServiceChecker.verdict(search: "HTTP 401", stream: nil).ok, false)
        XCTAssertNil(ServiceChecker.verdict(search: nil, stream: nil).stream, "сервис без потока — только поиск")
        let broken = ServiceChecker.verdict(search: nil, stream: (false, "HTTP 403"))
        XCTAssertEqual(broken.ok, false)
        XCTAssertEqual(broken.error, "HTTP 403")
        XCTAssertEqual(broken.stream, false)
    }

    func testSecondsFormatLikeDesktop() {
        XCTAssertEqual(ServiceChecker.seconds(420), "0.4")
        XCTAssertEqual(ServiceChecker.seconds(1500), "1.5")
        XCTAssertEqual(ServiceChecker.seconds(15000), "15.0")
    }

    private actor Counter {
        var value = 0
        func bump() { value += 1 }
    }
}
