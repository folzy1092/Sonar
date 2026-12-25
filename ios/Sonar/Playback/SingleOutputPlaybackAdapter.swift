import AVFoundation
import Foundation

/// Real AVQueuePlayer bridge used for the ordinary native and room logical backends. Both may
/// reference the same physical pair, but the dispatcher allows only one logical owner. The
/// PlaybackEngine integration supplies exact prepared items and synchronous fencing hooks; it
/// must route ALL start/resume/item insertion and room sync work through the same authority.
/// No normal PlaybackEngine entry point calls this bridge yet.
@MainActor
final class SingleOutputNativeBackendCommands: SingleOutputBackendCommands {
    typealias Owner = SingleOutputOwnership
    typealias TrackIdentity = SingleOutputPlaybackAdapter.NativeTrackIdentity
    struct Binding {
        let player: AVQueuePlayer
        let item: AVPlayerItem
        let track: TrackIdentity
    }
    struct Hooks {
        /// Return the exact silently prepared native item and its stable queue/track identity.
        let prepared: @MainActor (Owner.Preparation, TrackIdentity) -> Binding?
        /// Synchronous install/start of precisely the bound item; no async resolution here.
        let start: @MainActor (Owner.Preparation, Owner.Lease, Binding) throws -> Void
        /// True only while this exact generation owns the bound native item (not merely equal ref).
        let isCurrent: @MainActor (Owner.Lease, Binding) -> Bool
        /// Invalidate previous native track callbacks before adopting the actual same-player
        /// gapless successor. No new output command may be performed here.
        let fenceGapless: @MainActor (Owner.Lease, Binding, Binding) throws -> Void
        /// Cancel/fence pending AVPlayer load, resume, Blend/room work before native stop.
        let fence: @MainActor (Owner.Retirement) throws -> Void
        /// Real control-plane observation; cannot be inferred merely from paused players.
        let pendingWorkFenced: @MainActor () -> Bool
        let roomSyncFenced: @MainActor () -> Bool
    }
    enum Failure: Error { case invalidBackend, staleCommand, invalidBinding }
    let backend: Owner.Backend
    private let first, second: AVQueuePlayer
    private let hooks: Hooks
    private var preparation: (Owner.Preparation, TrackIdentity, Binding?)?
    private var commandLease: Owner.Lease?
    private var binding: Binding?
    private var retirement: Owner.Retirement?

    init(backend: Owner.Backend, first: AVQueuePlayer, second: AVQueuePlayer, hooks: Hooks) throws {
        guard backend == .nativePlayer || backend == .room, first !== second else { throw Failure.invalidBackend }
        self.backend = backend; self.first = first; self.second = second; self.hooks = hooks
    }
    fileprivate func register(_ ticket: Owner.Preparation, track: TrackIdentity) {
        preparation = (ticket, track, nil)
    }
    fileprivate func cancelPreparation() { preparation = nil }
    private func supported(_ binding: Binding, track: TrackIdentity) -> Bool {
        (binding.player === first || binding.player === second) && binding.track == track
    }
    private func same(_ lhs: Binding, _ rhs: Binding) -> Bool {
        lhs.player === rhs.player && lhs.item === rhs.item && lhs.track == rhs.track
    }
    fileprivate func confirmPrepared(_ ticket: Owner.Preparation) throws {
        guard let current = preparation, current.0 == ticket,
              let candidate = hooks.prepared(ticket, current.1), supported(candidate, track: current.1) else {
            throw Failure.invalidBinding
        }
        if let old = current.2, !same(old, candidate) { throw Failure.invalidBinding }
        preparation = (ticket, current.1, candidate)
    }
    func hasPrepared(_ ticket: Owner.Preparation) -> Bool {
        guard ticket.backend == backend, let current = preparation, current.0 == ticket,
              let exact = current.2, let observed = hooks.prepared(ticket, current.1) else { return false }
        return same(exact, observed) && supported(observed, track: current.1)
    }
    func start(_ ticket: Owner.Preparation, lease: Owner.Lease) throws {
        // Record even a partial/failed post-dispatch start before invoking any fallible hook.
        guard commandLease == nil, lease.backend == backend else { throw Failure.staleCommand }
        commandLease = lease; binding = nil; retirement = nil
        guard hasPrepared(ticket), let exact = preparation?.2 else { throw Failure.invalidBinding }
        binding = exact; preparation = nil
        try hooks.start(ticket, lease, exact)
        guard acceptsCurrent(lease, exact) else { throw Failure.invalidBinding }
    }
    fileprivate func eventBinding(_ lease: Owner.Lease) -> Binding? {
        guard let binding, acceptsCurrent(lease, binding) else { return nil }
        return binding
    }
    fileprivate func acceptsCurrent(_ lease: Owner.Lease, _ candidate: Binding) -> Bool {
        guard commandLease == lease, let binding, same(binding, candidate),
              candidate.player.currentItem === candidate.item else { return false }
        return hooks.isCurrent(lease, candidate)
    }
    fileprivate func adoptGapless(_ lease: Owner.Lease, previous: Binding, next: Binding) throws -> Binding {
        guard commandLease == lease, let binding, same(binding, previous),
              previous.player === next.player, previous.item !== next.item,
              previous.track.queue == next.track.queue, next.track.generation > previous.track.generation,
              supported(next, track: next.track), next.player.currentItem === next.item else { throw Failure.staleCommand }
        // Old item is no longer the native currentItem at natural gapless boundary. Require a
        // dedicated control fence, never a permissive old callback. Verify new actual binding
        // after that fence before returning a fresh event token.
        try hooks.fenceGapless(lease, previous, next)
        guard next.player.currentItem === next.item, hooks.isCurrent(lease, next) else { throw Failure.invalidBinding }
        self.binding = next
        return next
    }
    func observeStart(_ lease: Owner.Lease) throws -> SingleOutputStartEvidence {
        guard let binding = eventBinding(lease) else { throw Failure.staleCommand }
        let state: SingleOutputStartEvidence.State
        if binding.item.status == .failed { state = .failed }
        else if binding.item.status == .readyToPlay, binding.player.timeControlStatus == .playing,
                binding.player.rate != 0 { state = .running }
        else { state = .pending }
        return .init(lease: lease, state: state)
    }

