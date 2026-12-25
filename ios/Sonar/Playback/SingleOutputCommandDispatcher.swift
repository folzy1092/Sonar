import Foundation

/// Boundary for real native commands. Concrete PlaybackEngine/room/graph adapters are still
/// required; no conformance is added to the existing app by this file. Implementations must not
/// perform a hidden start during preparation, emit a stop receipt based only on a command or
/// timer, call this dispatcher synchronously from inside a backend method, or await while holding
/// a start permit. Async resolving/decode work happens outside and is bound to the exact ticket.
@MainActor
protocol SingleOutputBackendCommands: AnyObject {
    typealias Owner = SingleOutputOwnership
    var backend: Owner.Backend { get }

    /// Check the exact silently prepared source; never schedule/play/activate output here.
    func hasPrepared(_ ticket: Owner.Preparation) -> Bool
    /// Actual native start command (no await). A thrown error may still leave audible output.
    func start(_ ticket: Owner.Preparation, lease: Owner.Lease) throws
    /// Inspect actual startup state of this exact lease. A sent command is not a running receipt.
    func observeStart(_ lease: Owner.Lease) throws -> SingleOutputStartEvidence
    /// Fence all old callbacks/resume work, then issue actual backend stop commands for this owner.
    func fenceAndStop(_ retirement: Owner.Retirement) throws
    /// Observe actual native quiescence after the stop command, bound to this exact retirement.
    func observeStop(_ retirement: Owner.Retirement) throws -> SingleOutputStopEvidence
    /// Used when there is no granted owner, before admitting any start. An initial externally
    /// running backend is NOT silently adopted. Prepared PCM/files must not occupy output queues.
    func observeUnownedOutput() throws -> Owner.StopObservation
}

struct SingleOutputStartEvidence: Equatable, Sendable {
    enum State: Equatable, Sendable { case pending, running, failed }
    let lease: SingleOutputOwnership.Lease
    let state: State
}

struct SingleOutputStopEvidence: Equatable, Sendable {
    let retirement: SingleOutputOwnership.Retirement
    let observation: SingleOutputOwnership.StopObservation
}

/// One canonical MainActor command dispatcher. Never exposes mutable ownership state, async
/// command closures, or a method accepting caller-manufactured start/stop receipts. Synchronous
/// backend methods are trusted to inspect and command THEIR actual native objects; tests use
/// explicit fakes, not device output. No automatic seek, source fallback or resume exists here.
@MainActor
final class SingleOutputCommandDispatcher {
    typealias Owner = SingleOutputOwnership
    typealias Backend = Owner.Backend
    typealias Lease = Owner.Lease
    typealias Preparation = Owner.Preparation
    typealias Retirement = Owner.Retirement

    enum Failure: Error, Equatable {
        case wrongBackendRegistration, reentrantCommand, notActuallyPrepared
        case unownedOutputNotQuiescent(Backend), unownedOutputNotObservable(Backend)
        case staleStartCommand, staleStopCommand
    }
    enum StartOutcome: Equatable {
        case pending(Lease), running(Lease), failed(Lease, StopOutcome)
    }
    enum StopOutcome: Equatable {
        case pending(Retirement), confirmed(Retirement), failed(Retirement)
    }

    private let native: any SingleOutputBackendCommands
    private let graph: any SingleOutputBackendCommands
    private let room: any SingleOutputBackendCommands
    private var ownership = Owner()
    private var dispatching = false
    private var dispatchedStart: Lease?
    private var dispatchedStop: Retirement?

    init(native: any SingleOutputBackendCommands, graph: any SingleOutputBackendCommands,
         room: any SingleOutputBackendCommands) throws {
        guard native.backend == .nativePlayer, graph.backend == .persistentGraph, room.backend == .room else {
            throw Failure.wrongBackendRegistration
        }
        self.native = native
        self.graph = graph
        self.room = room
    }

