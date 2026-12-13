import XCTest
@testable import Sonar

/// Вектор сгенерирован `server/sonar/subsign.py` (seed 32×0x07): тот же в тестах ПК и Android.
final class SubscriptionSignatureTests: XCTestCase {
    private let key = "6kpsY-KcUgq-9VB7Ey7F-ZVHdq6-vnuSQh7qaRRG0iw"
    private let iat: Int64 = 1_796_000_000_123

    private var signed: SonarDeep.ServerSubscription {
        .init(deep: true, plan: "echo", until: 1_796_000_000_000, via: "own", limits: true, dev: false, iat: iat,
              sig: "MkzCe3U7v4SbIhxIuk-4wPw4Wes3p2xUY_fm5nfbes156JomYn9kXsWv7JFQ20YhhKIr8zUt2xOL4jxQfwDGCQ")
    }

    func testMessageMatchesServer() {
        XCTAssertEqual(String(decoding: SubscriptionSignature.message(userID: "u1", sub: signed), as: UTF8.self),
                       "sonar-sub1|u1|1|echo|1796000000000|own|1|0|1796000000123")
    }

    func testValidSignatureIsKept() {
        XCTAssertTrue(SubscriptionSignature.isValid(userID: "u1", sub: signed, key: key))
        XCTAssertEqual(SonarDeep.verified(signed, userID: "u1", key: key), signed)
    }

    func testEditedOrForeignSignatureLocksDeep() {
        var edited = signed
        edited.until = 59_000_000_000_000
        var noDev = signed
        noDev.dev = true
        var noLimits = signed
        noLimits.limits = false
        for bad in [edited, noDev, noLimits] {
            XCTAssertFalse(SubscriptionSignature.isValid(userID: "u1", sub: bad, key: key))
            let sub = SonarDeep.subscriptionOf(username: nil, server: SonarDeep.verified(bad, userID: "u1", key: key))
            XCTAssertFalse(sub.deep)
            XCTAssertTrue(SonarDeep.locked(sub))
        }
        XCTAssertFalse(SubscriptionSignature.isValid(userID: "u2", sub: signed, key: key))
    }

    func testMissingBlockWithAccountLocksDeep() {
        let sub = SonarDeep.subscriptionOf(username: nil, server: SonarDeep.verified(nil, userID: "u1", key: key))
        XCTAssertTrue(SonarDeep.locked(sub))
        XCTAssertNil(SonarDeep.verified(nil, userID: nil, key: key))
    }

    func testDevComesOnlyFromSignedFlag() {
        let dev = SonarDeep.ServerSubscription(deep: false, plan: nil, until: nil, via: nil, limits: true, dev: true, iat: iat,
                                               sig: "4nUM3RUqhy_vx6j5Cu_aCuRBWmqnI2yiFD0wBDm3D2LWPAqeXKiS2hjKFN5CfURIny2BvcXyxXVrhTqKlDRJBQ")
        XCTAssertEqual(SonarDeep.subscriptionOf(username: nil, server: SonarDeep.verified(dev, userID: "u2", key: key)).tier, .dev)
        // ник «folzy» у вошедшего аккаунта Dev не даёт
        XCTAssertEqual(SonarDeep.subscriptionOf(username: "folzy", server: SonarDeep.verified(nil, userID: "u9", key: key)).tier, .free)
    }
}