    func fenceAndStop(_ stop: Owner.Retirement) throws {
        guard commandLease == stop.owner, stop.owner.backend == backend else { throw Failure.staleCommand }
        retirement = stop
        // Even a throwing control fence gets a best-effort native stop. Its missing fence must
        // still prevent a successful receipt and therefore prevent a new backend from starting.
        defer { first.pause(); second.pause(); first.removeAllItems(); second.removeAllItems() }
        try hooks.fence(stop)
    }
    func observeStop(_ stop: Owner.Retirement) throws -> SingleOutputStopEvidence {
        guard retirement == stop, commandLease == stop.owner else { throw Failure.staleCommand }
        let facts = nativeFacts()
        let roomFenced = hooks.roomSyncFenced()
        let observation: Owner.StopObservation = backend == .room ? .room(facts, roomSyncFenced: roomFenced) : .native(facts)
        if facts.quiescent, backend != .room || roomFenced { commandLease = nil; binding = nil; retirement = nil }
        return .init(retirement: stop, observation: observation)
    }
    func observeUnownedOutput() throws -> Owner.StopObservation {
        let facts = nativeFacts(requireUnowned: true)
        return backend == .room ? .room(facts, roomSyncFenced: hooks.roomSyncFenced()) : .native(facts)
    }
    private func nativeFacts(requireUnowned: Bool = false) -> Owner.NativeStop {
        .init(activeItems: first.items().count, standbyItems: second.items().count,
              activeRateZero: first.rate == 0, standbyRateZero: second.rate == 0,
              pendingWorkFenced: hooks.pendingWorkFenced() && (!requireUnowned || commandLease == nil))
    }
}

/// Opt-in adapter for the concrete local Runner. Normal player backend selection is intentionally
/// not wired yet: platform parity, route/device evidence and an explicit deployment decision remain.
@MainActor
final class SingleOutputPlaybackAdapter {
    typealias Runner = SingleOutputQueueRunner
    typealias Owner = SingleOutputOwnership
    typealias Dispatcher = SingleOutputCommandDispatcher

    /// Stable app queue session identity, NOT the mutable per-track load token after promotion.
    /// A replacement queue/seek must use a new session generation issued by the app owner.
    struct QueueIdentity: Equatable, Sendable {
        let queueID: Int
        let generation: UInt64
    }
    struct NativeTrackIdentity: Equatable, Sendable {
        let queue: QueueIdentity
        let ref: String
        let generation: UInt64
    }
    struct PreparedNative: Equatable, Sendable {
        let track: NativeTrackIdentity
        fileprivate let ticket: Owner.Preparation
    }
    /// A native callback must retain this exact binding and pass the actual emitted item.
    /// Queue identity/track generation alone cannot authenticate a recycled AVPlayerItem.
    struct NativeEventToken {
        let owner: Owner.Lease
        fileprivate let binding: SingleOutputNativeBackendCommands.Binding
        var track: NativeTrackIdentity { binding.track }
    }
    struct PreparedGraph: Equatable, Sendable {
        let queue: QueueIdentity
        fileprivate let ticket: Owner.Preparation
        fileprivate let isSeek: Bool
        fileprivate let continuationEpoch: UInt64?
        fileprivate let environment: Owner.Environment
    }
    struct PlayIntent: Equatable, Sendable {
        fileprivate let scope: UUID
        let queue: QueueIdentity
        fileprivate let environment: Owner.Environment
        fileprivate let epoch: UInt64
    }
    /// A one-use grant minted by the explicit user Play event or a still-retained previous
    /// Play intent. It is not a boolean/enum supplied by a delayed playback callback.
    struct SeekPlayPermit: Equatable, Sendable {
        fileprivate let id: UUID
        fileprivate let scope: UUID
        fileprivate let queue: QueueIdentity
        fileprivate let environment: Owner.Environment
        fileprivate let ticket: Owner.Preparation
        fileprivate let intentEpoch: UInt64
    }
    /// A one-use preparation descriptor produced ONLY after explicit seek physically stops its
    /// exact old Runner and the dispatcher independently acknowledges that stop. Never playback permission.
    @MainActor
    final class SeekHandoff {
        let origin: Session
        let targetQueue: QueueIdentity
        let targetFrame: Int64
        let wasPaused: Bool
        let events: [Event]
        fileprivate let environment: Owner.Environment
        fileprivate let plan: Runner.SeekPlan
        fileprivate let continuationEpoch: UInt64?
        fileprivate init(origin: Session, targetQueue: QueueIdentity, plan: Runner.SeekPlan,
                         environment: Owner.Environment, events: [Event], continuationEpoch: UInt64?) {
            self.origin = origin; self.targetQueue = targetQueue; self.plan = plan
            targetFrame = plan.targetFrame; wasPaused = plan.wasPaused
            self.environment = environment; self.events = events; self.continuationEpoch = continuationEpoch
        }
    }
    struct Session: Equatable, Sendable {
        let queue: QueueIdentity
        let owner: Owner.Lease
    }
    struct TrackPosition: Equatable, Sendable {
        enum Evidence: Equatable, Sendable { case observedRenderFrame, conservativeFrozenLowerBound }
        let evidence: Evidence
        let ref: String
        let sourceGeneration: UInt64
        fileprivate let sourceLease: Runner.Lease
        let frame, durationFrames: Int64
        let sampleRate, rate: Double
        var seconds: Double { Double(frame) / sampleRate }
        var duration: Double { Double(durationFrames) / sampleRate }
    }
    struct Snapshot: Equatable, Sendable {
        enum Status: Equatable, Sendable { case waiting, running, paused, ended, failed }
        let session: Session
        let status: Status
        /// A live pause/resume can leave only a conservative lower bound until native reconciliation.
        let positionNeedsReconciliation: Bool
        /// Confirmed native timeline observation, explicit conservative frozen lower bound, or nil.
        /// No wall-clock interpolation, synthetic AVPlayerItem, or guessed seek is exposed.
        let position: TrackPosition?
    }
    enum Event: Equatable, Sendable {
        case promoted(ref: String, generation: UInt64), ended(ref: String, generation: UInt64), nextPreparationFailed
    }
    struct Update: Equatable {
        let snapshot: Snapshot
        let events: [Event]
        let stop: Dispatcher.StopOutcome?
    }
    enum Failure: Error, Equatable {
        case staleQueue, staleSession, wrongState, invalidPlan, invalidEvent, busy, audioSessionUnavailable, staleIntent
        case startFailed(Dispatcher.StopOutcome)
    }

