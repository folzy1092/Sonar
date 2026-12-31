import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import Sonar

final class PlaybackTraceTests: XCTestCase {
    private final class Capture: @unchecked Sendable {
        private let lock = NSLock()
        private var values: [String] = []
        func add(_ e: HTTP.PlaybackObservation) {
            lock.withLock {
                values.append("\(e.stage) \(e.service) \(e.endpoint) \(e.status ?? 0) \(e.urlCode ?? 0)")
            }
        }
        var events: [String] { lock.withLock { values } }
    }
    private final class MockTransport: URLProtocol, @unchecked Sendable {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            if request.url?.path == "/offline" {
                client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
                return
            }
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: 401, httpVersion: nil,
                                headerFields: nil)!, cacheStoragePolicy: .notAllowed)
            client?.urlProtocolDidFinishLoading(self)
        }
        override func stopLoading() {}
    }

    func testHTTPEventsBelongOnlyToPlaybackTaskAndNeverIncludeKeysOrIdentity() async {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [MockTransport.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        var privateRequest = URLRequest(url: URL(string: "https://example.invalid/tracks/private-id?key=private-value")!)
        privateRequest.setValue("private-token", forHTTPHeaderField: "Authorization")
        let request = privateRequest
        let separate = URLRequest(url: URL(string: "https://example.invalid/offline")!)
        let capture = Capture()
        await HTTP.$playbackObserver.withValue({ capture.add($0) }) {
            _ = try? await HTTP.data(request, service: "SoundCloud", session: session)
            _ = try? await HTTP.data(separate, service: "private-name", session: session)
            await Task.detached {
                _ = try? await HTTP.data(request, service: "SoundCloud", session: session)
            }.value
        }
        XCTAssertEqual(capture.events, ["http.begin sc tracks 0 0", "http.response sc tracks 401 0",
                                        "http.begin other other 0 0", "http.transport other other 0 -1009"])
    }

    func testOnlyGeneratedBlendIDShapeMayEnterHandoffTrace() {
        XCTAssertEqual(PlaybackTrace.Field(blendID: "t4-16a5").text, "blendId=t4-16a5")
        for value in ["", "t1-", "t1-abcd\n", "t1234567890-abcd", "https://example.invalid", "t1-zbcd"] {
            XCTAssertEqual(PlaybackTrace.Field(blendID: value).text, "blendId=none")
        }
    }

    func testTapMonitorAfterHealthyHandoffContinuesUntilTrackEnd() {
        var watch = PlaybackOutputWatch()
        func observe(_ time: Double, age: Int?, input: Int? = -18, output: Int? = -18, expected: Bool = true) -> String? {
            let state = PlaybackOutputWatch.classify(expected: expected, hls: false, hasTap: true, delayed: false,
                window: time, ageMs: age, scope: age == nil ? .missing : .current, input: input, output: output)
            return watch.event(state, elapsed: time).map(String.init(describing:))
        }
        XCTAssertEqual(observe(0.25, age: 18), "output.monitor")
        XCTAssertEqual(observe(3, age: 2800), "output.stale") // no later AV callback needed
        XCTAssertEqual(observe(15, age: 14800), "output.stale")
        XCTAssertNil(observe(20, age: 19800))
        XCTAssertEqual(observe(75, age: 74800), "output.stale")
        XCTAssertEqual(observe(80, age: 50), "output.recovered") // internal samples only
        XCTAssertEqual(observe(85, age: 30, output: -120), "output.dsp_silent")
        XCTAssertEqual(observe(90, age: 2000, expected: false), "output.monitor") // pause/duck/intentional fade
    }

    func testPeakAndClassificationDoNotConfuseQuietTapsBypassAndMissingCallbacks() {
        typealias W = PlaybackOutputWatch
        XCTAssertEqual(W.db(0.0001), -80)
        XCTAssertEqual(W.db(0.5), -6)
        XCTAssertEqual(W.db(0), -120)
        XCTAssertNil(W.db(.nan))
        XCTAssertNil(W.db(nil))
        func state(hls: Bool = false, tap: Bool = true, delayed: Bool = false, win: Double = 3,
                   age: Int? = 40, invalid: Bool = false, input: Int? = -9, output: Int? = -12) -> W.Condition {
            W.classify(expected: true, hls: hls, hasTap: tap, delayed: delayed, window: win, ageMs: age,
                       scope: invalid ? .invalid : (age == nil ? .missing : .current), input: input, output: output)
        }
        XCTAssertEqual(state(hls: true), .hls)
        XCTAssertEqual(state(tap: false), .noTap)
        XCTAssertEqual(state(delayed: true, age: 5000), .delayedPoll)
        XCTAssertEqual(state(win: 0.25, age: nil), .settling)
        XCTAssertEqual(state(age: nil), .noBlock)
        XCTAssertEqual(state(age: nil, invalid: true), .invalidBuffer)
        XCTAssertEqual(state(age: 2000, input: nil, output: nil), .staleTap)
        XCTAssertEqual(state(input: -100, output: -120), .quietInput)
        XCTAssertEqual(state(input: nil, output: nil), .unmeasured)
        XCTAssertEqual(state(input: -18, output: -90), .attenuated)
        XCTAssertEqual(state(), .liveTap) // a human can still hear silence
    }

    func testFreshBeforeEpochAndNewInvalidCannotProveCurrentOutput() {
        typealias W = PlaybackOutputWatch
        func state(good: Double?, bad: Double?, start: Double, now: Double, seeking: Bool = false) -> W.Condition {
            let scope = W.scope(validAt: good, invalidAt: bad, after: start, seeking: seeking)
            return W.classify(expected: true, hls: false, hasTap: true, delayed: false, window: now - start,
                ageMs: good.map { Int((now - $0) * 1000) }, scope: scope, input: -18, output: -18)
        }
        // Both would have been classified as live: a 90ms pre-route sample, and a good tap followed by bad PCM.
        XCTAssertEqual(state(good: 9.99, bad: nil, start: 10, now: 10.08), .settling)
        XCTAssertEqual(state(good: 10.01, bad: 10.02, start: 10, now: 10.08), .invalidBuffer)
        XCTAssertEqual(state(good: 10.02, bad: 10.02, start: 10, now: 10.08), .invalidBuffer)
        XCTAssertEqual(state(good: 10, bad: 9.99, start: 10, now: 13), .noBlock)
        XCTAssertEqual(state(good: 9.9, bad: 9.99, start: 10, now: 10.08), .settling)
        XCTAssertEqual(state(good: 10.05, bad: 10.01, start: 10, now: 10.08), .liveTap)
        // AVPlayer can continue callbacks between request and actual seek completion.
        XCTAssertEqual(state(good: 11.9, bad: nil, start: 10, now: 12, seeking: true), .seeking)
        XCTAssertEqual(state(good: 11.9, bad: nil, start: 12, now: 12.01), .settling)
        XCTAssertEqual(state(good: 12.005, bad: nil, start: 12, now: 12.01), .liveTap)
    }

    func testMonitorScheduleDenseThenBoundedAndNeverReplaysDelayedPolls() {
        XCTAssertEqual(PlaybackOutputWatch.delay(0, background: false), 0.25)
        XCTAssertEqual(PlaybackOutputWatch.delay(3, background: false), 2)
        XCTAssertEqual(PlaybackOutputWatch.delay(13, background: false), 2)
        XCTAssertEqual(PlaybackOutputWatch.delay(109, background: false), 5)
        XCTAssertEqual(PlaybackOutputWatch.delay(109, background: true), 15)
    }

    func testFractionalRatesAndUnknownAreDistinct() {
        XCTAssertEqual(PlaybackTrace.rateMilli(1.077), 1077)
        XCTAssertEqual(PlaybackTrace.rateMilli(0), 0)
        XCTAssertEqual(PlaybackTrace.rateMilli(nil), -1)
        XCTAssertEqual(PlaybackTrace.rateMilli(.nan), -1)
    }

    func testSessionIdentitySourcesAndStagesDoNotDiscloseRefs() {
        var ids = PlaybackTrace.Identity()
        let secret = "private-user/path?oauth_token=not-for-logs"
        let number = ids.number(secret)
        XCTAssertNotEqual(number, ids.number("another"))
        XCTAssertEqual(number, ids.number(secret))
        let trace = PlaybackTrace.Attempt(id: 4, track: number, generation: 9, lane: .blendB, start: 5)
        let failed = trace.line("resolve.failed", fields: [.init("svc", tag: "sc"), .init("unknown", tag: secret)],
                                now: 24.75, date: Date(timeIntervalSince1970: 0))
        XCTAssertEqual(failed, "00:00:00.000 PLAY op=4 track=1 gen=9 lane=blendB +19750ms resolve.failed svc=sc unknown=none")
        XCTAssertTrue(trace.line("resolve.stale_error", now: 25).contains("+20000ms resolve.stale_error"))
        XCTAssertFalse(failed.contains(secret))
    }

    func testTransportTakesPriorityAndNativeErrorsNeverSerializeUserInfo() {
        let hidden = "https://example.invalid/a?token=hidden"
        let inner = NSError(domain: NSURLErrorDomain, code: NSURLErrorNetworkConnectionLost,
                            userInfo: [NSLocalizedDescriptionKey: hidden])
        let outer = NSError(domain: "AVFoundationErrorDomain", code: -11800,
                            userInfo: [NSUnderlyingErrorKey: inner, NSLocalizedDescriptionKey: hidden])
        XCTAssertEqual(PlaybackTrace.failure(outer, http: 401).map(\.text), ["error=connection_lost", "urlCode=-1005"])
        XCTAssertEqual(PlaybackTrace.failure(NSError(domain: hidden, code: 199)).map(\.text), ["error=other"])
        XCTAssertEqual(PlaybackTrace.failure(NSError(domain: hidden, code: 0), http: 401).map(\.text), ["error=rejected_401", "status=401"])
        XCTAssertEqual(PlaybackTrace.failure(CancellationError()).map(\.text), ["error=cancelled"])
    }

    @MainActor
    func testRouteGenerationDoesNotReuseRetiredObjectOrInventMissedProbes() {
        let trace = PlaybackRouteTrace()
        var item: NSObject? = NSObject()
        weak var witness = item
        let original = trace.identify(item!)
        trace.change(at: 1)
        XCTAssertEqual(original.created, 0)
        XCTAssertEqual(trace.identify(item!).id, original.id)
        XCTAssertEqual(trace.generation, 1)
        XCTAssertTrue(trace.firstAction(1))
        XCTAssertFalse(trace.firstAction(1))
        XCTAssertTrue(trace.firstAction(2))
        item = nil
        XCTAssertNil(witness)
        let next = trace.identify(NSObject())
        XCTAssertNotEqual(next.id, original.id)
        XCTAssertEqual(next.created, 1)
        XCTAssertEqual(PlaybackRouteTrace.nextPoint(after: 0, elapsed: 50), 50)
        XCTAssertEqual(PlaybackRouteTrace.nextPoint(after: 50, elapsed: 1_700), 1_000)
        XCTAssertNil(PlaybackRouteTrace.nextPoint(after: 1_000, elapsed: 1_700))
        XCTAssertEqual(PlaybackRouteTrace.nextPoint(after: 1_000, elapsed: 6_000), 5_000)
    }

    @MainActor
    func testManualRateSamplesAreBoundedButFirstMarkedActionIsNeverLost() {
        let trace = PlaybackRouteTrace()
        XCTAssertTrue(trace.manualRate(at: 1, marker: nil).record)
        XCTAssertFalse(trace.manualRate(at: 1.1, marker: nil).record)
        let first = trace.manualRate(at: 1.2, marker: 1)
        XCTAssertTrue(first.record)
        XCTAssertTrue(first.markAction)
        XCTAssertFalse(trace.manualRate(at: 1.3, marker: 1).record)
        let later = trace.manualRate(at: 1.8, marker: 1)
        XCTAssertTrue(later.record)
        XCTAssertFalse(later.markAction)
        let newMarker = trace.manualRate(at: 1.9, marker: 2)
        XCTAssertTrue(newMarker.record)
        XCTAssertTrue(newMarker.markAction)
        XCTAssertFalse(trace.manualRate(at: .nan, marker: 3).record)
    }

    func testPinnedRouteKeepsSeveralSnapshotsWithinIncidentSecond() {
        var ring = PlaybackTrace.Ring()
        ring.limit = 20 * 1024
        for i in 0..<5 {
            ring.route("burst-\(i) " + String(repeating: "a", count: 1000), uptime: 10.1 + Double(i) * 0.1, priority: 2, pin: false)
        }
        ring.route("incident-marker", uptime: 10.9, priority: 4, pin: true)
        // Force normal ring eviction after the incident.
        for i in 0..<40 { ring.add("later-\(i) " + String(repeating: "b", count: 1000)) }
        let output = ring.text
        for i in 0..<5 { XCTAssertTrue(output.contains("burst-\(i) ")) }
        XCTAssertTrue(output.contains("incident-marker"))
        XCTAssertLessThanOrEqual(output.utf8.count, ring.limit)
    }

    func testRouteHistoryIsClearedOnAccountChange() {
        let journal = Journal()
        journal.route("marker", [.init("routeGeneration", 23)], priority: 4, pin: true)
        XCTAssertTrue(journal.sessionText().contains("ROUTE marker routeGeneration=23"))
        journal.clearPlaybackTrace(through: 4)
        XCTAssertFalse(journal.sessionText().contains("ROUTE marker"))
    }

    func testTraceRingKeepsCompleteUTF8Records() {
        var ring = PlaybackTrace.Ring()
        ring.limit = 14
        for line in ["пр","😀","字","ok"] { ring.add(line) }
        XCTAssertEqual(ring.text, "😀\n字\nok")
        ring.add(String(repeating: "я", count: 40))
        XCTAssertEqual(ring.bytes, "😀\n字\nok\n".utf8.count)
        for i in 0..<4_000 { ring.add("i=\(i)") }
        XCTAssertEqual(ring.text, "i=3998\ni=3999")
    }

    func testLegacyURLAndHeaderSanitization() {
        let text = "one https://private.test/path?secret=hidden#raw\nAuthorization: Bearer abcdef1234\nCookie: s=my-private-cookie\nfile:///Users/private/user.mp3\nitem.ready"
        let out = LogMask.forExport(text)
        XCTAssertEqual(out, "one [url]\n[header]\n[header]\n[url]\nitem.ready")
    }

    func testBackgroundNoiseDoesNotEvictPlaybackAndExportIsBounded() throws {
        let journal = Journal(capacity: 3)
        let trace = PlaybackTrace.Attempt(id: 1, track: 1, generation: 1, lane: .blendB, start: ProcessInfo.processInfo.systemUptime)
        journal.trace(trace, "resolve.begin")
        for _ in 0..<800 { journal.append(.warn, "unrelated background check") }
        journal.trace(trace, "resolve.stale_error")
        let manual = journal.sessionText()
        XCTAssertTrue(manual.contains("resolve.begin"))
        XCTAssertTrue(manual.contains("resolve.stale_error"))
        XCTAssertEqual(manual.components(separatedBy: "unrelated background check").count - 1, 3)
        XCTAssertLessThanOrEqual(manual.utf8.count, PlaybackTrace.exportBytes)
        journal.clearPlaybackTrace(through: trace.id)
        journal.trace(trace, "late.old_account")
        XCTAssertFalse(journal.sessionText().contains("resolve.begin"))
        XCTAssertFalse(journal.sessionText().contains("old_account"))
    }

    func testActualReportPayloadPreservesTwoMiBAndBoundsOversizedTail() throws {
        let server = ReportServer(client: APIClient(base: URL(string: "https://example.invalid/api")!))
        let boundary = String(repeating: "я\"\n", count: (2 * 1024 * 1024) / 4)
        XCTAssertEqual(boundary.utf8.count, 2 * 1024 * 1024)
        let escaped = try server.request(caption: "log", fileName: "log", text: "start\u{1}\t\nend")
        let safe = try JSONSerialization.jsonObject(with: XCTUnwrap(escaped.httpBody)) as? [String:String]
        XCTAssertEqual(safe?["log"], "start?\t\nend")
        for input in [boundary, "old\n" + boundary] {
            let req = try server.request(caption: "log", fileName: "sonar.log", text: input)
            let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: XCTUnwrap(req.httpBody)) as? [String: String])
            let log = try XCTUnwrap(json["log"])
            if input == boundary { XCTAssertEqual(log, boundary) }
            XCTAssertLessThanOrEqual(log.utf8.count, 2 * 1024 * 1024)
            XCTAssertTrue(log.hasSuffix("я\"\n"))
        }
    }
}
