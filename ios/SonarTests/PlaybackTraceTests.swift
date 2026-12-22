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
