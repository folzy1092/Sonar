import Foundation

/// Exclusive system-output admission policy, independent of AVFoundation and UI. The adapter
/// must retain one canonical instance, serialize every mutation and check the returned lease at
/// the actual backend command. A copied policy is NOT a second authority to dispatch output.
/// Preparing local PCM/metadata is NOT permission to start a player, activate a second backend,
/// resume an old room, or seek the current track. No actual output or timer is managed here.
struct SingleOutputOwnership: Sendable {
    enum Backend: Equatable, Sendable { case nativePlayer, persistentGraph, room }
    enum Source: Equatable, Sendable {
        /// The adapter must independently verify a complete, authorized local file, supported
        /// format, effects and settings before labeling it eligible. No URI or identity here.
        case eligibleLocal, otherLocal, remote, hls, room

        func permits(_ backend: Backend) -> Bool {
            switch (self, backend) {
            case (.eligibleLocal, .persistentGraph), (.eligibleLocal, .nativePlayer),
                 (.otherLocal, .nativePlayer), (.remote, .nativePlayer), (.hls, .nativePlayer),
                 (.room, .room): return true
            default: return false
            }
        }
    }

    struct Environment: Equatable, Sendable {
        fileprivate let scope: UUID
        let epoch: UInt64
    }
    struct Preparation: Equatable, Sendable {
        fileprivate let environment: Environment
        fileprivate let ticket: UInt64
        let backend: Backend
        let source: Source
        let loadGeneration: UInt64
    }
    struct Lease: Equatable, Sendable {
        fileprivate let preparation: Preparation
        fileprivate let epoch: UInt64
        var backend: Backend { preparation.backend }
        var source: Source { preparation.source }
        var loadGeneration: UInt64 { preparation.loadGeneration }
        var environment: Environment { preparation.environment }
    }
    struct Retirement: Equatable, Sendable {
        fileprivate let scope: UUID
        fileprivate let ticket: UInt64
        let owner: Lease
        let environment: Environment
        let reason: Reason
    }

    enum Reason: Equatable, Sendable {
        case switchBackend, naturalEnd, explicitStop, routeChanged, mediaServicesLost, mediaServicesReset, startFailed, backendFailed, stopFailed
    }
    enum Phase: Equatable, Sendable {
        case idle, starting(Lease), running(Lease), retiring(Retirement)
    }

    /// The adapter obtains these observations AFTER fencing the old backend's routes, callbacks,
    /// pending loads/resumes and actual stop commands. A timeout, pause request, elapsed clock,
    /// empty PCM tap, or successful asynchronous dispatch is not a stop acknowledgement.
    /// Values are explicit claims from the adapter; this pure policy does not inspect AV objects.
    struct NativeStop: Equatable, Sendable {
        let activeItems, standbyItems: Int
        let activeRateZero, standbyRateZero, pendingWorkFenced: Bool
        var quiescent: Bool {
            activeItems == 0 && standbyItems == 0 && activeRateZero && standbyRateZero && pendingWorkFenced
        }
    }
    struct GraphStop: Equatable, Sendable {
        let engineStopped, firstNodeStopped, secondNodeStopped, pendingSchedulesFenced: Bool
        var quiescent: Bool { engineStopped && firstNodeStopped && secondNodeStopped && pendingSchedulesFenced }
    }
    enum StopObservation: Equatable, Sendable {
        case native(NativeStop)
        case graph(GraphStop)
        case room(NativeStop, roomSyncFenced: Bool)

        fileprivate func confirms(_ backend: Backend) -> Bool {
            switch (self, backend) {
            case let (.native(facts), .nativePlayer): return facts.quiescent
            case let (.graph(facts), .persistentGraph): return facts.quiescent
            case let (.room(facts, roomSyncFenced), .room): return facts.quiescent && roomSyncFenced
            default: return false
            }
        }
    }

    enum Failure: Error, Equatable, Sendable {
        case incompatibleSource, wrongState, staleEnvironment, stalePreparation, staleLease, staleRetirement, staleLoadGeneration
        case notPrepared, previousOwnerNotStopped, incompleteStopObservation, explicitRecoveryRequired, epochExhausted
    }

    private let scope: UUID
    private var serial: UInt64 = 0
    private var pending: Preparation?
    private var prepared = false
    private var startDispatched = false
    private var newestLoadGeneration: UInt64?
    private(set) var environment: Environment
    private(set) var phase: Phase = .idle
    private(set) var recoveryReason: Reason?
    var requiresExplicitRecovery: Bool { recoveryReason != nil }