    @MainActor
    private final class GraphCommands: SingleOutputBackendCommands {
        let backend: Owner.Backend = .persistentGraph
        struct Candidate {
            let token: PreparedGraph
            let runner: Runner
            let requests: [Runner.Request]
        }
        struct Active {
            let candidate: Candidate
            let session: Session
            let graphID: UUID?
            var index = 0
            var waitingAnchor: (generation: UInt64, frame: Int64)?
        }
        var pending: Candidate?
        var active: Active?
        private var stopped: (Owner.Retirement, Runner)?
        private var unconfirmedCancelled: Runner?
        #if DEBUG
        var rejectAfterClaimForTesting = false
        #endif

        func stage(_ candidate: Candidate) throws {
            guard unconfirmedCancelled == nil else { throw Failure.wrongState }
            cancelPrepared()
            guard unconfirmedCancelled == nil else { throw Failure.wrongState }
            pending = candidate
        }
        func cancelPrepared(_ token: PreparedGraph? = nil) {
            guard let p = pending, token == nil || token == p.token else { return }
            pending = nil
            p.runner.stop()
            if !p.runner.stopObservation.quiescent { unconfirmedCancelled = p.runner }
        }
        func hasPrepared(_ ticket: Owner.Preparation) -> Bool {
            guard let p = pending, p.token.ticket == ticket, p.runner.state == .prepared,
                  let first = p.requests.first, let logical = p.runner.position?.lease else { return false }
            return logical.source.ref == first.ref && logical.source.generation == first.generation
        }
        func start(_ ticket: Owner.Preparation, lease: Owner.Lease) throws {
            guard active == nil, let p = pending, p.token.ticket == ticket else { throw Failure.wrongState }
            let logical = p.runner.position?.lease
            // Capture the exact native instance before post-dispatch validation. If validation
            // fails, dispatcher still fences and observes this real dormant/partial graph.
            active = .init(candidate: p, session: .init(queue: p.token.queue, owner: lease), graphID: logical?.graph,
                           waitingAnchor: p.runner.position.map { ($0.lease.source.generation, $0.mediaFrame) })
            guard hasPrepared(ticket), logical != nil else { pending = nil; throw Failure.wrongState }
            pending = nil
            stopped = nil
            #if DEBUG
            if rejectAfterClaimForTesting { rejectAfterClaimForTesting = false; throw Failure.wrongState }
            #endif
            // Install ownership before invoking the actual Runner; if partial native start throws,
            // the dispatcher still knows which exact instance must be stopped.
            try p.runner.startPrepared()
        }
        func observeStart(_ lease: Owner.Lease) throws -> SingleOutputStartEvidence {
            guard let active, active.session.owner == lease else { throw Failure.staleSession }
            let r = active.candidate.runner
            let state: SingleOutputStartEvidence.State = r.state == .running && r.nativeStartConfirmed ? .running : .failed
            return .init(lease: lease, state: state)
        }
        func fenceAndStop(_ retirement: Owner.Retirement) throws {
            guard let a = active, a.session.owner == retirement.owner else { throw Failure.staleSession }
            // Terminal Runner stop invalidates its graph epoch, cancels all opens/decode/refill,
            // clears native schedules and stops both actual nodes/engine synchronously.
            a.candidate.runner.stop()
            stopped = (retirement, a.candidate.runner)
        }
        func observeStop(_ retirement: Owner.Retirement) throws -> SingleOutputStopEvidence {
            guard let stopped, stopped.0 == retirement else { throw Failure.staleSession }
            let facts = stopped.1.stopObservation
            if facts.quiescent, active?.session.owner == retirement.owner { active = nil }
            return .init(retirement: retirement, observation: .graph(facts))
        }
        func observeUnownedOutput() throws -> Owner.StopObservation {
            // Every concrete retained Runner must be quiescent; absent graph is not an invented
            // receipt for a former owner. A former Runner is retained until its stop is observed.
            if let cancelled = unconfirmedCancelled, cancelled.stopObservation.quiescent { unconfirmedCancelled = nil }
            let runners = [active?.candidate.runner, pending?.runner, stopped?.1, unconfirmedCancelled].compactMap { $0 }
            let facts = runners.map(\.stopObservation)
            return .graph(.init(engineStopped: facts.allSatisfy(\.engineStopped),
                                firstNodeStopped: facts.allSatisfy(\.firstNodeStopped),
                                secondNodeStopped: facts.allSatisfy(\.secondNodeStopped),
                                pendingSchedulesFenced: facts.allSatisfy(\.pendingSchedulesFenced)))
        }
    }

