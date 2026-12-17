import CryptoKit
import XCTest
@testable import Sonar

final class SignedUpdateTests: XCTestCase {
    private struct VectorFile: Decodable {
        struct Vector: Decodable {
            let name: String
            let manifest: [String: String]
            let expected_platform: String
            let expected_channel: String
            let expected_audience: String
            let valid: Bool
        }

        let origin: String
        let now_ms: Int
        let keys: [String: [String: String]]
        let assets: [String: String]
        let cases: [Vector]
    }

    func testSharedManifestVectors() throws {
        let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../updates/signing-vectors.json")
        let vectors = try JSONDecoder().decode(VectorFile.self, from: Data(contentsOf: path))
        let verifier = try SignedUpdateVerifier(
            artifactKeys: Array(try XCTUnwrap(vectors.keys["artifact"]).values),
            decisionKeys: Array(try XCTUnwrap(vectors.keys["decision"]).values),
            downloadOrigin: vectors.origin
        )
        for vector in vectors.cases {
            let json = try JSONEncoder().encode(vector.manifest)
            func verify() throws -> SignedUpdateVerifier.Claims {
                try verifier.verifyClaims(json, expectedPlatform: vector.expected_platform,
                                          expectedChannel: vector.expected_channel, expectedAudience: vector.expected_audience,
                                          nowMS: vectors.now_ms)
            }
            if vector.valid {
                let claims = try verify()
                let encoded = try XCTUnwrap(vectors.assets[vector.expected_platform])
                let bytes = try XCTUnwrap(SignedUpdateVerifier.decodeBase64URL(encoded))
                XCTAssertEqual(claims.size, bytes.count, vector.name)
                XCTAssertEqual(claims.sha256, Self.sha256(bytes), vector.name)
            } else {
                XCTAssertThrowsError(try verify(), vector.name)
            }
        }
    }

    func testAudienceMatchesServerAndSeparatesInstalledBuilds() {
        let audience = SignedUpdateVerifier.audience(accountID: "user-1", channel: "beta", installedBuild: 1460)
        XCTAssertEqual(audience, "8507d51eaa976427a1fd062eaee57a8ffb6cae23909889eca50bbf2fd4231dce")
        XCTAssertNotEqual(audience, SignedUpdateVerifier.audience(accountID: "user-1", channel: "beta", installedBuild: 1461))
        XCTAssertNotEqual(
            SignedUpdateVerifier.audience(accountID: "guest", channel: "release", installedBuild: 1460),
            SignedUpdateVerifier.audience(accountID: nil, channel: "release", installedBuild: 1460)
        )
    }

    func testFileIntegrityIncludesSizeAndHash() throws {
        let bytes = Data("test IPA".utf8)
        let fixture = try Fixture(file: bytes)
        let update = try fixture.update()
        XCTAssertEqual(update.releaseNotes, "Пример изменений")
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        try bytes.write(to: url)
        XCTAssertNoThrow(try update.verifyIPA(at: url))
        try Data("Test IPA".utf8).write(to: url)
        XCTAssertThrowsError(try update.verifyIPA(at: url))
        try (bytes + Data([0])).write(to: url)
        XCTAssertThrowsError(try update.verifyIPA(at: url))
        try bytes.dropLast().write(to: url)
        XCTAssertThrowsError(try update.verifyIPA(at: url))
    }

    @MainActor
    func testReplaySurvivesReopeningAndAllowsNewRollbackDecision() async throws {
        let name = "SignedUpdateTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let fixture = try Fixture()
        let initial = SignedUpdateReplayStore(defaults: defaults)
        let current = try fixture.update()
        try initial.accept(current, accountID: "user-1", channel: "beta", installedBuild: 1460, nowMS: Fixture.now)

        let reopened = SignedUpdateReplayStore(defaults: try XCTUnwrap(UserDefaults(suiteName: name)))
        let refreshed = try fixture.update(link: "?u=test&e=1800000010000&s=test")
        try reopened.accept(refreshed, accountID: "user-1", channel: "beta", installedBuild: 1460, nowMS: Fixture.now)
        let conflict = try fixture.update(mandatory: true)
        XCTAssertThrowsError(try reopened.accept(conflict, accountID: "user-1", channel: "beta", installedBuild: 1460,
                                                  nowMS: Fixture.now)) {
            XCTAssertEqual($0 as? SignedUpdateError, .replay)
        }

        let rollback = try fixture.update(build: 1459, revision: 8, pinned: true)
        XCTAssertTrue(rollback.pinned)
        try reopened.accept(rollback, accountID: "user-1", channel: "beta", installedBuild: 1460, nowMS: Fixture.now)
        XCTAssertThrowsError(try reopened.accept(current, accountID: "user-1", channel: "beta", installedBuild: 1460,
                                                  nowMS: Fixture.now)) {
            XCTAssertEqual($0 as? SignedUpdateError, .replay)
        }
        XCTAssertThrowsError(try reopened.accept(rollback, accountID: "user-1", channel: "beta", installedBuild: 1461,
                                                  nowMS: Fixture.now))
        XCTAssertThrowsError(try reopened.accept(rollback, accountID: nil, channel: "beta", installedBuild: 1460,
                                                  nowMS: Fixture.now))
        XCTAssertThrowsError(try reopened.accept(rollback, accountID: "user-1", channel: "release", installedBuild: 1460,
                                                  nowMS: Fixture.now))
        XCTAssertThrowsError(try reopened.accept(rollback, accountID: "user-1", channel: "beta", installedBuild: 1460,
                                                  nowMS: rollback.expiresAt)) {
            XCTAssertEqual($0 as? SignedUpdateError, .expired)
        }
    }

