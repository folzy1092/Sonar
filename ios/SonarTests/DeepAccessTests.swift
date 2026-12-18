import XCTest
@testable import Sonar

/// Режим «Тестировать как бесплатный пользователь» и основание доступа (`SonarDeepAccess`, `DeepAccess`).
/// Те же случаи, что ПК `lib/access.test.ts` и Android `DeepAccessTest`. Dev-вектор — `SubscriptionSignatureTests`.
@MainActor
final class DeepAccessTests: XCTestCase {
    private let key = "6kpsY-KcUgq-9VB7Ey7F-ZVHdq6-vnuSQh7qaRRG0iw"
    private let devSub = SonarDeep.ServerSubscription(
        deep: false, plan: nil, until: nil, via: nil, limits: true, dev: true, iat: 1_796_000_000_123,
        sig: "4nUM3RUqhy_vx6j5Cu_aCuRBWmqnI2yiFD0wBDm3D2LWPAqeXKiS2hjKFN5CfURIny2BvcXyxXVrhTqKlDRJBQ")

    private func sub(_ tier: SonarDeep.Tier, enforced: Bool, seat: Bool = false) -> SonarDeep.Subscription {
        let deep = tier != .free
        return SonarDeep.Subscription(tier: tier, deep: deep, unlimited: deep, until: nil, plan: deep ? "echo" : nil,
                                      seat: seat, enforced: enforced)
    }

    func testBasisForEveryRole() {
        for enforced in [false, true] {
            XCTAssertEqual(SonarDeep.accessBasis(sub(.free, enforced: enforced), signedIn: false, testFree: false), .guest)
            XCTAssertEqual(SonarDeep.accessBasis(sub(.free, enforced: enforced), signedIn: true, testFree: false),
                           enforced ? .free : .paymentsOff)
            XCTAssertEqual(SonarDeep.accessBasis(sub(.deep, enforced: enforced), signedIn: true, testFree: false), .paid)
            XCTAssertEqual(SonarDeep.accessBasis(sub(.deep, enforced: enforced, seat: true), signedIn: true, testFree: false), .seat)
            XCTAssertEqual(SonarDeep.accessBasis(sub(.dev, enforced: enforced), signedIn: true, testFree: false), .dev)
            XCTAssertEqual(SonarDeep.accessBasis(sub(.dev, enforced: enforced), signedIn: true, testFree: true), .testFree)
            // не Dev — флаг режима ничего не меняет
            XCTAssertEqual(SonarDeep.accessBasis(sub(.deep, enforced: enforced), signedIn: true, testFree: true), .paid)
        }
    }

    func testFreeTestLocksEvenWithPaymentsOff() {
        let real = sub(.dev, enforced: false)
        let eff = SonarDeep.effective(real, signedIn: true, testFree: true)
        XCTAssertEqual(eff.tier, .free)
        XCTAssertTrue(eff.enforced)
        XCTAssertTrue(SonarDeep.locked(eff))
        let quotas = SonarDeep.quotasOn(eff, testing: true)
        XCTAssertFalse(SonarDeep.canCreatePlaylist(count: 5, eff, quotas: quotas))
        XCTAssertTrue(SonarDeep.canCreatePlaylist(count: 4, eff, quotas: quotas))
        XCTAssertEqual(SonarDeep.importCap(2500, eff, quotas: quotas), 2000)
        XCTAssertEqual(SonarDeep.gatedReverb(40, eff), 0)
        // выключен — настоящие права
        XCTAssertEqual(SonarDeep.effective(real, signedIn: true, testFree: false), real)
        XCTAssertFalse(SonarDeep.locked(real))
    }

    /// Пределы плейлистов / переноса для настоящих Free ждут решения владельца: при limits=true не режут, замок Deep — есть.
    func testRealFreeQuotasWaitForOwner() {
        XCTAssertFalse(SonarDeep.freeQuotasLive)
        let free = sub(.free, enforced: true)
        let quotas = SonarDeep.quotasOn(free, testing: false)
        XCTAssertFalse(quotas)
        XCTAssertTrue(SonarDeep.canCreatePlaylist(count: 6, free, quotas: quotas))
        XCTAssertEqual(SonarDeep.importCap(2500, free, quotas: quotas), 2500)
        XCTAssertTrue(SonarDeep.locked(free))
        XCTAssertTrue(SonarDeep.quotasOn(free, testing: false, live: true))
        XCTAssertFalse(SonarDeep.quotasOn(sub(.deep, enforced: true), testing: false, live: true))
    }

    func testOnlyDevCanEnable() {
        XCTAssertTrue(SonarDeep.canTestFree(sub(.dev, enforced: true), signedIn: true))
        XCTAssertFalse(SonarDeep.canTestFree(sub(.dev, enforced: true), signedIn: false))
        XCTAssertFalse(SonarDeep.canTestFree(sub(.deep, enforced: true), signedIn: true))
        XCTAssertFalse(SonarDeep.canTestFree(sub(.free, enforced: false), signedIn: true))
    }

    func testPaymentsOpen() {
        XCTAssertTrue(SonarDeep.paymentsOpen(sub(.free, enforced: false), signedIn: false))
        XCTAssertFalse(SonarDeep.paymentsOpen(sub(.free, enforced: false), signedIn: true))
        XCTAssertTrue(SonarDeep.paymentsOpen(sub(.free, enforced: true), signedIn: true))
    }

    func testStoreEnablesOnlyVerifiedDevAndResets() {
        let access = DeepAccess()
        access.signingKey = key
        var dev = AccountUser(id: "u2", login: "f", username: "f", displayName: "F")
        dev.subscription = devSub
        var forged = dev
        forged.subscription?.sig = "AAAA"
        XCTAssertFalse(access.enable(for: forged))
        XCTAssertFalse(access.enable(for: nil))
        XCTAssertTrue(access.enable(for: dev))
        XCTAssertTrue(access.activeFor("u2"))
        XCTAssertFalse(access.activeFor("u3"))
        access.sync(dev)
        XCTAssertTrue(access.activeFor("u2"))
        // другой аккаунт, выход, `/me` без dev — сброс
        access.sync(AccountUser(id: "u3", login: "x", username: "x", displayName: "X"))
        XCTAssertFalse(access.activeFor("u2"))
        XCTAssertTrue(access.enable(for: dev))
        access.sync(nil)
        XCTAssertNil(access.testOwnerID)
        XCTAssertTrue(access.enable(for: dev))
        access.sync(forged)
        XCTAssertNil(access.testOwnerID)
        XCTAssertTrue(access.enable(for: dev))
        access.disable()
        XCTAssertNil(access.testOwnerID)
    }
}