    private let store: DownloadStore
    private let native, room: SingleOutputNativeBackendCommands
    private let audioSessionReady: @MainActor (Owner.Environment, Owner.Backend) -> Bool
    private let graph: GraphCommands
    private let dispatcher: Dispatcher
    private let isQueueCurrent: @MainActor (QueueIdentity) -> Bool
    private var pendingNative: PreparedNative?
    private var stepping: Session?
    private var seeking: Session?
    private var pendingSeek: SeekHandoff?
    private let intentScope = UUID()
    private var intentEpoch: UInt64 = 0
    private var intentExhausted = false
    private var currentPlayIntent: PlayIntent?
    private var issuedSeekPermit: SeekPlayPermit?
    private(set) var snapshot: Snapshot?
    var onUpdate: (@MainActor (Update) -> Void)?
    var owner: Owner.Lease? { dispatcher.owner }
    var phase: Owner.Phase { dispatcher.phase }
    var environment: Owner.Environment { dispatcher.environment }
    var recoveryReason: Owner.Reason? { dispatcher.recoveryReason }

    init(store: DownloadStore, native: SingleOutputNativeBackendCommands, room: SingleOutputNativeBackendCommands,
         isQueueCurrent: @escaping @MainActor (QueueIdentity) -> Bool,
         audioSessionReady: @escaping @MainActor (Owner.Environment, Owner.Backend) -> Bool) throws {
        self.store = store; self.native = native; self.room = room
        self.isQueueCurrent = isQueueCurrent; self.audioSessionReady = audioSessionReady
        let graph = GraphCommands()
        self.graph = graph
        dispatcher = try Dispatcher(native: native, graph: graph, room: room)
    }
    private func nativeCommands(_ backend: Owner.Backend) throws -> SingleOutputNativeBackendCommands {
        switch backend {
        case .nativePlayer: native
        case .room: room
        case .persistentGraph: throw Failure.invalidPlan
        }
    }
    private func clearNativePreparation() {
        pendingNative = nil
        native.cancelPreparation(); room.cancelPreparation()
    }
    private func requireAudioSession(_ backend: Owner.Backend) throws {
        guard audioSessionReady(environment, backend) else { throw Failure.audioSessionUnavailable }
    }

    /// Native/room admission uses the SAME monotonic stable queue generation as graph admission;
    /// per-track generation belongs to NativeTrackIdentity, not the backend admission counter.
    func prepareNative(backend: Owner.Backend, source: Owner.Source, track: NativeTrackIdentity,
                       in expected: Owner.Environment) throws -> PreparedNative {
        guard backend != .persistentGraph, isQueueCurrent(track.queue), !track.ref.isEmpty else { throw Failure.staleQueue }
        let ticket = try dispatcher.beginPreparation(backend: backend, source: source, loadGeneration: track.queue.generation, in: expected)
        pendingSeek = nil
        revokeIntent()
        graph.cancelPrepared()
        clearNativePreparation()
        let prepared = PreparedNative(track: track, ticket: ticket)
        try nativeCommands(backend).register(ticket, track: track)
        pendingNative = prepared
        return prepared
    }
    func acknowledgeNativePrepared(_ token: PreparedNative) throws {
        guard pendingNative == token, isQueueCurrent(token.track.queue) else { throw Failure.staleQueue }
        try nativeCommands(token.ticket.backend).confirmPrepared(token.ticket)
        try dispatcher.acknowledgePrepared(token.ticket)
    }
    func abandonNativePreparation(_ token: PreparedNative) throws {
        guard pendingNative == token else { throw Failure.staleQueue }
        try dispatcher.abandonPreparation(token.ticket)
        clearNativePreparation()
    }
    func startNative(_ token: PreparedNative) throws -> (Dispatcher.StartOutcome, NativeEventToken?) {
        guard pendingNative == token, isQueueCurrent(token.track.queue) else { throw Failure.staleQueue }
        try requireAudioSession(token.ticket.backend)
        let bridge = try nativeCommands(token.ticket.backend)
        let result = try dispatcher.startPrepared(token.ticket)
        pendingNative = nil
        switch result {
        case let .pending(lease), let .running(lease):
            guard let binding = bridge.eventBinding(lease), binding.track == token.track else { throw Failure.staleSession }
            return (result, .init(owner: lease, binding: binding))
        case let .failed(_, stop): reconcileStop(stop); return (result, nil)
        }
    }
    func refreshNativeStart(_ token: NativeEventToken, item: AVPlayerItem) throws -> Dispatcher.StartOutcome {
        guard isQueueCurrent(token.track.queue), item === token.binding.item,
              try nativeCommands(token.owner.backend).acceptsCurrent(token.owner, token.binding) else { throw Failure.staleSession }
        try requireAudioSession(token.owner.backend)
        return try dispatcher.refreshStart(token.owner)
    }
    /// Every emitted native/room callback must pass actual object identity and the binding fence.
    func acceptsNativeEvent(_ token: NativeEventToken, item: AVPlayerItem) -> Bool {
        guard token.owner.backend != .persistentGraph, isQueueCurrent(token.track.queue),
              audioSessionReady(environment, token.owner.backend), dispatcher.acceptsPlaybackEvent(token.owner),
              item === token.binding.item, let bridge = try? nativeCommands(token.owner.backend) else { return false }
        return bridge.acceptsCurrent(token.owner, token.binding)
    }
    /// Only actual same-physical-player gapless adoption can replace a binding under the same
    /// backend lease. Previous callbacks become stale even when queue/ref did not change.
    func adoptNativeGapless(_ token: NativeEventToken, next: SingleOutputNativeBackendCommands.Binding) throws -> NativeEventToken {
        guard token.owner.backend != .persistentGraph, dispatcher.acceptsPlaybackEvent(token.owner),
              isQueueCurrent(token.track.queue), next.track.queue == token.track.queue else { throw Failure.staleSession }
        try requireAudioSession(token.owner.backend)
        let bridge = try nativeCommands(token.owner.backend)
        let bound = try bridge.adoptGapless(token.owner, previous: token.binding, next: next)
        return .init(owner: token.owner, binding: bound)
    }
    /// Bare lease accessor is intentionally GRAPH ONLY. Native/room must use the exact event token.
    func acceptsPlaybackEvent(_ lease: Owner.Lease) -> Bool {
        guard lease.backend == .persistentGraph, dispatcher.acceptsPlaybackEvent(lease),
              audioSessionReady(environment, lease.backend), let a = graph.active else { return false }
        return a.session.owner == lease && seeking != a.session && isQueueCurrent(a.session.queue)
    }

