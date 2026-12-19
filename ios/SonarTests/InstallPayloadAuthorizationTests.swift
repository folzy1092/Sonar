import Foundation
import XCTest
@testable import Sonar

final class InstallPayloadAuthorizationTests: XCTestCase {
    private actor Gate {
        private var granted = false
        func grant() { granted = true }
        func revoke() { granted = false }
        func check() -> Bool { granted }
    }

    func testEveryRangeRequestNeedsFreshAuthorization() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let bytes = Data("offline fixture".utf8)
        try bytes.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let server = InstallServer(item: .init(ipaURL: file, bundleId: "com.example.fixture",
                                               bundleVersion: "11", title: "Test"))
        let gate = Gate()
        server.authorizePayload = { await gate.check() }
        defer { server.stop() }
        let port = try await server.start()
        let url = InstallLinks.payloadURL(port: port)
        let urlSession = URLSession(configuration: .ephemeral)
        defer { urlSession.finishTasksAndInvalidate() }

        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 5)
        request.setValue("bytes=0-4", forHTTPHeaderField: "Range")
        let (denied, denyResponse) = try await urlSession.data(for: request)
        XCTAssertEqual((denyResponse as? HTTPURLResponse)?.statusCode, 403)
        XCTAssertTrue(denied.isEmpty)

        await gate.grant()
        let (allowed, allowResponse) = try await urlSession.data(for: request)
        XCTAssertEqual((allowResponse as? HTTPURLResponse)?.statusCode, 206)
        XCTAssertEqual(allowed, Data(bytes.prefix(5)))

        await gate.revoke()
        request.setValue("bytes=5-9", forHTTPHeaderField: "Range")
        let (revoked, revokeResponse) = try await urlSession.data(for: request)
        XCTAssertEqual((revokeResponse as? HTTPURLResponse)?.statusCode, 403)
        XCTAssertTrue(revoked.isEmpty)
    }
}