    init() {
        let scope = UUID()
        self.scope = scope
        environment = .init(scope: scope, epoch: 0)
    }

    var owningLease: Lease? {
        switch phase {
        case .idle: return nil
        case .starting(let lease), .running(let lease): return lease
        case .retiring(let retirement): return retirement.owner
        }
    }

    /// Only actual running ownership accepts playback events (end, seek results, delayed clock,
    /// interruption resume). Starting and retiring owners may only complete their exact commands.
    func acceptsPlaybackEvent(_ lease: Lease) -> Bool {
        phase == .running(lease) && environment == lease.environment && !requiresExplicitRecovery
    }

    private func ownsStarting(_ lease: Lease) -> Bool {
        phase == .starting(lease) && environment == lease.environment && !requiresExplicitRecovery
    }

    /// Consume the one-shot start permit immediately before actual backend start. The adapter
    /// must not suspend between this mutation and dispatch. A second dispatch on the same lease
    /// is refused; partial or uncertain start failure must enter retirement.
    mutating func claimStart(_ lease: Lease) throws {
        guard ownsStarting(lease) else { throw Failure.staleLease }
        guard !startDispatched else { throw Failure.wrongState }
        startDispatched = true
    }

    /// Retry stop only if this exact retirement still owns the old backend. Unlike start, stop
    /// may need a second attempt after a failed observation, never after acknowledgement.
    func mayStop(_ stop: Retirement) -> Bool {
        stop.scope == scope && stop.environment == environment && phase == .retiring(stop)
    }

    /// Preparation can happen while an old track safely continues. Only metadata/decoding work
    /// is permitted here; a new request replaces an older preparation, never the active lease.
    mutating func beginPreparation(backend: Backend, source: Source, loadGeneration: UInt64,
                                   in expected: Environment) throws -> Preparation {
        guard expected == environment else { throw Failure.staleEnvironment }
        guard !requiresExplicitRecovery else { throw Failure.explicitRecoveryRequired }
        guard source.permits(backend) else { throw Failure.incompatibleSource }
        guard newestLoadGeneration.map({ loadGeneration >= $0 }) ?? true else { throw Failure.staleLoadGeneration }
        switch phase {
        case .idle, .running: break
        case .starting, .retiring: throw Failure.wrongState
        }
        let ticket = Preparation(environment: environment, ticket: try issue(), backend: backend,
                                 source: source, loadGeneration: loadGeneration)
        pending = ticket
        newestLoadGeneration = loadGeneration
        prepared = false
        return ticket
    }

    mutating func acknowledgePrepared(_ ticket: Preparation) throws {
        try checkPreparation(ticket)
        guard !prepared else { throw Failure.wrongState }
        prepared = true
    }

    /// A failed or cancelled preparation must not alter a still-running track or its lease.
    mutating func abandonPreparation(_ ticket: Preparation) throws {
        try checkPreparation(ticket)
        pending = nil
        prepared = false
        // If a switch already began, the old output may have actually been stopped. Do not
        // silently undo retirement or resume it; require a fresh explicit action after the ack.
        if case .retiring = phase { recoveryReason = .explicitStop }
    }

    /// Called only after preparation succeeded. The lease is issued BEFORE native start, only
    /// when the old output has acknowledged retirement or no prior owner existed.
    mutating func admit(_ ticket: Preparation) throws -> Lease {
        try checkPreparation(ticket)
        guard !requiresExplicitRecovery else { throw Failure.explicitRecoveryRequired }
        guard prepared else { throw Failure.notPrepared }
        guard phase == .idle else { throw Failure.previousOwnerNotStopped }
        let lease = Lease(preparation: ticket, epoch: try issue())
        pending = nil
        prepared = false
        startDispatched = false
        phase = .starting(lease)
        return lease
    }

    mutating func acknowledgeStarted(_ lease: Lease) throws {
        guard ownsStarting(lease) else { throw Failure.staleLease }
        guard startDispatched else { throw Failure.wrongState }
        phase = .running(lease)
    }

    /// A switch is only authorized after the replacement source qualified and prepared. Even
    /// two different native-player loads require the adapter to fence the previous source epoch.
    /// The pending replacement cannot start until this exact retirement is acknowledged.
    mutating func beginSwitch(from lease: Lease, to ticket: Preparation) throws -> Retirement {
        guard acceptsPlaybackEvent(lease) else { throw Failure.staleLease }
        try checkPreparation(ticket)
        guard prepared else { throw Failure.notPrepared }
        return try retire(lease, reason: .switchBackend)
    }