    /// Prepare actual DownloadStore-authorized sources, but stage only silent decoded PCM.
    /// The caller must pass the current stable queue identity after every asynchronous boundary.
    func prepareGraph(_ queue: QueueIdentity, requests: [Runner.Request], outputDiagnostics: Bool = false) async throws -> PreparedGraph {
        guard isQueueCurrent(queue) else { throw Failure.staleQueue }
        guard !requests.isEmpty, Set(requests.map(\.generation)).count == requests.count else { throw Failure.invalidPlan }
        let ticket = try dispatcher.beginPreparation(backend: .persistentGraph, source: .eligibleLocal,
                                                     loadGeneration: queue.generation, in: environment)
        pendingSeek = nil
        revokeIntent()
        clearNativePreparation()
        let token = PreparedGraph(queue: queue, ticket: ticket, isSeek: false, continuationEpoch: nil, environment: environment)
        graph.cancelPrepared()
        do {
            let runner = try Runner(store: store)
            #if DEBUG
            if offlineNext { offlineNext = false; try runner.enableOfflineRendering() }
            #endif
            if outputDiagnostics { try runner.enableOutputDiagnostics(routeEpoch: environment.epoch) }
            try graph.stage(.init(token: token, runner: runner, requests: requests))
            try await runner.prepare(requests)
            try Task.checkCancellation()
            guard graph.pending?.token == token, graph.pending?.runner === runner, isQueueCurrent(queue) else { throw Failure.staleQueue }
            try dispatcher.acknowledgePrepared(ticket)
            return token
        } catch {
            graph.cancelPrepared(token)
            try? dispatcher.abandonPreparation(ticket) // stale ticket cannot abandon a newer owner/preparation
            throw error
        }
    }
    func cancelGraphPreparation(_ token: PreparedGraph) throws {
        try dispatcher.abandonPreparation(token.ticket)
        graph.cancelPrepared(token)
    }
    func stopForGraphSwitch(from lease: Owner.Lease, to token: PreparedGraph) throws -> Dispatcher.StopOutcome {
        guard isQueueCurrent(token.queue), graph.pending?.token == token else { throw Failure.staleQueue }
        try requireAudioSession(.persistentGraph)
        let result = try dispatcher.stopForSwitch(from: lease, to: token.ticket)
        reconcileStop(result)
        return result
    }
    func stopForNativeSwitch(from lease: Owner.Lease, to token: PreparedNative) throws -> Dispatcher.StopOutcome {
        guard pendingNative == token, isQueueCurrent(token.track.queue) else { throw Failure.staleQueue }
        try requireAudioSession(token.ticket.backend)
        let result = try dispatcher.stopForSwitch(from: lease, to: token.ticket)
        reconcileStop(result)
        return result
    }
    /// This is the only production-style start of a Runner in this adapter. Dispatcher validates
    /// all backend stop observations before calling actual synchronous startPrepared().
    func startGraph(_ token: PreparedGraph) throws -> Session {
        guard !token.isSeek else { throw Failure.wrongState }
        return try startGraphCommit(token)
    }
    /// Explicit user Play/Pause actions only. Pause always revokes even if actual native pause
    /// later fails; the user no longer intends automatic continuation after a seek.
    func recordUserPlay(_ queue: QueueIdentity) throws -> PlayIntent {
        guard isQueueCurrent(queue) else { throw Failure.staleQueue }
        revokeIntent()
        guard !intentExhausted else { throw Failure.staleIntent }
        let stamp = PlayIntent(scope: intentScope, queue: queue, environment: environment, epoch: intentEpoch)
        currentPlayIntent = stamp
        return stamp
    }
    func recordUserPause(_ queue: QueueIdentity) throws {
        guard isQueueCurrent(queue) else { throw Failure.staleQueue }
        revokeIntent()
    }
    private func revokeIntent() {
        currentPlayIntent = nil; issuedSeekPermit = nil
        if intentEpoch == UInt64.max { intentExhausted = true }
        else { intentEpoch += 1 }
    }
    private func checkSeekTarget(_ token: PreparedGraph) throws {
        guard token.isSeek, token.environment == environment, isQueueCurrent(token.queue),
              graph.pending?.token == token, !intentExhausted else { throw Failure.staleIntent }
    }
    private func mintSeekPermit(_ token: PreparedGraph) -> SeekPlayPermit {
        let permit = SeekPlayPermit(id: UUID(), scope: intentScope, queue: token.queue, environment: environment,
                                    ticket: token.ticket, intentEpoch: intentEpoch)
        issuedSeekPermit = permit
        return permit
    }
    /// Only call from the NEW explicit Play action for this exact prepared seek target.
    func explicitPlayPermitForSeek(_ token: PreparedGraph) throws -> SeekPlayPermit {
        try checkSeekTarget(token)
        _ = try recordUserPlay(token.queue)
        return mintSeekPermit(token)
    }
    /// Continuation is available only if the previous Play intent survived the exact seek and
    /// no pause, route change, queue replacement or newer intent revoked its captured epoch.
    func retainedPlayPermitForSeek(_ token: PreparedGraph) throws -> SeekPlayPermit {
        try checkSeekTarget(token)
        guard token.continuationEpoch == intentEpoch else { throw Failure.staleIntent }
        return mintSeekPermit(token)
    }
    func startSeekGraph(_ token: PreparedGraph, permit: SeekPlayPermit) throws -> Session {
        try checkSeekTarget(token)
        guard issuedSeekPermit == permit, permit.scope == intentScope, permit.queue == token.queue,
              permit.environment == environment, permit.ticket == token.ticket,
              permit.intentEpoch == intentEpoch else { throw Failure.staleIntent }
        try requireAudioSession(.persistentGraph)
        issuedSeekPermit = nil // one-shot even if actual start fails
        do {
            let session = try startGraphCommit(token)
            currentPlayIntent = .init(scope: intentScope, queue: token.queue, environment: environment, epoch: intentEpoch)
            return session
        } catch { revokeIntent(); throw error }
    }
    private func startGraphCommit(_ token: PreparedGraph) throws -> Session {
        guard token.environment == environment, isQueueCurrent(token.queue), graph.pending?.token == token else { throw Failure.staleQueue }
        try requireAudioSession(.persistentGraph)
        let result = try dispatcher.startPrepared(token.ticket)
        if case let .failed(_, stop) = result {
            reconcileStop(stop)
            throw Failure.startFailed(stop)
        }
        guard case let .running(lease) = result, let a = graph.active,
              a.session.owner == lease, a.session.queue == token.queue else { throw Failure.wrongState }
        snapshot = .init(session: a.session, status: .waiting,
                         positionNeedsReconciliation: a.candidate.runner.positionNeedsReconciliation, position: nil)
        return a.session
    }

