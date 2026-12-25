import XCTest
@testable import Sonar

final class SingleOutputOwnershipTests: XCTestCase {
    private typealias Owner = SingleOutputOwnership
    private let nativeStopped = Owner.NativeStop(activeItems: 0, standbyItems: 0, activeRateZero: true,
                                                 standbyRateZero: true, pendingWorkFenced: true)
    private let graphStopped = Owner.GraphStop(engineStopped: true, firstNodeStopped: true,
                                               secondNodeStopped: true, pendingSchedulesFenced: true)

    private func prepare(_ state: inout Owner, _ backend: Owner.Backend, _ source: Owner.Source,
                         _ generation: UInt64) throws -> Owner.Preparation {
        let ticket = try state.beginPreparation(backend: backend, source: source, loadGeneration: generation,
                                                in: state.environment)
        try state.acknowledgePrepared(ticket)
        return ticket
    }

    private func start(_ state: inout Owner, _ backend: Owner.Backend, _ source: Owner.Source,
                       _ generation: UInt64) throws -> Owner.Lease {
        let ticket = try prepare(&state, backend, source, generation)
        let lease = try state.admit(ticket)
        try state.claimStart(lease)
        try state.acknowledgeStarted(lease)
        return lease
    }

    func testNativeGraphNativeChainRequiresExactRetirementAndOneShotStart() throws {
        var owner = Owner()
        let first = try start(&owner, .nativePlayer, .remote, 1)
        let b = try prepare(&owner, .persistentGraph, .eligibleLocal, 2)
        XCTAssertTrue(owner.acceptsPlaybackEvent(first))
        XCTAssertThrowsError(try owner.admit(b))
        let stop = try owner.beginSwitch(from: first, to: b)
        XCTAssertEqual(owner.owningLease, first)
        XCTAssertFalse(owner.acceptsPlaybackEvent(first))
        XCTAssertTrue(owner.mayStop(stop))
        XCTAssertThrowsError(try owner.admit(b))
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .graph(graphStopped)))
        let stillQueued = Owner.NativeStop(activeItems: 1, standbyItems: 0, activeRateZero: true,
                                           standbyRateZero: true, pendingWorkFenced: true)
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .native(stillQueued)))
        try owner.acknowledgeStopped(stop, observed: .native(nativeStopped))
        XCTAssertFalse(owner.mayStop(stop))
        XCTAssertNil(owner.owningLease)
        let second = try owner.admit(b)
        XCTAssertThrowsError(try owner.acknowledgeStarted(second)) // dispatch not claimed
        try owner.claimStart(second)
        XCTAssertThrowsError(try owner.claimStart(second)) // no duplicate start
        try owner.acknowledgeStarted(second)
        XCTAssertTrue(owner.acceptsPlaybackEvent(second))
        XCTAssertFalse(owner.acceptsPlaybackEvent(first))
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .native(nativeStopped)))
        XCTAssertThrowsError(try owner.claimStart(first))
        let c = try prepare(&owner, .nativePlayer, .hls, 3)
        let stopGraph = try owner.beginSwitch(from: second, to: c)
        let nodeStillPlaying = Owner.GraphStop(engineStopped: true, firstNodeStopped: false,
                                              secondNodeStopped: true, pendingSchedulesFenced: true)
        XCTAssertThrowsError(try owner.acknowledgeStopped(stopGraph, observed: .graph(nodeStillPlaying)))
        XCTAssertThrowsError(try owner.admit(c))
        try owner.acknowledgeStopped(stopGraph, observed: .graph(graphStopped))
        let third = try owner.admit(c)
        try owner.claimStart(third)
        try owner.acknowledgeStarted(third)
        XCTAssertTrue(owner.acceptsPlaybackEvent(third))
        XCTAssertFalse(owner.acceptsPlaybackEvent(second))
    }

    func testPreparationFailureAndReplacementDoNotDisturbLiveOwner() throws {
        var owner = Owner()
        let live = try start(&owner, .nativePlayer, .eligibleLocal, 10)
        let early = try owner.beginPreparation(backend: .persistentGraph, source: .eligibleLocal,
                                               loadGeneration: 11, in: owner.environment)
        XCTAssertThrowsError(try owner.beginSwitch(from: live, to: early)) // no prepared source
        let replacement = try prepare(&owner, .persistentGraph, .eligibleLocal, 12)
        XCTAssertThrowsError(try owner.acknowledgePrepared(early))
        XCTAssertThrowsError(try owner.abandonPreparation(early))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .nativePlayer, source: .remote,
                                                        loadGeneration: 11, in: owner.environment))
        try owner.abandonPreparation(replacement)
        XCTAssertEqual(owner.phase, .running(live))
        XCTAssertTrue(owner.acceptsPlaybackEvent(live))
        XCTAssertFalse(owner.requiresExplicitRecovery)
        XCTAssertThrowsError(try owner.admit(replacement))
    }

    func testUncertainStartAndStopFailureNeverGrantAReplacement() throws {
        var owner = Owner()
        let preparation = try prepare(&owner, .persistentGraph, .eligibleLocal, 1)
        let lease = try owner.admit(preparation)
        try owner.claimStart(lease)
        let stop = try owner.startingFailed(lease)
        XCTAssertEqual(owner.recoveryReason, .startFailed)
        XCTAssertFalse(owner.acceptsPlaybackEvent(lease))
        XCTAssertThrowsError(try owner.acknowledgeStarted(lease))
        XCTAssertThrowsError(try owner.authorizeRecovery(in: owner.environment))
        try owner.stopFailed(stop)
        XCTAssertEqual(owner.owningLease, lease)
        XCTAssertTrue(owner.mayStop(stop))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .nativePlayer, source: .eligibleLocal,
                                                        loadGeneration: 1, in: owner.environment))
        let liveEngine = Owner.GraphStop(engineStopped: false, firstNodeStopped: true,
                                        secondNodeStopped: true, pendingSchedulesFenced: true)
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .graph(liveEngine)))
        try owner.acknowledgeStopped(stop, observed: .graph(graphStopped))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .nativePlayer, source: .eligibleLocal,
                                                        loadGeneration: 1, in: owner.environment))
        try owner.authorizeRecovery(in: owner.environment)
        XCTAssertEqual(owner.phase, .idle)
        XCTAssertNil(owner.owningLease)
        let new = try start(&owner, .nativePlayer, .eligibleLocal, 1)
        XCTAssertNotEqual(new, lease)
        XCTAssertFalse(owner.acceptsPlaybackEvent(lease))
    }

    func testRouteAndMediaResetSupersedePendingPreparationAndRetirement() throws {
        var owner = Owner()
        let live = try start(&owner, .nativePlayer, .remote, 1)
        let b = try prepare(&owner, .persistentGraph, .eligibleLocal, 2)
        let original = try owner.beginSwitch(from: live, to: b)
        let firstEnvironment = owner.environment
        let route = try XCTUnwrap(owner.invalidate(in: firstEnvironment, owner: live, reason: .routeChanged))
        XCTAssertNotEqual(owner.environment, firstEnvironment)
        XCTAssertFalse(owner.mayStop(original))
        XCTAssertTrue(owner.mayStop(route))
        XCTAssertThrowsError(try owner.acknowledgeStopped(original, observed: .native(nativeStopped)))
        XCTAssertThrowsError(try owner.admit(b))
        XCTAssertThrowsError(try owner.invalidate(in: firstEnvironment, owner: live, reason: .mediaServicesLost))
        let reset = try XCTUnwrap(owner.invalidate(in: owner.environment, owner: live, reason: .mediaServicesReset))
        XCTAssertFalse(owner.mayStop(route))
        XCTAssertThrowsError(try owner.acknowledgeStopped(route, observed: .native(nativeStopped)))
        try owner.acknowledgeStopped(reset, observed: .native(nativeStopped))
        XCTAssertTrue(owner.requiresExplicitRecovery)
        XCTAssertThrowsError(try owner.authorizeRecovery(in: firstEnvironment))
        try owner.authorizeRecovery(in: owner.environment)
        let new = try start(&owner, .nativePlayer, .hls, 3)
        XCTAssertThrowsError(try owner.invalidate(in: owner.environment, owner: live, reason: .routeChanged))
        XCTAssertTrue(owner.acceptsPlaybackEvent(new))
    }

    func testRoomHasExclusiveSeparateOwnershipAndCannotBeAcknowledgedAsOrdinaryNative() throws {
        var owner = Owner()
        XCTAssertThrowsError(try owner.beginPreparation(backend: .persistentGraph, source: .room,
                                                        loadGeneration: 1, in: owner.environment))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .nativePlayer, source: .room,
                                                        loadGeneration: 1, in: owner.environment))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .room, source: .eligibleLocal,
                                                        loadGeneration: 1, in: owner.environment))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .persistentGraph, source: .hls,
                                                        loadGeneration: 1, in: owner.environment))
        XCTAssertThrowsError(try owner.beginPreparation(backend: .persistentGraph, source: .otherLocal,
                                                        loadGeneration: 1, in: owner.environment))
        let room = try start(&owner, .room, .room, 1)
        let local = try prepare(&owner, .persistentGraph, .eligibleLocal, 2)
        let stop = try owner.beginSwitch(from: room, to: local)
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .native(nativeStopped)))
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .room(nativeStopped, roomSyncFenced: false)))
        XCTAssertThrowsError(try owner.admit(local))
        try owner.acknowledgeStopped(stop, observed: .room(nativeStopped, roomSyncFenced: true))
        let graph = try owner.admit(local)
        try owner.claimStart(graph)
        try owner.acknowledgeStarted(graph)
        XCTAssertFalse(owner.acceptsPlaybackEvent(room))
        XCTAssertTrue(owner.acceptsPlaybackEvent(graph))
    }

    func testExplicitStopWhileIdleFencesPreparedTicketAndForeignScopeIsNeverAccepted() throws {
        var owner = Owner()
        var other = Owner()
        let ticket = try prepare(&owner, .nativePlayer, .eligibleLocal, 1)
        let foreign = try prepare(&other, .nativePlayer, .eligibleLocal, 1)
        XCTAssertThrowsError(try owner.admit(foreign))
        XCTAssertNil(try owner.invalidate(in: owner.environment, owner: nil, reason: .explicitStop))
        XCTAssertThrowsError(try owner.admit(ticket))
        XCTAssertThrowsError(try owner.authorizeRecovery(in: other.environment))
        try owner.authorizeRecovery(in: owner.environment)
        XCTAssertNil(owner.owningLease)
        let live = try start(&owner, .nativePlayer, .eligibleLocal, 2)
        let oldEnvironment = owner.environment
        let stop = try XCTUnwrap(owner.invalidate(in: oldEnvironment, owner: live, reason: .explicitStop))
        XCTAssertFalse(owner.acceptsPlaybackEvent(live))
        XCTAssertThrowsError(try owner.invalidate(in: oldEnvironment, owner: live, reason: .explicitStop))
        let pendingResume = Owner.NativeStop(activeItems: 0, standbyItems: 0, activeRateZero: true,
                                              standbyRateZero: true, pendingWorkFenced: false)
        XCTAssertThrowsError(try owner.acknowledgeStopped(stop, observed: .native(pendingResume)))
        try owner.acknowledgeStopped(stop, observed: .native(nativeStopped))
        XCTAssertTrue(owner.requiresExplicitRecovery)
    }

    func testFailedSwitchCancelsDestinationEvenAfterStopEventuallySucceeds() throws {
        var owner = Owner()
        let live = try start(&owner, .persistentGraph, .eligibleLocal, 1)
        let b = try prepare(&owner, .nativePlayer, .remote, 2)
        let stop = try owner.beginSwitch(from: live, to: b)
        try owner.stopFailed(stop)
        XCTAssertEqual(owner.phase, .retiring(stop))
        XCTAssertTrue(owner.requiresExplicitRecovery)
        XCTAssertEqual(owner.recoveryReason, .stopFailed)
        XCTAssertThrowsError(try owner.admit(b))
        try owner.acknowledgeStopped(stop, observed: .graph(graphStopped))
        try owner.authorizeRecovery(in: owner.environment)
        XCTAssertThrowsError(try owner.admit(b)) // an old prepared ticket cannot be resurrected
        let new = try start(&owner, .nativePlayer, .remote, 3)
        XCTAssertTrue(owner.acceptsPlaybackEvent(new))
    }

    func testBackendFailureCancelsPreparedReplacementAndLateEventsCannotRestart() throws {
        var owner = Owner()
        let live = try start(&owner, .nativePlayer, .remote, 1)
        let b = try prepare(&owner, .persistentGraph, .eligibleLocal, 2)
        let stop = try owner.backendFailed(live)
        XCTAssertEqual(owner.recoveryReason, .backendFailed)
        XCTAssertThrowsError(try owner.beginSwitch(from: live, to: b))
        XCTAssertThrowsError(try owner.admit(b))
        XCTAssertFalse(owner.acceptsPlaybackEvent(live))
        XCTAssertThrowsError(try owner.backendFailed(live))
        try owner.acknowledgeStopped(stop, observed: .native(nativeStopped))
        XCTAssertThrowsError(try owner.claimStart(live))
        try owner.authorizeRecovery(in: owner.environment)
        XCTAssertThrowsError(try owner.admit(b))
        XCTAssertEqual(owner.phase, .idle)
    }

    func testAbandoningDestinationDuringRetirementRequiresNewExplicitAction() throws {
        var owner = Owner()
        let live = try start(&owner, .room, .room, 1)
        let b = try prepare(&owner, .nativePlayer, .remote, 2)
        let stop = try owner.beginSwitch(from: live, to: b)
        try owner.abandonPreparation(b)
        XCTAssertEqual(owner.recoveryReason, .explicitStop)
        XCTAssertEqual(owner.owningLease, live)
        XCTAssertFalse(owner.acceptsPlaybackEvent(live))
        try owner.acknowledgeStopped(stop, observed: .room(nativeStopped, roomSyncFenced: true))
        XCTAssertThrowsError(try owner.admit(b))
        try owner.authorizeRecovery(in: owner.environment)
        XCTAssertNil(owner.owningLease)
    }

}