    var environment: Owner.Environment { ownership.environment }
    var phase: Owner.Phase { ownership.phase }
    var owner: Lease? { ownership.owningLease }
    var recoveryReason: Owner.Reason? { ownership.recoveryReason }
    func acceptsPlaybackEvent(_ lease: Lease) -> Bool { !dispatching && ownership.acceptsPlaybackEvent(lease) }

    private func commands(_ backend: Backend) -> any SingleOutputBackendCommands {
        switch backend {
        case .nativePlayer: native
        case .persistentGraph: graph
        case .room: room
        }
    }

    private func exclusively<T>(_ body: () throws -> T) throws -> T {
        guard !dispatching else { throw Failure.reentrantCommand }
        dispatching = true
        defer { dispatching = false }
        return try body()
    }

    func beginPreparation(backend: Backend, source: Owner.Source, loadGeneration: UInt64,
                          in expected: Owner.Environment) throws -> Preparation {
        try exclusively {
            try ownership.beginPreparation(backend: backend, source: source, loadGeneration: loadGeneration, in: expected)
        }
    }

    func acknowledgePrepared(_ ticket: Preparation) throws {
        try exclusively {
            guard commands(ticket.backend).hasPrepared(ticket) else { throw Failure.notActuallyPrepared }
            try ownership.acknowledgePrepared(ticket)
        }
    }

    func abandonPreparation(_ ticket: Preparation) throws {
        try exclusively { try ownership.abandonPreparation(ticket) }
    }

    /// Start only after a real prepared source and no output from any registered backend. This
    /// includes initial idle: a preexisting external native output must first be explicitly handled
    /// by the eventual PlaybackEngine adapter, not overlapped or assumed stopped.
    func startPrepared(_ ticket: Preparation) throws -> StartOutcome {
        try exclusively {
            guard ownership.phase == .idle else { throw Owner.Failure.previousOwnerNotStopped }
            guard commands(ticket.backend).hasPrepared(ticket) else { throw Failure.notActuallyPrepared }
            try verifyUnownedQuiescence()
            let lease = try ownership.admit(ticket)
            try ownership.claimStart(lease)
            dispatchedStart = lease
            // No suspension or second dispatch between consuming authority and actual command.
            do { try commands(lease.backend).start(ticket, lease: lease) }
            catch { return try failStarting(lease) }
            return try inspectStart(lease)
        }
    }

    /// Async backend callback/timer may request a fresh observation, not assert a successful start.
    /// A callback for an invalidated lease never reaches backend methods.
    func refreshStart(_ lease: Lease) throws -> StartOutcome {
        try exclusively { try inspectStart(lease) }
    }

    private func inspectStart(_ lease: Lease) throws -> StartOutcome {
        guard ownership.phase == .starting(lease), dispatchedStart == lease else { throw Failure.staleStartCommand }
        let evidence: SingleOutputStartEvidence
        do { evidence = try commands(lease.backend).observeStart(lease) }
        catch { return try failStarting(lease) }
        guard evidence.lease == lease else { return try failStarting(lease) }
        switch evidence.state {
        case .pending: return .pending(lease)
        case .failed: return try failStarting(lease)
        case .running:
            try ownership.acknowledgeStarted(lease)
            dispatchedStart = nil
            return .running(lease)
        }
    }

    private func failStarting(_ lease: Lease) throws -> StartOutcome {
        let stop = try ownership.startingFailed(lease)
        dispatchedStart = nil
        return .failed(lease, try issueStop(stop))
    }

    /// Switch is two explicit operations: first retire the old backend, then separately call
    /// startPrepared with the same still-prepared target ticket after stop confirmation.
    func stopForSwitch(from lease: Lease, to ticket: Preparation) throws -> StopOutcome {
        try exclusively {
            guard commands(ticket.backend).hasPrepared(ticket) else { throw Failure.notActuallyPrepared }
            let stop = try ownership.beginSwitch(from: lease, to: ticket)
            return try issueStop(stop)
        }
    }

