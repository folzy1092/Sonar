import Foundation
import XCTest
@testable import Sonar

final class UpdateIdentityPolicyTests: XCTestCase {
    let old = "OLDPX12345"
    let team = "NEWTEAM123"
    let id = "app.example.player"
    let now = Date(timeIntervalSince1970: 1_000)
    var expiry: Date { Date(timeIntervalSince1970: 2_000) }

    func makeProfile(_ pattern: String, prefix: String? = nil, prefixes: [String]? = nil,
                     mutate: (inout [String: Any]) -> Void = { _ in }) throws -> ProvisioningProfile? {
        var plist: [String: Any] = [
            "ApplicationIdentifierPrefix": prefixes ?? [old], "TeamIdentifier": [team], "ExpirationDate": expiry,
            "Entitlements": ["application-identifier": (prefix ?? old) + "." + pattern,
                             "com.apple.developer.team-identifier": team],
        ]
        mutate(&plist)
        let xml = try PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0)
        return ProvisioningProfile.parse(xml)
    }

    func decide(_ profile: ProvisioningProfile?, _ bundle: String?, _ signed: String?) -> UpdateIdentityPlan {
        UpdateIdentityPolicy.plan(installed: InstalledUpdateIdentity(bundleID: bundle, signedApplicationID: signed),
                                  profile: profile, now: now)
    }

    func testLegacyPrefixIndependentOfTeamAndSelectedByEntitlement() throws {
        let p = try XCTUnwrap(makeProfile(id, prefixes: [team, old]))
        XCTAssertEqual(p.appIDPrefix, old)
        XCTAssertEqual(p.teamId, team)
        XCTAssertEqual(p.bundleIdPattern, id)
        XCTAssertEqual(try decide(p, id, old + "." + id).requireInPlace(), old + "." + id)
        XCTAssertEqual(decide(p, id, team + "." + id).block, .otherSignedID)
    }

    func testExplicitShowsOtherTargetEvenWhenInstalledSignatureIsUnknown() throws {
        let p = try XCTUnwrap(makeProfile("app.other-target"))
        let d = decide(p, id, nil)
        XCTAssertEqual(d.targetBundleID, "app.other-target")
        XCTAssertEqual(d.targetApplicationID, old + ".app.other-target")
        XCTAssertEqual(d.block, .otherBundle)
        XCTAssertThrowsError(try d.requireInPlace())
    }

    func testWildcardRetainsInstalledIDOnlyWithinSegmentBoundary() throws {
        for pattern in ["*", "app.*", "app.example.*"] {
            let p = try XCTUnwrap(makeProfile(pattern))
            let d = decide(p, id, old + "." + id)
            XCTAssertNil(d.block)
            XCTAssertEqual(d.targetBundleID, id)
            XCTAssertEqual(d.targetApplicationID, old + "." + id)
        }
        let p = try XCTUnwrap(makeProfile("app.example.*"))
        for candidate in ["app.example", "app.examples.player", "org.example.player"] {
            let d = decide(p, candidate, old + "." + candidate)
            XCTAssertNil(d.targetBundleID)
            XCTAssertEqual(d.block, .wildcardMismatch)
        }
    }

    func testUnknownAndInvalidInstalledIDNeverInventWildcardTarget() throws {
        let p = try XCTUnwrap(makeProfile("*"))
        for candidate in [nil, "", ".", ".app", "a..b", "app.", "app.*", "app/name", "app.я", "a\0b"] as [String?] {
            let d = decide(p, candidate, old + "." + id)
            XCTAssertNil(d.targetBundleID)
            XCTAssertEqual(d.block, .noBundleID)
            XCTAssertThrowsError(try d.requireInPlace())
        }
        let explicit = try XCTUnwrap(makeProfile(id))
        XCTAssertEqual(decide(explicit, nil, nil).targetBundleID, id)
        XCTAssertEqual(decide(explicit, nil, nil).block, .noBundleID)
    }

    func testMissingMismatchedAndWildcardSignedIdentitiesDoNotAuthorizeInstall() throws {
        let p = try XCTUnwrap(makeProfile("*"))
        for signed in [nil, "", team + "." + id, old + ".*", old + ".other.app", old + "." + id.uppercased()] as [String?] {
            let d = decide(p, id, signed)
            XCTAssertNotNil(d.block)
            XCTAssertThrowsError(try d.requireInPlace())
        }
        XCTAssertEqual(decide(p, id, nil).block, .unverifiedInstalled)
        XCTAssertEqual(decide(nil, id, old + "." + id).block, .unreadableProfile)
    }

    func testMalformedOrContradictoryProfileIsNotTrusted() throws {
        for pattern in ["", "app.*.x", "app.p*", "app..*", ".app", "app.", "app..foo",
                        "app/name", "a_1", "app.пример", "app. foo", "app.*.*"] {
            XCTAssertNil(try makeProfile(pattern), pattern)
        }
        XCTAssertNil(try makeProfile(id, prefix: team))
        XCTAssertNil(try makeProfile(id, prefixes: []))
        XCTAssertNil(try makeProfile(id, prefixes: [old, "BAD"]))
        XCTAssertNil(try makeProfile(id) { $0.removeValue(forKey: "ApplicationIdentifierPrefix") })
        XCTAssertNil(try makeProfile(id) { $0["TeamIdentifier"] = [self.team, self.old] })
        XCTAssertNil(try makeProfile(id) {
            $0["Entitlements"] = ["application-identifier": self.old + "." + self.id, "com.apple.developer.team-identifier": self.old]
        })
        XCTAssertNotNil(try makeProfile("App.example-2") {
            $0["Entitlements"] = ["application-identifier": self.old + ".App.example-2"]
        })
    }

    func testMissingOrExpiredValidityBlocksEvenWithEqualSignedIdentities() throws {
        let expired = try XCTUnwrap(makeProfile(id) { $0["ExpirationDate"] = self.now })
        let missing = try XCTUnwrap(makeProfile(id) { $0.removeValue(forKey: "ExpirationDate") })
        XCTAssertEqual(decide(expired, id, old + "." + id).block, .expiredProfile)
        XCTAssertEqual(decide(missing, id, old + "." + id).block, .unknownExpiration)
    }

    func testResultMustHaveIndependentlyVerifiedAndEqualApplicationID() throws {
        let target = old + "." + id
        XCTAssertThrowsError(try UpdateIdentityPolicy.requireVerifiedResult(expected: target, verifiedApplicationID: nil)) {
            XCTAssertEqual($0 as? UpdateIdentityBlock, .unverifiedResult)
        }
        for other in [id, team + "." + id, old + ".*"] {
            XCTAssertThrowsError(try UpdateIdentityPolicy.requireVerifiedResult(expected: target, verifiedApplicationID: other)) {
                XCTAssertEqual($0 as? UpdateIdentityBlock, .differentResult)
            }
        }
        XCTAssertNoThrow(try UpdateIdentityPolicy.requireVerifiedResult(expected: target, verifiedApplicationID: target))
    }
}
