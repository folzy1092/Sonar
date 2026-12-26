import XCTest
@testable import Sonar

final class SonarConnectionProbeTests: XCTestCase {
    typealias Reply = SonarConnectionProbe.Reply
    typealias Report = SonarConnectionProbe.Report
    private let ru = URL(string: "https://try-sonar.ru/api")!
    private let other = URL(string: "https://other.invalid/api")!
    private static let ok = Reply.http(200, Data(#"{"ok":true}"#.utf8))
    private static let control = Reply.http(204, Data())

    private actor Calls {
        var requests: [(URL, Bool)] = []
        func record(_ url: URL, _ health: Bool) { requests.append((url, health)) }
    }

    func testDecisionTableAndOrder() async {
        let cases: [(Reply, Reply, URL, Report)] = [
            (Self.control, .route, ru, .controlOnlyRestrictedRU), (Self.control, .route, other, .controlOnly),
            (.route, Self.ok, ru, .sonarOK), (.other, Self.ok, ru, .sonarOK),
            (Self.control, Self.ok, ru, .sonarOK), (.http(200, Data()), .route, ru, .bothUnreachable),
            (.http(302, Data()), .route, ru, .bothUnreachable), (.http(204, Data("x".utf8)), .route, ru, .bothUnreachable),
            (Self.control, .http(503, Data()), ru, .serverError), (.route, .http(502, Data()), ru, .serverError),
            (Self.control, .http(401, Data()), ru, .unverified), (Self.control, .http(403, Data()), ru, .unverified),
            (Self.control, .http(200, Data("portal".utf8)), ru, .unverified),
            (Self.control, .http(200, Data(#"{"ok":false}"#.utf8)), ru, .unverified),
            (Self.control, .other, ru, .unverified), (Self.control, .offline, ru, .noInternet)
        ]
        for (control, health, base, expected) in cases {
            let calls = Calls()
            let probe = SonarConnectionProbe(fetch: { url, sonar in
                await calls.record(url, sonar)
                return sonar ? health : control
            }, offline: { false })
            let actual = await probe.run(base: base)
            XCTAssertEqual(actual, expected)
            let requests = await calls.requests
            XCTAssertEqual(requests.map(\.0), [URL(string:"https://www.google.com/generate_204")!, base.appendingPathComponent("health")])
            XCTAssertEqual(requests.map(\.1), [false, true])
            XCTAssertEqual(actual?.message.contains("VPN"), [.controlOnlyRestrictedRU, .controlOnly].contains(expected))
            XCTAssertEqual(actual?.message.contains(".ru"), expected == .controlOnlyRestrictedRU)
        }
    }

    func testOfflineAndUnsafeBaseProduceNoRequests() async {
        for (base, offline) in [(ru, true), (URL(string:"http://example.invalid/api")!, false),
                                (URL(string:"https://user:pass@example.invalid/api")!, false),
                                (URL(string:"https://example.invalid/api?token=fixture")!, false)] {
            let probe = SonarConnectionProbe(fetch: { _, _ in XCTFail("network is disabled"); return .route }, offline: { offline })
            let report = await probe.run(base: base)
            XCTAssertNil(report)
        }
    }

    private final class Flags: @unchecked Sendable {
        private let lock = NSLock()
        private var _time: TimeInterval = 10
        private var _offline = false
        var now: TimeInterval { lock.lock(); defer { lock.unlock() }; return _time }
        var offline: Bool { lock.lock(); defer { lock.unlock() }; return _offline }
        func afterTTL() { lock.lock(); _time += 31; lock.unlock() }
        func goOffline() { lock.lock(); _offline = true; lock.unlock() }
    }

    func testOfflineBetweenProbesSkipsSonarAndNoCache() async {
        let state = Flags()
        let calls = Calls()
        let probe = SonarConnectionProbe(fetch: { url, isHealth in
            await calls.record(url, isHealth)
            state.goOffline()
            return Self.control
        }, offline: { state.offline })
        let first = await probe.run(base: ru), second = await probe.run(base: ru)
        XCTAssertNil(first); XCTAssertNil(second)
        let count = await calls.requests.count
        XCTAssertEqual(count, 1)
    }

    func testSharedFlightAndTTL() async {
        let state = Flags()
        let calls = Calls()
        let probe = SonarConnectionProbe(fetch: { url, health in
            await calls.record(url, health)
            if !health { try? await Task.sleep(nanoseconds: 20_000_000) }
            return health ? Self.ok : Self.control
        }, offline: { false }, clock: { state.now })
        let base = ru
        async let first = probe.run(base: base)
        async let second = probe.run(base: base)
        let (a,b) = await (first,second)
        let cached = await probe.run(base: ru)
        XCTAssertEqual(a, .sonarOK); XCTAssertEqual(b, a); XCTAssertEqual(cached, a)
        var count = await calls.requests.count; XCTAssertEqual(count, 2)
        state.afterTTL()
        let next = await probe.run(base: ru); XCTAssertEqual(next, a)
        count = await calls.requests.count; XCTAssertEqual(count, 4)
    }
}
