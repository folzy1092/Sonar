import XCTest
@testable import Sonar

final class FallbackGateTests: XCTestCase {
    func testUnavailableFallsBackAtOnce() {
        XCTAssertTrue(FallbackGate.allows(.unavailable, attempts: 1, network: false))
        XCTAssertTrue(FallbackGate.allows(.premium, attempts: 1, network: false))
    }

    func testFailedNeedsSecondAttempt() {
        XCTAssertFalse(FallbackGate.allows(.failed, attempts: 1, network: false), "первый сбой — свой поток ещё раз")
        XCTAssertTrue(FallbackGate.allows(.failed, attempts: 2, network: false))
    }

    func testTimeoutStaysOnOwnService() {
        XCTAssertTrue(FallbackGate.isNetwork(URLError(.timedOut)))
        XCTAssertFalse(FallbackGate.allows(.failed, attempts: 2, network: FallbackGate.isNetwork(URLError(.timedOut))))
        XCTAssertFalse(FallbackGate.isNetwork(Unplayable(reason: .failed, message: "HTTP 401")))
    }

    func testFailedToastNamesTheService() {
        let via = FallbackVia(ref: "ym:1", service: .ym, from: .sc, reason: .failed)
        XCTAssertEqual(FallbackPlan.toast(via, lang: .ru), "Играет из Яндекс Музыка: SoundCloud не отдал поток")
    }

    func testNewStartDropsRouteAfterFailure() {
        XCTAssertFalse(FallbackGate.keepsRoute(.failed, retry: false), "новый запуск — сначала свой поток")
        XCTAssertTrue(FallbackGate.keepsRoute(.failed, retry: true), "повтор плеера — замена остаётся")
        XCTAssertTrue(FallbackGate.keepsRoute(.unavailable, retry: false))
    }

    func testReturnOnlyAfterStreamFailure() {
        XCTAssertTrue(FallbackNotice.canReturn(FallbackVia(ref: "ym:1", service: .ym, from: .sc, reason: .failed)))
        XCTAssertFalse(FallbackNotice.canReturn(FallbackVia(ref: "ym:1", service: .ym, from: .sc, reason: .unavailable)))
        XCTAssertFalse(FallbackNotice.canReturn(nil))
    }
}
