import Foundation
import XCTest
@testable import Sonar

final class InstalledBuildAccessPolicyTests: XCTestCase {
    private func decide(_ json: String, build: Int = 1657, signedIn: Bool = true, now: Int64 = 10_000) throws
        -> InstalledBuildAccessPolicy.Decision {
        let reply = try JSONDecoder().decode(InstalledBuildAccessPolicy.Reply.self, from: Data(json.utf8))
        return InstalledBuildAccessPolicy.decide(reply, build: build, signedIn: signedIn, nowMs: now)
    }

    private func reply(allowed: Bool, reason: String, channel: String = "null", expires: String = "null",
                       platform: String = "ios", tag: String = "ios-build-1657", offline: String = "null") -> String {
        """
        {"platform":"\(platform)","build":1657,"tag":"\(tag)","allowed":\(allowed),
        "reason":"\(reason)","channel":\(channel),"valid_until_ms":\(expires),"offline_until_ms":\(offline)}
        """
    }

    func testPublicIdentityIsExactAndWorksWithoutAccount() throws {
        let publicReply = reply(allowed: true, reason: "public", channel: #""release""#)
        XCTAssertEqual(try decide(publicReply, signedIn: false), .permanentPublic)
        XCTAssertEqual(try decide(publicReply, build: 1658), .invalid)
        XCTAssertEqual(try decide(reply(allowed: true, reason: "public", channel: #""release""#, platform: "android")), .invalid)
        XCTAssertEqual(try decide(reply(allowed: true, reason: "public", channel: #""release""#, tag: "ios-build-1658")), .invalid)
    }

    func testLeaseRequiresSessionAndExpiresAtServerBoundary() throws {
        let privateReply = reply(allowed: true, reason: "entitled", channel: #""beta""#, expires: "10001")
        XCTAssertEqual(try decide(privateReply), .lease(milliseconds: 1))
        XCTAssertEqual(try decide(privateReply, now: 10001), .invalid)
        XCTAssertEqual(try decide(privateReply, signedIn: false), .invalid)
    }

    func testLongLeaseGetsCappedAndIndefinitePrivateIsNeverAllowed() throws {
        XCTAssertEqual(try decide(reply(allowed: true, reason: "entitled", channel: #""dev""#, expires: "800000")),
                       .lease(milliseconds: 300_000))
        XCTAssertEqual(try decide(reply(allowed: true, reason: "entitled", channel: #""dev""#)), .invalid)
    }

    func testOfflineWindowIsSeparateBoundedAndNeverAllowedForGuest() throws {
        let reply = reply(allowed: true, reason: "entitled", channel: #""beta""#, expires: "800000", offline: "9000000")
        XCTAssertEqual(try decide(reply), .lease(milliseconds: 300_000, offlineMilliseconds: 3_600_000))
        XCTAssertEqual(try decide(reply, signedIn: false), .invalid)
        let short = self.reply(allowed: true, reason: "entitled", channel: #""beta""#, expires: "10003", offline: "10004")
        XCTAssertEqual(try decide(short), .lease(milliseconds: 3, offlineMilliseconds: 4))
        let malformed = self.reply(allowed: true, reason: "entitled", channel: #""beta""#, expires: "10003", offline: "10002")
        XCTAssertEqual(try decide(malformed), .invalid)
    }

    func testDeniedResponsesNeverBecomePublic() throws {
        XCTAssertEqual(try decide(reply(allowed: false, reason: "access_denied")), .denied)
        XCTAssertEqual(try decide(reply(allowed: false, reason: "access_denied", channel: #""release""#)), .invalid)
    }
}