    /// Route/reset/explicit stop event captured with both environment and owner. Invalidates all
    /// stale callbacks before issuing a native stop. If already idle, no output command is sent.
    func invalidate(in expected: Owner.Environment, owner expectedOwner: Lease?,
                    reason: Owner.Reason) throws -> StopOutcome? {
        try exclusively {
            let stop = try ownership.invalidate(in: expected, owner: expectedOwner, reason: reason)
            dispatchedStart = nil
            dispatchedStop = nil
            guard let stop else { return nil }
            return try issueStop(stop)
        }
    }

    /// Reconcile a genuine natural end; no automatic successor or synthesized stop receipt.
    func finishNaturally(_ lease: Lease) throws -> StopOutcome {
        try exclusively {
            let stop = try ownership.finishNaturally(lease)
            return try issueStop(stop)
        }
    }

    func failBackend(_ lease: Lease) throws -> StopOutcome {
        try exclusively {
            let stop = try ownership.backendFailed(lease)
            return try issueStop(stop)
        }
    }

    /// Retrying stop requires the exact still-retiring owner; a successfully stopped/obsolete
    /// retirement cannot issue commands against a backend that may now hold another lease.
    func retryStop(_ stop: Retirement) throws -> StopOutcome {
        try exclusively { try issueStop(stop) }
    }

    private func issueStop(_ stop: Retirement) throws -> StopOutcome {
        guard ownership.mayStop(stop) else { throw Failure.staleStopCommand }
        dispatchedStart = nil
        dispatchedStop = stop
        do { try commands(stop.owner.backend).fenceAndStop(stop) }
        catch {
            try ownership.stopFailed(stop)
            return .failed(stop)
        }
        return try inspectStop(stop)
    }

    /// A sent stop, elapsed deadline or paused player is not sufficient. Query real state again;
    /// keep the previous owner when anything is pending or uncertain. Never send new output here.
    func refreshStop(_ stop: Retirement) throws -> StopOutcome {
        try exclusively { try inspectStop(stop) }
    }

    private func inspectStop(_ stop: Retirement) throws -> StopOutcome {
        guard ownership.mayStop(stop), dispatchedStop == stop else { throw Failure.staleStopCommand }
        let evidence: SingleOutputStopEvidence
        do { evidence = try commands(stop.owner.backend).observeStop(stop) }
        catch {
            try ownership.stopFailed(stop)
            return .failed(stop)
        }
        guard evidence.retirement == stop else {
            try ownership.stopFailed(stop)
            return .failed(stop)
        }
        do { try ownership.acknowledgeStopped(stop, observed: evidence.observation) }
        catch Owner.Failure.incompleteStopObservation { return .pending(stop) }
        dispatchedStop = nil
        return .confirmed(stop)
    }

    /// An external watchdog may record timeout/failure, but never manufacture a stop receipt.
    /// Cancel the pending destination and require explicit recovery even if stop later succeeds.
    func stopTimedOut(_ stop: Retirement) throws -> StopOutcome {
        try exclusively {
            guard ownership.mayStop(stop), dispatchedStop == stop else { throw Failure.staleStopCommand }
            try ownership.stopFailed(stop)
            return .failed(stop)
        }
    }

    func authorizeRecovery(in expected: Owner.Environment) throws {
        try exclusively {
            guard ownership.phase == .idle else { throw Owner.Failure.wrongState }
            try verifyUnownedQuiescence()
            try ownership.authorizeRecovery(in: expected)
        }
    }

    private func verifyUnownedQuiescence() throws {
        for backend in [Backend.nativePlayer, .persistentGraph, .room] {
            let evidence: Owner.StopObservation
            do { evidence = try commands(backend).observeUnownedOutput() }
            catch { throw Failure.unownedOutputNotObservable(backend) }
            let stopped: Bool
            switch (backend, evidence) {
            case let (.nativePlayer, .native(facts)): stopped = facts.quiescent
            case let (.persistentGraph, .graph(facts)): stopped = facts.quiescent
            case let (.room, .room(facts, roomSyncFenced)): stopped = facts.quiescent && roomSyncFenced
            default: stopped = false
            }
            guard stopped else { throw Failure.unownedOutputNotQuiescent(backend) }
        }
    }
}