    func testFreshDecisionForSameFileRenewsExpiredOne() throws {
        let fixture = try Fixture()
        let downloaded = try fixture.update()
        let fresh = try fixture.update(revision: 8, link: "?u=test&e=1800000010000&s=test")
        XCTAssertNotEqual(downloaded, fresh)
        XCTAssertTrue(SignedDecisionRules.sameArtifact(downloaded, fresh))
        XCTAssertEqual(SignedDecisionRules.renewed(downloaded, fresh: fresh), fresh)
        XCTAssertEqual(SignedDecisionRules.renewed(downloaded, fresh: downloaded), downloaded)
    }

    func testFreshDecisionForAnotherFileIsReplaced() throws {
        let fixture = try Fixture()
        let downloaded = try fixture.update()
        // другой артефакт
        let otherBuild = try fixture.update(build: 1462)
        XCTAssertFalse(SignedDecisionRules.sameArtifact(downloaded, otherBuild))
        XCTAssertNil(SignedDecisionRules.renewed(downloaded, fresh: otherBuild))
        // тот же артефакт, другой хеш (размер тот же)
        let otherHash = try Fixture(file: Data("test IPB".utf8)).update()
        XCTAssertEqual(otherHash.size, downloaded.size)
        XCTAssertNotEqual(otherHash.sha256, downloaded.sha256)
        XCTAssertNil(SignedDecisionRules.renewed(downloaded, fresh: otherHash))
        // тот же артефакт, другой размер
        let otherSize = try Fixture(file: Data("test IPA 2".utf8)).update()
        XCTAssertNotEqual(otherSize.size, downloaded.size)
        XCTAssertNil(SignedDecisionRules.renewed(downloaded, fresh: otherSize))
        // свежего решения нет (204)
        XCTAssertNil(SignedDecisionRules.renewed(downloaded, fresh: nil))
    }

    func testDecisionExpiresExactlyAtItsDeadline() throws {
        let decision = try Fixture().update()
        XCTAssertFalse(SignedDecisionRules.isExpired(decision, nowMS: decision.expiresAt - 1))
        XCTAssertTrue(SignedDecisionRules.isExpired(decision, nowMS: decision.expiresAt))
        XCTAssertTrue(SignedDecisionRules.isExpired(decision, nowMS: decision.expiresAt + 1))
    }

    private static func base64URL(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    private static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private struct Fixture {
        static let now = 1_800_000_000_000
        let file: Data
        let artifactKey: Curve25519.Signing.PrivateKey
        let decisionKey: Curve25519.Signing.PrivateKey
        let verifier: SignedUpdateVerifier

        init(file: Data = Data("test IPA".utf8)) throws {
            self.file = file
            artifactKey = Curve25519.Signing.PrivateKey()
            decisionKey = Curve25519.Signing.PrivateKey()
            verifier = try SignedUpdateVerifier(
                artifactKeys: [SignedUpdateTests.base64URL(artifactKey.publicKey.rawRepresentation)],
                decisionKeys: [SignedUpdateTests.base64URL(decisionKey.publicKey.rawRepresentation)]
            )
        }

        func update(build: Int = 1461, revision: Int = 7, pinned: Bool = false,
                    mandatory: Bool = false, link: String = "") throws -> VerifiedSignedUpdate {
            let tag = "ios-build-\(build)"
            let hash = SignedUpdateTests.sha256(file)
            let artifact = try sign(
                ["platform": "ios", "id": tag, "published_at": Self.now - 1000, "sha256": hash, "size": file.count],
                type: "sonar-artifact+jws", key: artifactKey
            )
            let decision = try sign(
                ["platform": "ios", "artifact_id": tag, "sha256": hash, "channel": "beta",
                 "audience": SignedUpdateVerifier.audience(accountID: "user-1", channel: "beta", installedBuild: 1460),
                 "mode": pinned ? "pinned" : "normal", "mandatory": mandatory,
                 "revision": revision, "expires_at": Self.now + 60000,
                 "url": "https://try-sonar.ru/downloads/release/\(tag)/Sonar.ipa\(link)"],
                type: "sonar-decision+jws", key: decisionKey
            )
            let envelope = try JSONEncoder().encode(["artifact": artifact, "decision": decision, "notes": "Пример изменений"])
            return try verifier.verify(envelope, accountID: "user-1", channel: "beta", installedBuild: 1460, nowMS: Self.now)
        }

        private func sign(_ payload: [String: Any], type: String, key: Curve25519.Signing.PrivateKey) throws -> String {
            let kid = SignedUpdateTests.base64URL(Data(SHA256.hash(data: key.publicKey.rawRepresentation)))
            let header = try JSONEncoder().encode(["alg": "EdDSA", "typ": type, "kid": kid])
            let body = try JSONSerialization.data(withJSONObject: payload)
            let message = "\(SignedUpdateTests.base64URL(header)).\(SignedUpdateTests.base64URL(body))"
            let signature = try key.signature(for: Data(message.utf8))
            return "\(message).\(SignedUpdateTests.base64URL(signature))"
        }
    }
}
