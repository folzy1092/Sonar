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

    func testWrappedTransportStopsOnCurrentTrackButDecodeOrHTTPRemainsEligible() {
        let offline = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [
            NSUnderlyingErrorKey: NSError(domain: NSURLErrorDomain, code: URLError.networkConnectionLost.rawValue)
        ])
        for cause in [offline, URLError(.dataNotAllowed) as NSError] {
            XCTAssertTrue(FallbackGate.isNetwork(cause))
            XCTAssertFalse(FallbackGate.allows(.failed, attempts: 2, network: FallbackGate.isNetwork(cause)))
        }
        let terminal: [any Error] = [ServiceError.http("SoundCloud", 404),
                                     NSError(domain: "AVFoundationErrorDomain", code: -11821)]
        for cause in terminal {
            XCTAssertFalse(FallbackGate.isNetwork(cause))
            XCTAssertTrue(FallbackGate.allows(.failed, attempts: 2, network: FallbackGate.isNetwork(cause)))
        }
    }

    func testUnverifiedLoginDoesNotExhaustQueueOrBlameProvider() {
        XCTAssertTrue(FallbackGate.keepsCurrent(SoundCloudRepair.VerificationPending()))
        XCTAssertTrue(FallbackGate.keepsCurrent(URLError(.notConnectedToInternet)))
        XCTAssertTrue(FallbackGate.keepsCurrent(CancellationError()))
        XCTAssertTrue(FallbackGate.keepsCurrent(URLError(.cancelled)))
        XCTAssertFalse(FallbackGate.keepsCurrent(ServiceError.http("SoundCloud", 503)))
        let scoped = SoundCloudRepair.ResourceDenied(status: 403)
        XCTAssertFalse(FallbackGate.keepsCurrent(scoped))
        XCTAssertFalse(FallbackGate.mayRetryOwn(scoped))
        XCTAssertTrue(FallbackGate.allows(.failed, attempts: 2, network: FallbackGate.isNetwork(scoped)))
        XCTAssertTrue(FallbackGate.mayRetryOwn(ServiceError.http("SoundCloud", 503)))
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