    private func checkedActive(_ session: Session) throws -> GraphCommands.Active {
        guard let a = graph.active, a.session == session, dispatcher.acceptsPlaybackEvent(session.owner) else { throw Failure.staleSession }
        guard isQueueCurrent(session.queue) else {
            // App replaced the queue without a matching output stop. This is still the exact old
            // session, so fail closed and physically retire it; never stop a newer owner.
            _ = try invalidate(in: environment, owner: session.owner, reason: .explicitStop)
            throw Failure.staleQueue
        }
        try requireAudioSession(.persistentGraph)
        return a
    }
    private func position(_ p: Runner.Position?, in active: GraphCommands.Active, evidence: TrackPosition.Evidence) -> TrackPosition? {
        guard let p, active.candidate.requests.indices.contains(active.index) else { return nil }
        let expected = active.candidate.requests[active.index]
        let source = p.lease.source
        guard p.lease.graph == active.graphID, source.ref == expected.ref,
              source.generation == expected.generation, source.sampleRate > 0 else { return nil }
        return .init(evidence: evidence, ref: source.ref, sourceGeneration: source.generation, sourceLease: p.lease, frame: p.mediaFrame,
                     durationFrames: source.frames, sampleRate: source.sampleRate, rate: p.rate)
    }
    private func reconcile(_ raw: [Runner.Event], active: inout GraphCommands.Active) throws -> [Event] {
        var result: [Event] = []
        for event in raw {
            switch event {
            case let .promoted(lease):
                let next = active.index + 1
                guard lease.graph == active.graphID, active.candidate.requests.indices.contains(next),
                      active.candidate.requests[next].ref == lease.source.ref,
                      active.candidate.requests[next].generation == lease.source.generation else { throw Failure.invalidEvent }
                active.index = next
                result.append(.promoted(ref: lease.source.ref, generation: lease.source.generation))
            case let .ended(lease):
                guard lease.graph == active.graphID, active.candidate.requests.indices.contains(active.index),
                      active.candidate.requests[active.index].ref == lease.source.ref,
                      active.candidate.requests[active.index].generation == lease.source.generation else { throw Failure.invalidEvent }
                result.append(.ended(ref: lease.source.ref, generation: lease.source.generation))
            case .nextPreparationFailed: result.append(.nextPreparationFailed)
            }
        }
        return result
    }

    /// Run one native-clock observation/refill from the caller's control loop. Never run from an
    /// audio callback. Only one step may be in flight, and after await the exact queue+owner+Runner
    /// must still match. No cached timeline is described as fresh when the graph clock is absent.
    func stepGraph(_ session: Session) async throws -> Update {
        let a = try checkedActive(session)
        guard a.candidate.runner.state == .running else { throw Failure.wrongState }
        guard stepping == nil else { throw Failure.busy }
        stepping = session
        defer { if stepping == session { stepping = nil } }
        let runner = a.candidate.runner
        let raw: [Runner.Event]
        let failed: Bool
        do { raw = try await runner.step(); failed = false }
        catch { raw = runner.eventsBeforeFailure; failed = true }
        return try publish(session, runner: runner, raw: raw, failed: failed)
    }

    /// User pause/resume preserve actual graph ownership and schedules. The parent control loop
    /// must stop admitting periodic steps before a pause; a busy refill returns explicit busy,
    /// never fabricates a pause or seek. No new backend/owner is created on resume.
    func pauseGraph(_ session: Session) async throws -> Update {
        let a = try checkedActive(session)
        let runner = a.candidate.runner
        guard runner.state == .running else { throw Failure.wrongState }
        try recordUserPause(session.queue)
        guard stepping == nil else { throw Failure.busy }
        stepping = session
        defer { if stepping == session { stepping = nil } }
        let raw: [Runner.Event]
        do { raw = try await runner.pause() }
        catch {
            _ = try checkedActive(session)
            if runner.state != .failed { throw error } // e.g. native clock unavailable BEFORE any pause
            return try publish(session, runner: runner, raw: runner.eventsBeforeFailure, failed: true)
        }
        return try publish(session, runner: runner, raw: raw, failed: false)
    }

