import XCTest
@testable import Sonar

/// Карточка «Синхронизация» в Общих настройках: «готово» — только когда свои правки ушли к нужной цели.
final class SyncCardStateTests: XCTestCase {
    private let when = Date(timeIntervalSince1970: 1_795_000_000)
    private let lan = SyncTarget.lan(pcID: "pc-1")

    private func state(signedIn: Bool = true, syncing: Bool = false, lastSyncAt: Date? = nil, lastError: String? = nil,
                       pending: Int = 0, target: SyncTarget = .server, lastTarget: SyncTarget? = nil,
                       storageBroken: Bool = false) -> SyncCardState {
        SyncCardState.of(signedIn: signedIn, syncing: syncing, lastSyncAt: lastSyncAt, lastError: lastError,
                         pending: pending, target: target, lastTarget: lastTarget ?? target, storageBroken: storageBroken)
    }

    func testFollowsLoginAndProgress() {
        XCTAssertEqual(state(signedIn: false, syncing: true, lastSyncAt: when, lastError: "x", pending: 3, storageBroken: true), .signedOut)
        XCTAssertEqual(state(syncing: true, lastSyncAt: when, pending: 2, storageBroken: true), .syncing)
        XCTAssertEqual(state(lastSyncAt: when, lastError: "Нет связи"), .failed("Нет связи"))
        XCTAssertEqual(state(), .never)
        XCTAssertEqual(state(lastSyncAt: when, lastError: ""), .done(when))
    }

    func testUnsentChangesAreNotDone() {
        XCTAssertEqual(state(lastSyncAt: when, pending: 2), .pending(2))
        XCTAssertEqual(state(lastSyncAt: nil, pending: 1), .pending(1))
        XCTAssertEqual(state(lastSyncAt: when, pending: 1, target: lan), .pending(1))
    }

    func testErrorBeatsPendingAndSyncingBeatsError() {
        XCTAssertEqual(state(lastSyncAt: when, lastError: "Нет связи", pending: 4), .failed("Нет связи"))
        XCTAssertEqual(state(syncing: true, lastError: "Нет связи", pending: 4), .syncing)
    }

    func testBrokenStorageHasItsOwnState() {
        XCTAssertEqual(state(lastSyncAt: when, storageBroken: true), .storageBroken)
        XCTAssertEqual(state(lastSyncAt: when, pending: 2, storageBroken: true), .storageBroken)
        XCTAssertEqual(state(lastSyncAt: when, lastError: "Нет связи", storageBroken: true), .failed("Нет связи"))
    }

    func testLanTargetIsNotShownAsServer() {
        XCTAssertEqual(state(lastSyncAt: when, target: lan), .doneLan(when))
        XCTAssertEqual(state(target: lan), .never)
    }

    func testChangedTargetIsNotDone() {
        XCTAssertEqual(state(lastSyncAt: when, target: .server, lastTarget: lan), .never)
        XCTAssertEqual(state(lastSyncAt: when, target: lan, lastTarget: .server), .never)
        XCTAssertEqual(state(lastSyncAt: when, target: lan, lastTarget: .lan(pcID: "pc-2")), .never)
        XCTAssertEqual(state(lastSyncAt: when, pending: 2, target: .server, lastTarget: lan), .pending(2))
    }

    func testLanWorksWithoutSignIn() {
        XCTAssertEqual(state(signedIn: false, lastSyncAt: when, target: lan), .doneLan(when))
        XCTAssertEqual(state(signedIn: false, target: lan), .never)
        XCTAssertEqual(state(signedIn: false, lastSyncAt: when, pending: 2, target: lan), .pending(2))
        XCTAssertEqual(state(signedIn: false, lastSyncAt: when, lastError: "Нет связи", target: lan), .failed("Нет связи"))
        XCTAssertEqual(state(signedIn: false, syncing: true, target: lan), .syncing)
        XCTAssertEqual(state(signedIn: false, lastSyncAt: when, target: lan, storageBroken: true), .storageBroken)
        XCTAssertEqual(state(signedIn: false, lastSyncAt: when, target: .server), .signedOut)
    }

    func testNoTargetWhenSignedInButNobodyToSyncWith() {
        XCTAssertEqual(state(lastSyncAt: when, target: .none), .noTarget)
        XCTAssertEqual(state(lastSyncAt: when, pending: 3, target: .none), .noTarget)
        XCTAssertEqual(state(signedIn: false, target: .none), .signedOut)
    }

    func testSyncNowOnlyWhenThereIsSomeoneToSyncWithAndNothingRuns() {
        XCTAssertFalse(SyncCardState.signedOut.canSyncNow)
        XCTAssertFalse(SyncCardState.syncing.canSyncNow)
        XCTAssertFalse(SyncCardState.noTarget.canSyncNow)
        XCTAssertTrue(SyncCardState.never.canSyncNow)
        XCTAssertTrue(SyncCardState.failed("x").canSyncNow)
        XCTAssertTrue(SyncCardState.pending(1).canSyncNow)
        XCTAssertTrue(SyncCardState.storageBroken.canSyncNow)
        XCTAssertTrue(SyncCardState.done(when).canSyncNow)
        XCTAssertTrue(SyncCardState.doneLan(when).canSyncNow)
    }

    func testOnlyDoneStatesShowExchangeSummary() {
        XCTAssertTrue(SyncCardState.done(when).isDone)
        XCTAssertTrue(SyncCardState.doneLan(when).isDone)
        XCTAssertFalse(SyncCardState.pending(1).isDone)
        XCTAssertFalse(SyncCardState.never.isDone)
    }
}
