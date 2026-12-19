import Foundation
import XCTest
@testable import SonarProbe

// No DNS or socket: intercept every URL in the ephemeral test session.
private final class FixtureProtocol: URLProtocol {
    static var scenario: (Int, Int, Int?) = (200, 1024, nil)
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let (s,n,error) = Self.scenario
        let headers = ["CF-Ray":"abcdef123-XYZ","X-Request-ID":"private: TOKEN", "Set-Cookie":"secret-cookie","Retry-After":"60"]
        let h = HTTPURLResponse(url: request.url!,statusCode: s,httpVersion: "HTTP/1.1",headerFields: headers)!
        client?.urlProtocol(self, didReceive: h, cacheStoragePolicy: .notAllowed)
        if n > 0 { client?.urlProtocol(self, didLoad: Data(repeating: 65,count: n)) }
        if let error {
            let e = NSError(domain: NSURLErrorDomain, code: error, userInfo: [NSLocalizedDescriptionKey:"private detail"])
            client?.urlProtocol(self,didFailWithError: e)
        } else { client?.urlProtocolDidFinishLoading(self) }
    }
    override func stopLoading() {}
}

final class ProbeHTTPTests: XCTestCase {
    @MainActor private func probe(_ status: Int = 200, bytes: Int = 1024, error: Int? = nil, target: ProbeTarget = .payload(1)) async -> ProbeAttempt {
        FixtureProtocol.scenario = (status,bytes,error)
        let t = ProbeTransport(configuration: {
            let c = URLSessionConfiguration.ephemeral; c.protocolClasses = [FixtureProtocol.self]; return c
        })
        defer { t.close() }
        return await withCheckedContinuation { wait in t.perform(.init(target: target)) { wait.resume(returning: $0) } }
    }
    @MainActor func testDelegateCountsBodyAndFiltersHeaders() async throws {
        let a = await probe()
        XCTAssertEqual(a.outcome,"ok"); XCTAssertEqual(a.receivedBytes,1024); XCTAssertEqual(a.acceptedBytes,1024)
        XCTAssertNotNil(a.headersMs); XCTAssertNotNil(a.firstByteMs); XCTAssertNotNil(a.lastProgressMs)
        XCTAssertEqual(a.cfRay,"abcdef123-XYZ"); XCTAssertNil(a.requestID)
        let s = String(decoding: try JSONEncoder().encode(a),as: UTF8.self)
        XCTAssertFalse(s.contains("TOKEN")); XCTAssertFalse(s.contains("secret-cookie"))
        let short = await probe(bytes: 3); XCTAssertEqual(short.outcome,"sizeMismatch")
    }
    @MainActor func testDNSAndTLSAndTimeoutAreCodesNotDescriptions() async throws {
        for code in [NSURLErrorDNSLookupFailed, NSURLErrorSecureConnectionFailed, NSURLErrorTimedOut] {
            let a = await probe(bytes: 0,error: code)
            XCTAssertTrue(a.errors.contains { $0.code == code })
            XCTAssertEqual(a.outcome, code == NSURLErrorTimedOut ? "timeout" : "transportError")
            XCTAssertFalse(String(decoding: try JSONEncoder().encode(a),as: UTF8.self).contains("private detail"))
        }
    }
    @MainActor func testFailureAfterPartialBodyIsEvidenceNotSuccess() async {
        let a = await probe(bytes: 500, error: NSURLErrorNetworkConnectionLost)
        XCTAssertEqual(a.outcome,"transportError"); XCTAssertEqual(a.receivedBytes,500)
        XCTAssertNotNil(a.lastProgressMs)
    }
    @MainActor func testLocalIPNeverExported() {
        for s in ["127.0.0.1","10.1.1.2","172.16.0.1","192.168.10.1","169.254.1.2","100.65.0.2","fe80::2","::1","fc00::1","8.8.8.8/token"] {
            XCTAssertNil(ProbeTransport.publicFamily(s))
        }
        XCTAssertEqual(ProbeTransport.publicFamily("217.60.245.201"),"IPv4")
    }
}