    func resumeGraph(_ session: Session) throws -> Update {
        let a = try checkedActive(session)
        let runner = a.candidate.runner
        guard runner.isPaused else { throw Failure.wrongState }
        guard stepping == nil else { throw Failure.busy }
        try requireAudioSession(.persistentGraph)
        _ = try recordUserPlay(session.queue)
        var resumed = a
        resumed.waitingAnchor = runner.position.map { ($0.lease.source.generation, $0.mediaFrame) }
        graph.active = resumed
        do { try runner.resume() }
        catch {
            if runner.state != .failed { throw error }
            return try publish(session, runner: runner, raw: runner.eventsBeforeFailure, failed: true)
        }
        return try publish(session, runner: runner, raw: [], failed: false)
    }

    /// EXPLICIT user seek only. The caller must pass the exact observed track position/lease,
    /// keep the old app queue identity until this command returns and issue a new queue session
    /// generation for the replacement. No automatic recovery path calls this method.
    func stopForExplicitSeek(_ session: Session, expected: TrackPosition, to frame: Int64,
                             targetQueue: QueueIdentity, sourceGeneration: UInt64,
                             playIntent: PlayIntent?) async throws -> SeekHandoff {
        let a = try checkedActive(session)
        let runner = a.candidate.runner
        guard stepping == nil, seeking == nil else { throw Failure.busy }
        guard runner.position?.lease == expected.sourceLease,
              expected.sourceLease.graph == a.graphID, targetQueue.generation > session.queue.generation,
              sourceGeneration > (runner.maximumQueuedSourceGeneration ?? expected.sourceGeneration),
              (0..<expected.durationFrames).contains(frame) else { throw Failure.staleSession }
        let wasPaused = runner.isPaused
        let retained = !wasPaused && playIntent != nil && playIntent == currentPlayIntent &&
            playIntent?.scope == intentScope && playIntent?.queue == session.queue &&
            playIntent?.environment == environment && playIntent?.epoch == intentEpoch ? playIntent : nil
        stepping = session; seeking = session
        defer {
            if stepping == session { stepping = nil }
            if seeking == session { seeking = nil }
        }
        let plan: Runner.SeekPlan
        do {
            // Actual native graph stop only after Runner re-validates the same active track lease
            // at its serialized boundary. No new backend can start: dispatcher still owns this one.
            plan = try await runner.stopForSeek(to: frame, expected: expected.sourceLease, generation: sourceGeneration)
        } catch {
            _ = try checkedActive(session)
            if runner.state == .failed || runner.state == .ended {
                _ = try publish(session, runner: runner, raw: runner.eventsBeforeFailure, failed: runner.state == .failed)
            }
            throw error
        }
        var current = try checkedActive(session)
        guard current.candidate.runner === runner else { throw Failure.staleSession }
        guard plan.origin == expected.sourceLease, plan.targetFrame == frame, plan.wasPaused == wasPaused,
              plan.oldStop.quiescent, plan.requests.first?.ref == expected.ref,
              plan.requests.first?.generation == sourceGeneration,
              Set(plan.requests.map(\.generation)).count == plan.requests.count else {
            let stop = try dispatcher.failBackend(session.owner); reconcileStop(stop)
            throw Failure.invalidEvent
        }
        let events: [Event]
        do { events = try reconcile(plan.precedingEvents, active: &current) }
        catch { let stop = try dispatcher.failBackend(session.owner); reconcileStop(stop); throw error }
        graph.active = current
        // The Runner has physically stopped for the explicit seek; dispatcher sends a terminal
        // idempotent stop to that exact instance and independently reads actual quiescence.
        let stillRetained = retained != nil && retained == currentPlayIntent && retained?.epoch == intentEpoch && !intentExhausted
        guard let stop = try dispatcher.invalidate(in: environment, owner: session.owner, reason: .explicitStop),
              case .confirmed = stop else { revokeIntent(); throw Failure.wrongState }
        reconcileStop(stop)
        graph.cancelPrepared(); clearNativePreparation(); pendingSeek = nil
        currentPlayIntent = nil; issuedSeekPermit = nil
        if !stillRetained { revokeIntent() }
        let handoff = SeekHandoff(origin: session, targetQueue: targetQueue, plan: plan,
                                  environment: environment, events: events,
                                  continuationEpoch: stillRetained ? intentEpoch : nil)
        pendingSeek = handoff
        return handoff
    }

    /// One-use explicit seek rebuild. New app queue session must now be current. This method
    /// authorizes only silent preparation, even when the previous item was playing.
    func prepareExplicitSeek(_ handoff: SeekHandoff, outputDiagnostics: Bool = false) async throws -> PreparedGraph {
        guard pendingSeek === handoff, handoff.environment == environment, owner == nil,
              isQueueCurrent(handoff.targetQueue), recoveryReason == .explicitStop,
              Set(handoff.plan.requests.map(\.generation)).count == handoff.plan.requests.count else { throw Failure.staleQueue }
        try dispatcher.authorizeRecovery(in: handoff.environment)
        let ticket = try dispatcher.beginPreparation(backend: .persistentGraph, source: .eligibleLocal,
                                                     loadGeneration: handoff.targetQueue.generation, in: environment)
        pendingSeek = nil
        let token = PreparedGraph(queue: handoff.targetQueue, ticket: ticket, isSeek: true,
                                  continuationEpoch: handoff.continuationEpoch, environment: environment)
        graph.cancelPrepared()
        do {
            let runner = try Runner(store: store)
            #if DEBUG
            if offlineNext { offlineNext = false; try runner.enableOfflineRendering() }
            #endif
            if outputDiagnostics { try runner.enableOutputDiagnostics(routeEpoch: environment.epoch) }
            try graph.stage(.init(token: token, runner: runner, requests: handoff.plan.requests))
            try await runner.prepare(handoff.plan)
            try Task.checkCancellation()
            guard graph.pending?.token == token, graph.pending?.runner === runner,
                  isQueueCurrent(token.queue) else { throw Failure.staleQueue }
            try dispatcher.acknowledgePrepared(ticket)
            return token
        } catch {
            graph.cancelPrepared(token)
            try? dispatcher.abandonPreparation(ticket)
            throw error
        }
    }

