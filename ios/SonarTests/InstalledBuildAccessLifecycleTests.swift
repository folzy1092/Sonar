import Foundation
import XCTest
@testable import Sonar

final class InstalledBuildAccessLifecycleTests: XCTestCase {
    @MainActor
    func testExpiryStopsOpenPlaybackWithoutAnyView() async throws {
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let scope = InstalledBuildAccess.Session(accountID: "test-account", token: "fixture")
        var stopped = 0
        let gate = InstalledBuildAccess(enforced: true, build: 1657, defaults: defaults, session: { scope },
                                        offline: { true }, stopPlayback: { stopped += 1 })
        gate.applyVerified(.lease(milliseconds: 150), session: scope, nowMs: AppOpen.nowMs())
        XCTAssertTrue(gate.permitsUse)
        let until = ContinuousClock.now.advanced(by: .seconds(2))
        while stopped == 0 && ContinuousClock.now < until { try await Task.sleep(for: .milliseconds(20)) }
        XCTAssertEqual(stopped, 1)
        XCTAssertFalse(gate.permitsUse)
    }

    @MainActor
    func testOfflineFallbackNeverOverridesExplicitDenialOrAccountSwitch() throws {
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        var scope = InstalledBuildAccess.Session(accountID: "test-account", token: "fixture")
        let gate = InstalledBuildAccess(enforced: true, build: 1657, defaults: defaults, session: { scope },
                                        offline: { true }, stopPlayback: {})
        func grant() {
            gate.applyVerified(.lease(milliseconds: 3_000, offlineMilliseconds: 10_000),
                               session: scope, nowMs: AppOpen.nowMs())
            gate.applyTransportUnavailable(in: scope)
            XCTAssertTrue(gate.permitsUse)
        }
        grant()
        gate.applyVerified(.denied, session: scope, nowMs: AppOpen.nowMs())
        gate.applyTransportUnavailable(in: scope)
        XCTAssertFalse(gate.permitsUse)
        grant()
        let old = scope
        scope.epoch += 1
        gate.refresh()
        gate.applyTransportUnavailable(in: old)
        XCTAssertFalse(gate.permitsUse)
    }

    @MainActor
    func testOfflineAccountSwitchDropsExistingPrivateLeaseAndDisabledLeavesPlaybackAlone() throws {
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        var scope = InstalledBuildAccess.Session(accountID: "test-account", token: "fixture")
        var stopped = 0
        let gate = InstalledBuildAccess(enforced: true, build: 1657, defaults: defaults, session: { scope },
                                        offline: { true }, stopPlayback: { stopped += 1 })
        gate.applyVerified(.lease(milliseconds: 5_000), session: scope, nowMs: AppOpen.nowMs())
        XCTAssertTrue(gate.permitsUse)
        scope = .init(accountID: "other-account", token: "fixture-two")
        gate.refresh()
        XCTAssertFalse(gate.permitsUse)
        XCTAssertEqual(stopped, 1)
        let disabled = InstalledBuildAccess(enforced: false, build: 1657, defaults: defaults, session: { scope },
                                            offline: { true }, stopPlayback: { stopped += 1 })
        disabled.refresh()
        XCTAssertTrue(disabled.permitsUse)
        XCTAssertEqual(stopped, 1)
    }
}