    /// Natural queue end is a real event, not an automatic switch. Retire the exact owner and
    /// require an explicit new user action before another backend can start.
    mutating func finishNaturally(_ lease: Lease) throws -> Retirement {
        guard acceptsPlaybackEvent(lease) else { throw Failure.staleLease }
        let stop = try retire(lease, reason: .naturalEnd)
        requireRecovery(.naturalEnd)
        return stop
    }

    /// Mark a partially failed system start or backend fault. Old ownership is retained as a
    /// retirement obligation until actual quiescence. Never auto-fallback, seek or restart here.
    mutating func startingFailed(_ lease: Lease) throws -> Retirement {
        guard ownsStarting(lease) else { throw Failure.staleLease }
        let stop = try retire(lease, reason: .startFailed)
        requireRecovery(.startFailed)
        return stop
    }

    mutating func backendFailed(_ lease: Lease) throws -> Retirement {
        guard acceptsPlaybackEvent(lease) else { throw Failure.staleLease }
        let stop = try retire(lease, reason: .backendFailed)
        requireRecovery(.backendFailed)
        return stop
    }

    /// Apply a route/reset/explicit-stop event only for the current environment. New epoch
    /// invalidates all prior async preparations/events at once. If already retiring, a new stop
    /// command supersedes the old acknowledgement; re-observe actual quiescence in the new epoch.
    /// No new backend may start until exact stop acknowledgement and explicit recovery.
    mutating func invalidate(in expected: Environment, owner expectedOwner: Lease?, reason: Reason) throws -> Retirement? {
        guard expected == environment else { throw Failure.staleEnvironment }
        guard expectedOwner == owningLease else { throw Failure.staleLease }
        switch reason {
        case .explicitStop, .routeChanged, .mediaServicesLost, .mediaServicesReset: break
        case .switchBackend, .naturalEnd, .startFailed, .backendFailed, .stopFailed: throw Failure.wrongState
        }
        // Compute both serial allocations transactionally so overflow cannot leave a partial epoch.
        let (next, overflow) = serial.addingReportingOverflow(1)
        guard !overflow else { throw Failure.epochExhausted }
        let old = owningLease
        let (stopTicket, stopOverflow) = next.addingReportingOverflow(old == nil ? 0 : 1)
        guard !stopOverflow else { throw Failure.epochExhausted }
        serial = stopTicket
        environment = .init(scope: scope, epoch: next)
        requireRecovery(reason)
        guard let old else { phase = .idle; return nil }
        let stop = Retirement(scope: scope, ticket: stopTicket, owner: old, environment: environment, reason: reason)
        phase = .retiring(stop)
        return stop
    }

    /// A watchdog or failed stop can report failure, NOT synthesize success. Keep the retiring
    /// owner and reject any prospective replacement until an actual valid stop receipt arrives.
    mutating func stopFailed(_ stop: Retirement) throws {
        try checkRetirement(stop)
        requireRecovery(.stopFailed)
    }

    mutating func acknowledgeStopped(_ stop: Retirement, observed: StopObservation) throws {
        try checkRetirement(stop)
        guard observed.confirms(stop.owner.backend) else { throw Failure.incompleteStopObservation }
        startDispatched = false
        phase = .idle
    }

    /// Explicit new action after a prior stop/reset/failure; does not resume a track, seek or
    /// create a lease. A new qualifying preparation and admission are still required.
    mutating func authorizeRecovery(in expected: Environment) throws {
        guard expected == environment else { throw Failure.staleEnvironment }
        guard phase == .idle, requiresExplicitRecovery else { throw Failure.wrongState }
        recoveryReason = nil
    }

    private mutating func issue() throws -> UInt64 {
        guard serial < UInt64.max else { throw Failure.epochExhausted }
        serial += 1
        return serial
    }
    private func checkPreparation(_ ticket: Preparation) throws {
        guard ticket.environment == environment else { throw Failure.staleEnvironment }
        guard pending == ticket else { throw Failure.stalePreparation }
    }
    private func checkRetirement(_ stop: Retirement) throws {
        guard mayStop(stop) else {
            throw Failure.staleRetirement
        }
    }
    private mutating func retire(_ owner: Lease, reason: Reason) throws -> Retirement {
        let stop = Retirement(scope: scope, ticket: try issue(), owner: owner, environment: environment, reason: reason)
        phase = .retiring(stop)
        return stop
    }
    private mutating func requireRecovery(_ reason: Reason) {
        pending = nil
        prepared = false
        recoveryReason = reason
    }
}