    /// Numeric common-mixer report only, opt-in. Diagnostic read has NO transport mutation;
    /// reject stale ownership instead of stopping/starting/seeking from a marker/export.
    func outputDiagnostics(_ session: Session, maxBlocks: Int = 256) throws -> SingleOutputMixerReport {
        guard let a = graph.active, a.session == session, acceptsPlaybackEvent(session.owner) else { throw Failure.staleSession }
        return a.candidate.runner.outputDiagnostics(maxBlocks: maxBlocks)
    }

    private func publish(_ session: Session, runner: Runner, raw: [Runner.Event], failed: Bool) throws -> Update {
        var current = try checkedActive(session)
        guard current.candidate.runner === runner else { throw Failure.staleSession }
        let events: [Event]
        do { events = try reconcile(raw, active: &current) }
        catch {
            let stop = try dispatcher.failBackend(session.owner)
            reconcileStop(stop)
            throw error
        }
        graph.active = current
        let terminal = runner.state == .ended || failed
        let uncertain = runner.positionNeedsReconciliation
        let observed: TrackPosition?
        if !failed, runner.lastStepClockObserved, !uncertain {
            observed = position(runner.position, in: current, evidence: .observedRenderFrame)
        } else if !failed, runner.isPaused, uncertain {
            observed = position(runner.position, in: current, evidence: .conservativeFrozenLowerBound)
        } else { observed = nil }
        var state: Snapshot.Status = failed ? .failed : runner.state == .ended ? .ended : runner.isPaused ? .paused : .running
        var positionToPublish = observed
        if state == .running, let anchor = current.waitingAnchor {
            if let observed, observed.evidence == .observedRenderFrame,
               observed.sourceGeneration != anchor.generation || observed.frame > anchor.frame {
                current.waitingAnchor = nil
                graph.active = current
            } else { state = .waiting; positionToPublish = nil }
        }
        let next = Snapshot(session: session, status: state, positionNeedsReconciliation: uncertain, position: positionToPublish)
        let stop: Dispatcher.StopOutcome?
        if terminal {
            let terminalStop: Dispatcher.StopOutcome
            if failed { terminalStop = try dispatcher.failBackend(session.owner) }
            else { terminalStop = try dispatcher.finishNaturally(session.owner) }
            stop = terminalStop
            reconcileStop(terminalStop)
        } else { stop = nil }
        snapshot = next
        let update = Update(snapshot: next, events: events, stop: stop)
        onUpdate?(update) // control side, once, only after exact event/owner validation
        return update
    }

    /// Invalidation applies only for the exact environment and owner. No queue or audio work is
    /// touched on rejected stale route/reset callbacks. A valid stop cancels silent graph staging.
    func invalidate(in expected: Owner.Environment, owner lease: Owner.Lease?, reason: Owner.Reason) throws -> Dispatcher.StopOutcome? {
        let result = try dispatcher.invalidate(in: expected, owner: lease, reason: reason)
        pendingSeek = nil
        revokeIntent()
        clearNativePreparation()
        graph.cancelPrepared()
        snapshot = nil
        if let result { reconcileStop(result) }
        return result
    }
    func refreshStop(_ retirement: Owner.Retirement) throws -> Dispatcher.StopOutcome {
        let result = try dispatcher.refreshStop(retirement); reconcileStop(result); return result
    }
    func retryStop(_ retirement: Owner.Retirement) throws -> Dispatcher.StopOutcome {
        let result = try dispatcher.retryStop(retirement); reconcileStop(result); return result
    }
    func stopTimedOut(_ retirement: Owner.Retirement) throws -> Dispatcher.StopOutcome {
        let result = try dispatcher.stopTimedOut(retirement); reconcileStop(result); return result
    }
    func authorizeRecovery(in expected: Owner.Environment) throws { try dispatcher.authorizeRecovery(in: expected) }
    private func reconcileStop(_ stop: Dispatcher.StopOutcome) {
        let retirement: Owner.Retirement
        switch stop {
        case let .failed(value): retirement = value; graph.cancelPrepared(); clearNativePreparation(); revokeIntent()
        case let .pending(value), let .confirmed(value): retirement = value
        }
        // A stopped/superseded old refill may still be unwinding its cancelled decode task.
        // It cannot block a new owner's refill or clear its in-flight marker on return.
        if stepping?.owner == retirement.owner { stepping = nil }
        if seeking?.owner == retirement.owner { seeking = nil }
        // Clear obsolete running UI immediately; terminal stepGraph emits its explicit snapshot
        // after reconciling actual events and stop observation.
        snapshot = nil
    }

    #if DEBUG
    private var offlineNext = false
    func rejectGraphAfterClaimForTesting() { graph.rejectAfterClaimForTesting = true }
    func enableOfflineRenderingForNextPreparation() { offlineNext = true }
    func renderOffline(_ session: Session, frames: AVAudioFrameCount) throws -> AVAudioPCMBuffer {
        try checkedActive(session).candidate.runner.renderOffline(frames: frames)
    }
    func waitForPreparation(_ session: Session) async throws {
        let a = try checkedActive(session)
        try await a.candidate.runner.waitForPreparation()
        _ = try checkedActive(session)
    }
    func graphIdentity(_ session: Session) throws -> Runner.Identity { try checkedActive(session).candidate.runner.identity }
    func graphNativeOutputActive(_ session: Session) throws -> Bool { try checkedActive(session).candidate.runner.nativeOutputActive }
    #endif
}
