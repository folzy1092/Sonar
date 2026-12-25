import XCTest
@testable import Sonar

@MainActor
final class SingleOutputCommandDispatcherTests: XCTestCase {
    private typealias Owner = SingleOutputOwnership
    private typealias Dispatcher = SingleOutputCommandDispatcher

    /// Independent fake physical bus: if a dispatcher ever overlaps commands, record it rather
    /// than refusing the second start. This is a command-integration test, not AV/device audio.
    @MainActor
    private final class Bus {
        var active: [Owner.Backend] = []
        var maximum = 0
        func start(_ backend: Owner.Backend) {
            active.append(backend)
            maximum = max(maximum, active.count)
        }
        func stop(_ backend: Owner.Backend) { active.removeAll { $0 == backend } }
        func isActive(_ backend: Owner.Backend) -> Bool { active.contains(backend) }
    }

    @MainActor
    private final class Fake: SingleOutputBackendCommands {
        enum Problem: Error { case start, stop, observation }
        let backend: Owner.Backend
        let bus: Bus
        var prepared: [Owner.Preparation] = []
        var bound: Owner.Lease?
        var startCommands = 0, stopCommands = 0, startReads = 0, stopReads = 0
        var partialStartFailure = false, startPending = false, stopPending = false, stopThrows = false
        var observeThrows = false, workFenced = true, roomSyncFenced = true
        var staleStartEvidence: Owner.Lease?, staleStopEvidence: Owner.Retirement?
        var onStart: (@MainActor () -> Void)?

        init(_ backend: Owner.Backend, bus: Bus) { self.backend = backend; self.bus = bus }
        func hasPrepared(_ ticket: Owner.Preparation) -> Bool { prepared.contains(ticket) }
        func start(_ ticket: Owner.Preparation, lease: Owner.Lease) throws {
            startCommands += 1
            bound = lease
            workFenced = false
            onStart?()
            if !startPending || partialStartFailure { bus.start(backend) }
            if partialStartFailure { throw Problem.start }
        }
        func observeStart(_ lease: Owner.Lease) throws -> SingleOutputStartEvidence {
            startReads += 1
            if observeThrows { throw Problem.observation }
            let state: SingleOutputStartEvidence.State = bound == lease && bus.isActive(backend) ? .running : .pending
            return .init(lease: staleStartEvidence ?? lease, state: state)
        }
        func fenceAndStop(_ retirement: Owner.Retirement) throws {
            stopCommands += 1
            if stopThrows { throw Problem.stop }
            workFenced = true
            if !stopPending {
                bus.stop(backend)
                bound = nil
            }
        }
        func observeStop(_ retirement: Owner.Retirement) throws -> SingleOutputStopEvidence {
            stopReads += 1
            if observeThrows { throw Problem.observation }
            return .init(retirement: staleStopEvidence ?? retirement, observation: facts())
        }
        func observeUnownedOutput() throws -> Owner.StopObservation {
            if observeThrows { throw Problem.observation }
            return facts()
        }
        private func facts() -> Owner.StopObservation {
            let active = bus.isActive(backend)
            let native = Owner.NativeStop(activeItems: active ? 1 : 0, standbyItems: 0,
                                          activeRateZero: !active, standbyRateZero: true, pendingWorkFenced: workFenced)
            switch backend {
            case .nativePlayer: return .native(native)
            case .persistentGraph:
                return .graph(.init(engineStopped: !active, firstNodeStopped: !active,
                                    secondNodeStopped: !active, pendingSchedulesFenced: workFenced))
            case .room: return .room(native, roomSyncFenced: roomSyncFenced)
            }
        }
    }

    @MainActor
    private struct Fixture {
        let bus: Bus
        let native, graph, room: Fake
        let dispatcher: Dispatcher
        init() throws {
            let bus = Bus()
            self.bus = bus
            let native = Fake(.nativePlayer, bus: bus), graph = Fake(.persistentGraph, bus: bus), room = Fake(.room, bus: bus)
            self.native = native; self.graph = graph; self.room = room
            dispatcher = try Dispatcher(native: native, graph: graph, room: room)
        }
    }

    private func prepare(_ fixture: Fixture, _ fake: Fake, _ source: Owner.Source,
                         _ generation: UInt64) throws -> Owner.Preparation {
        let d = fixture.dispatcher
        let ticket = try d.beginPreparation(backend: fake.backend, source: source, loadGeneration: generation,
                                            in: d.environment)
        fake.prepared.append(ticket)
        try d.acknowledgePrepared(ticket)
        return ticket
    }
    private func started(_ result: Dispatcher.StartOutcome) throws -> Owner.Lease {
        guard case let .running(lease) = result else { throw Fake.Problem.start }
        return lease
    }
    private func confirmed(_ result: Dispatcher.StopOutcome) throws -> Owner.Retirement {
        guard case let .confirmed(stop) = result else { throw Fake.Problem.stop }
        return stop
    }
    private func pending(_ result: Dispatcher.StopOutcome) throws -> Owner.Retirement {
        guard case let .pending(stop) = result else { throw Fake.Problem.stop }
        return stop
    }

    func testNativeGraphRoomNativeCommandsNeverOverlapAndNeverAutoStartDestination() throws {
        let f = try Fixture(), d = f.dispatcher
        let a = try started(d.startPrepared(prepare(f, f.native, .remote, 1)))
        XCTAssertEqual(f.bus.active, [.nativePlayer])
        let b = try prepare(f, f.graph, .eligibleLocal, 2)
        XCTAssertThrowsError(try d.startPrepared(b))
        XCTAssertEqual(f.graph.startCommands, 0)
        let oldStop = try confirmed(d.stopForSwitch(from: a, to: b))
        XCTAssertTrue(f.bus.active.isEmpty)
        XCTAssertEqual(f.graph.startCommands, 0)
        let graph = try started(d.startPrepared(b))
        XCTAssertEqual(f.bus.active, [.persistentGraph])
        XCTAssertThrowsError(try d.retryStop(oldStop))
        XCTAssertThrowsError(try d.refreshStop(oldStop))
        XCTAssertEqual(f.native.stopCommands, 1)
        let c = try prepare(f, f.room, .room, 3)
        _ = try confirmed(d.stopForSwitch(from: graph, to: c))
        let room = try started(d.startPrepared(c))
        XCTAssertEqual(f.bus.active, [.room])
        let next = try prepare(f, f.native, .hls, 4)
        f.room.roomSyncFenced = false
        let roomStop = try pending(d.stopForSwitch(from: room, to: next))
        XCTAssertTrue(f.bus.active.isEmpty) // empty physical bus alone is insufficient: room sync can resume
        XCTAssertThrowsError(try d.startPrepared(next))
        f.room.roomSyncFenced = true
        _ = try confirmed(d.refreshStop(roomStop))
        let current = try started(d.startPrepared(next))
        XCTAssertTrue(d.acceptsPlaybackEvent(current))
        XCTAssertFalse(d.acceptsPlaybackEvent(room))
        XCTAssertEqual(f.bus.active, [.nativePlayer])
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testPartialStartAndThrownStopRetainOldOutputUntilActualStopAndRecovery() throws {
        let f = try Fixture(), d = f.dispatcher
        let candidate = try prepare(f, f.graph, .eligibleLocal, 1)
        f.graph.partialStartFailure = true
        f.graph.stopThrows = true
        let result = try d.startPrepared(candidate)
        guard case let .failed(lease, .failed(stop)) = result else { return XCTFail("expected failed partial start and stop") }
        XCTAssertEqual(f.bus.active, [.persistentGraph]) // start threw AFTER actually starting
        XCTAssertEqual(d.owner, lease)
        XCTAssertEqual(d.recoveryReason, .stopFailed)
        XCTAssertFalse(d.acceptsPlaybackEvent(lease))
        XCTAssertThrowsError(try d.beginPreparation(backend: .nativePlayer, source: .remote, loadGeneration: 2, in: d.environment))
        XCTAssertThrowsError(try d.authorizeRecovery(in: d.environment))
        XCTAssertEqual(f.native.startCommands, 0)
        XCTAssertThrowsError(try d.refreshStart(lease))
        f.graph.stopThrows = false
        f.graph.stopPending = true
        _ = try pending(d.retryStop(stop))
        XCTAssertEqual(f.bus.active, [.persistentGraph])
        f.graph.bus.stop(.persistentGraph)
        f.graph.bound = nil
        _ = try confirmed(d.refreshStop(stop))
        XCTAssertNil(d.owner)
        XCTAssertThrowsError(try d.startPrepared(candidate))
        try d.authorizeRecovery(in: d.environment)
        _ = try started(d.startPrepared(prepare(f, f.native, .eligibleLocal, 2)))
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testPendingStopAndRouteResetRejectOldCallbacksWithoutBackendCommands() throws {
        let f = try Fixture(), d = f.dispatcher
        let a = try started(d.startPrepared(prepare(f, f.native, .remote, 1)))
        let b = try prepare(f, f.graph, .eligibleLocal, 2)
        f.native.stopPending = true
        let oldStop = try pending(d.stopForSwitch(from: a, to: b))
        XCTAssertThrowsError(try d.startPrepared(b))
        let environment = d.environment
        let resetOutcome = try XCTUnwrap(d.invalidate(in: environment, owner: a, reason: .mediaServicesReset))
        let reset = try pending(resetOutcome)
        let priorReads = f.native.stopReads, priorCommands = f.native.stopCommands
        XCTAssertThrowsError(try d.refreshStop(oldStop))
        XCTAssertThrowsError(try d.retryStop(oldStop))
        XCTAssertEqual(f.native.stopReads, priorReads)
        XCTAssertEqual(f.native.stopCommands, priorCommands)
        XCTAssertThrowsError(try d.invalidate(in: environment, owner: a, reason: .routeChanged))
        XCTAssertFalse(d.acceptsPlaybackEvent(a))
        XCTAssertEqual(f.graph.startCommands, 0)
        // Even a backend observation carrying a stale receipt is not accepted.
        f.native.staleStopEvidence = oldStop
        XCTAssertEqual(try d.refreshStop(reset), .failed(reset))
        XCTAssertEqual(d.owner, a)
        f.native.staleStopEvidence = nil
        f.bus.stop(.nativePlayer)
        f.native.bound = nil
        _ = try confirmed(d.refreshStop(reset))
        try d.authorizeRecovery(in: d.environment)
        XCTAssertThrowsError(try d.startPrepared(b))
        let new = try started(d.startPrepared(prepare(f, f.graph, .eligibleLocal, 3)))
        XCTAssertTrue(d.acceptsPlaybackEvent(new))
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testPendingStartIsNotRunningAndOldStartCannotConfirmAfterStop() throws {
        let f = try Fixture(), d = f.dispatcher
        f.graph.startPending = true
        let t = try prepare(f, f.graph, .eligibleLocal, 1)
        guard case let .pending(lease) = try d.startPrepared(t) else { return XCTFail("expected pending physical startup") }
        XCTAssertEqual(d.phase, .starting(lease))
        XCTAssertFalse(d.acceptsPlaybackEvent(lease))
        XCTAssertThrowsError(try d.startPrepared(t))
        XCTAssertEqual(f.graph.startCommands, 1)
        let current = d.environment
        _ = try confirmed(XCTUnwrap(d.invalidate(in: current, owner: lease, reason: .explicitStop)))
        let reads = f.graph.startReads
        XCTAssertThrowsError(try d.refreshStart(lease))
        XCTAssertEqual(f.graph.startReads, reads)
        XCTAssertFalse(d.acceptsPlaybackEvent(lease))
        try d.authorizeRecovery(in: d.environment)
        _ = try started(d.startPrepared(prepare(f, f.native, .hls, 2)))
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testInitialUnownedBackendOrUnknownObservationBlocksStart() throws {
        let f = try Fixture(), d = f.dispatcher
        let t = try prepare(f, f.graph, .eligibleLocal, 1)
        f.bus.start(.nativePlayer) // existing native owner was not granted by this dispatcher
        XCTAssertThrowsError(try d.startPrepared(t)) { XCTAssertEqual($0 as? Dispatcher.Failure, .unownedOutputNotQuiescent(.nativePlayer)) }
        XCTAssertEqual(f.graph.startCommands, 0)
        XCTAssertFalse(f.bus.active.isEmpty)
        XCTAssertEqual(f.native.stopCommands, 0) // no authority to stop an unknown owner
        f.bus.stop(.nativePlayer)
        f.room.observeThrows = true
        XCTAssertThrowsError(try d.startPrepared(t)) { XCTAssertEqual($0 as? Dispatcher.Failure, .unownedOutputNotObservable(.room)) }
        XCTAssertEqual(f.graph.startCommands, 0)
        f.room.observeThrows = false
        _ = try started(d.startPrepared(t))
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testUnavailablePreparedDestinationDoesNotStopOldOutput() throws {
        let f = try Fixture(), d = f.dispatcher
        let a = try started(d.startPrepared(prepare(f, f.native, .remote, 1)))
        let t = try d.beginPreparation(backend: .persistentGraph, source: .eligibleLocal, loadGeneration: 2, in: d.environment)
        XCTAssertThrowsError(try d.acknowledgePrepared(t))
        XCTAssertThrowsError(try d.stopForSwitch(from: a, to: t))
        XCTAssertEqual(f.native.stopCommands, 0)
        f.graph.prepared.append(t)
        try d.acknowledgePrepared(t)
        f.graph.prepared.removeAll() // lost/invalidated prepared resource before the stop command
        XCTAssertThrowsError(try d.stopForSwitch(from: a, to: t))
        XCTAssertEqual(f.native.stopCommands, 0)
        XCTAssertTrue(d.acceptsPlaybackEvent(a))
        XCTAssertEqual(f.bus.active, [.nativePlayer])
    }

    func testTimedOutStopNeverConfirmsOrResurrectsPreparedTarget() throws {
        let f = try Fixture(), d = f.dispatcher
        let a = try started(d.startPrepared(prepare(f, f.native, .remote, 1)))
        let t = try prepare(f, f.graph, .eligibleLocal, 2)
        f.native.stopPending = true
        let stop = try pending(d.stopForSwitch(from: a, to: t))
        XCTAssertEqual(try d.stopTimedOut(stop), .failed(stop))
        XCTAssertEqual(d.owner, a)
        XCTAssertEqual(f.bus.active, [.nativePlayer])
        XCTAssertThrowsError(try d.startPrepared(t))
        XCTAssertEqual(f.graph.startCommands, 0)
        f.bus.stop(.nativePlayer)
        f.native.bound = nil
        _ = try confirmed(d.refreshStop(stop))
        try d.authorizeRecovery(in: d.environment)
        XCTAssertThrowsError(try d.startPrepared(t))
        XCTAssertEqual(f.graph.startCommands, 0)
        XCTAssertTrue(f.bus.active.isEmpty)
    }

    func testSynchronousBackendReentryCannotGrantSecondCommand() throws {
        let f = try Fixture(), d = f.dispatcher
        let t = try prepare(f, f.graph, .eligibleLocal, 1)
        var caughtReentry = false
        f.graph.onStart = {
            do { _ = try d.startPrepared(t) }
            catch { caughtReentry = (error as? Dispatcher.Failure) == .reentrantCommand }
        }
        defer { f.graph.onStart = nil }
        _ = try started(d.startPrepared(t))
        XCTAssertTrue(caughtReentry)
        XCTAssertEqual(f.graph.startCommands, 1)
        XCTAssertEqual(f.bus.active, [.persistentGraph])
        XCTAssertEqual(f.bus.maximum, 1)
    }

    func testStaleStartEvidenceCannotMarkNewLeaseRunning() throws {
        let f = try Fixture(), d = f.dispatcher
        let a = try started(d.startPrepared(prepare(f, f.native, .remote, 1)))
        let t = try prepare(f, f.graph, .eligibleLocal, 2)
        _ = try confirmed(d.stopForSwitch(from: a, to: t))
        f.graph.staleStartEvidence = a
        let result = try d.startPrepared(t)
        guard case let .failed(lease, .confirmed(stop)) = result else { return XCTFail("expected stale evidence to retire partial start") }
        XCTAssertEqual(stop.owner, lease)
        XCTAssertFalse(d.acceptsPlaybackEvent(lease))
        XCTAssertEqual(d.recoveryReason, .startFailed)
        XCTAssertTrue(f.bus.active.isEmpty)
        XCTAssertEqual(f.bus.maximum, 1)
    }
}
