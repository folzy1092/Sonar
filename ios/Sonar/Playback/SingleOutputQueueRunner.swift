import AVFoundation
import Foundation

/// Serialized control actor for an authorized local, fixed 1x queue. The native graph owns its
/// clock, and source actors own decode/DSP. Never initialize this alongside the ordinary player.
/// Entry points are deliberately independent of PlaybackEngine until ownership/parity are proven.
@MainActor
final class SingleOutputQueueRunner {
    typealias Lease = SingleOutputQueueTimeline.Lease
    typealias Position = SingleOutputQueueTimeline.Position
    typealias Identity = SingleOutputPersistentGraph.Identity
    typealias Feed = SingleOutputSourceFeed
    typealias Requirements = Feed.Requirements

    struct Request: Sendable {
        let ref: String
        let generation: UInt64
        let requirements: Requirements
        let parameters: AudioTapParams.Values
        let leveler: Bool
        /// Explicit source-local fade length to the NEXT track, in canonical frames.
        let overlapToNext: Int64
    }
    enum Failure: Error, Equatable {
        case wrongState, unsupportedPlan, staleWork, sourceEndedEarly, underflow, preparationFailed, clockUnavailable
        case invalidSeek, stopNotConfirmed, seekPlanConsumed, commandBusy, pausedOwnerUncertain
    }
    enum State: Equatable { case idle, preparing, prepared, running, paused, ended, stopped, failed }
    enum Event: Equatable {
        case promoted(Lease), ended(Lease), nextPreparationFailed
    }
    private struct Slot {
        let request: Request
        let feed: Feed
        let lease: Lease
        let start: Int64
        let mediaStart: Int64
        let overlapToNext: Int64 // effective only for this graph; the request retains its original setting
        var sealed = false
        var preparedEOF = false
        var held: [SingleOutputPCMChunk] = [] // a bounded decoded block not yet submitted
        var end: Int64 { start + lease.source.frames - mediaStart }
    }
    private struct Pending {
        var slot: Slot
        var prefix: [SingleOutputPCMChunk]
        var dryTail: [SingleOutputPCMChunk]? = nil
    }

    /// One-use, explicit user seek handoff. Created only after the old native graph
    /// reports quiescence. It authorizes preparation of a fresh graph, NOT playback.
    /// A paused seek remains prepared until the owning caller explicitly resumes it.
    @MainActor
    final class SeekPlan {
        let origin: Lease
        let targetFrame: Int64
        let requests: [Request]
        let wasPaused: Bool
        let oldStop: SingleOutputOwnership.GraphStop
        let precedingEvents: [Event]
        private var consumed = false

        fileprivate init(origin: Lease, targetFrame: Int64, requests: [Request], wasPaused: Bool,
                         oldStop: SingleOutputOwnership.GraphStop, precedingEvents: [Event]) {
            self.origin = origin; self.targetFrame = targetFrame; self.requests = requests
            self.wasPaused = wasPaused; self.oldStop = oldStop; self.precedingEvents = precedingEvents
        }
        fileprivate func claim() throws {
            guard oldStop.quiescent else { throw Failure.stopNotConfirmed }
            guard !consumed else { throw Failure.seekPlanConsumed }
            consumed = true
        }
    }

    // At most one bounded prefix per slot, not the entire overlap/track. The native graph itself
    // additionally caps the absolute scheduling horizon to 65,536 frames per node.
    static let targetLookahead: Int64 = 49_152
    static let prefixFrames = SingleOutputGraphCoordinator.minimumStreamingPrefix
    // Reserve enough clock lead to still submit A at full gain if B fails before admission.
    static let admissionLead: Int64 = 16_384
    static let maximumOverlap: Int64 = 10 * 48_000

    private let store: DownloadStore
    private let graph: SingleOutputGraphCoordinator
    private var queue: [Request] = []
    // High-water mark includes retired and rejected request generations, not just the
    // audible source. A seek may not relabel itself with a future/previous queue generation.
    private(set) var maximumQueuedSourceGeneration: UInt64?
    private var active: Slot?
    private var incoming: Slot?
    private var pending: Pending?
    private var openTask: Task<Feed, any Error>?
    private var opening = false
    private var prefixTask: Task<[SingleOutputPCMChunk], any Error>?
    private var prepared: (feed: Feed, request: Request)?
    private var preparationFailed = false
    private var epoch = UUID()
    private var busy = false
    private var commandPending = false
    private var transitionCommitted = false
    private var pendingControlEvents: [Event] = []
    /// An unavailable successor never silently destroys the rest of the user's queue.
    /// The owner may explicitly recover or select it; this runner will not auto-seek/restart.
    private(set) var remainingRequestsAfterFailure: [Request] = []
    private(set) var lastStepClockObserved = false
    private let monotonic = ContinuousClock()
    private var lastMeasuredCursor: Int64?
    private var lastMeasuredAdvance: ContinuousClock.Instant?
    private var offlineTestClock = false
    private static let maximumUnknownClock: Duration = .seconds(2)
    private static let maximumCommandWait: Duration = .seconds(2)
    private(set) var state: State = .idle
    /// Genuine graph events observed before a later terminal refill fault; caller can reconcile them.
    private(set) var eventsBeforeFailure: [Event] = []
    var position: Position? { graph.position }
    var identity: Identity { graph.identity }
    var isRunning: Bool { graph.isRunning }
    var nativeStartConfirmed: Bool { graph.nativeStartConfirmed }
    var nativeOutputActive: Bool { graph.nativeOutputActive }
    var stopObservation: SingleOutputOwnership.GraphStop { graph.stopObservation }
    var queuedRequests: [Request] { queue.isEmpty ? remainingRequestsAfterFailure : queue }
    var isPaused: Bool { state == .paused && graph.isPaused }
    /// Position is only a conservative lower bound until actual live resume clock reconciliation.
    var positionNeedsReconciliation: Bool { graph.positionNeedsReconciliation }

    func enableOutputDiagnostics(routeEpoch: UInt64) throws { try graph.enableOutputDiagnostics(routeEpoch: routeEpoch) }
    func outputDiagnostics(maxBlocks: Int = 256) -> SingleOutputMixerReport { graph.outputDiagnostics(maxBlocks: maxBlocks) }

    init(store: DownloadStore) throws { self.store = store; graph = try SingleOutputGraphCoordinator() }

    private func verify(_ ticket: UUID) throws {
        try Task.checkCancellation()
        guard ticket == epoch, state == .preparing || state == .running || state == .paused else { throw Failure.staleWork }
    }

    private func openingFeed(_ request: Request, startFrame: Int64 = 0) async throws -> Feed {
        try await Feed.open(store: store, ref: request.ref, generation: request.generation, startFrame: startFrame,
                            requirements: request.requirements, parameters: request.parameters, leveler: request.leveler)
    }

    /// All queue entries are metadata; only A/B decoders ever open. Plans that would require three
    /// sources simultaneously or very short tracks are explicitly unsupported at this stage.
    func prepare(_ requests: [Request]) async throws {
        try await prepare(requests, firstMediaFrame: 0, explicitSeek: false)
    }

    /// Must be called on a different idle runner, never on the stopped origin.
    /// The owner's new dispatcher ticket still gates startPrepared().
    func prepare(_ plan: SeekPlan) async throws {
        guard state == .idle, !busy else { throw Failure.wrongState }
        try plan.claim()
        try await prepare(plan.requests, firstMediaFrame: plan.targetFrame, explicitSeek: true)
    }

    private func prepare(_ requests: [Request], firstMediaFrame: Int64, explicitSeek: Bool) async throws {
        guard state == .idle, !requests.isEmpty, !busy else { throw Failure.wrongState }
        guard requests.allSatisfy({ ($0.overlapToNext == 0 || (2...Self.maximumOverlap).contains($0.overlapToNext))
            && $0.requirements.supported && !$0.ref.isEmpty }), requests.last?.overlapToNext == 0,
              Set(requests.map(\.generation)).count == requests.count else {
            throw Failure.unsupportedPlan
        }
        busy = true; defer { busy = false }
        state = .preparing
        let ticket = epoch
        queue = Array(requests.dropFirst())
        maximumQueuedSourceGeneration = requests.map(\.generation).max()
        do {
            let request = requests[0]
            let feed = try await openingFeed(request, startFrame: firstMediaFrame)
            try verify(ticket)
            let overlap = try validate(feed: feed, request: request, fadeIn: 0, explicitSeek: explicitSeek)
            let lease = try graph.prepareFirst(feed.source, mediaFrame: firstMediaFrame)
            try await feed.bind(to: lease)
            try verify(ticket)
            var slot = Slot(request: request, feed: feed, lease: lease, start: 0,
                            mediaStart: firstMediaFrame, overlapToNext: overlap)
            active = slot
            // Decode into the bounded value-only staging buffer. Do not schedule native PCM or
            // start the device here; the dispatcher alone may call synchronous startPrepared().
            let end = min(Self.targetLookahead, boundary(slot))
            var next: Int64 = 0
            while next < end {
                let requested = AVAudioFrameCount(min(end - next, Int64(graph.maximumChunkFrames)))
                guard let chunk = try await feed.read(expected: lease, maxFrames: requested) else { throw Failure.sourceEndedEarly }
                try verify(ticket)
                slot.held.append(chunk); next += chunk.frameCount
            }
            if next == slot.end {
                guard try await feed.read(expected: lease, maxFrames: 1) == nil else { throw Failure.sourceEndedEarly }
                try verify(ticket); slot.preparedEOF = true
            }
            active = slot
            // Near EOF a newly rebuilt graph cannot prepare B after starting, because the
            // remainder is shorter than the minimum live lead. Stage a dry zero-overlap B
            // prefix now, still entirely off-output. The bounded prefix fits the graph horizon.
            if explicitSeek, slot.end < 2 * Self.admissionLead, slot.preparedEOF,
               slot.overlapToNext == 0, let nextRequest = queue.first {
                try await prepareShortSeekSuccessor(nextRequest, after: slot, ticket: ticket)
            }
            try verify(ticket)
            state = .prepared
        } catch {
            if ticket == epoch { terminate(.failed) }
            throw error
        }
    }

    /// Synchronous native commit after the owning dispatcher grants this exact prepared runner.
    /// A failed submission/start stops this graph before surfacing the failure. No suspension here.
    func startPrepared() throws {
        guard state == .prepared, !busy, var slot = active, !slot.held.isEmpty else { throw Failure.wrongState }
        do {
            for chunk in slot.held { try graph.append(chunk, to: slot.lease) }
            slot.held.removeAll()
            if slot.preparedEOF { try graph.seal(slot.lease); slot.sealed = true }
            active = slot
            // A short explicitly sought remainder plus B prefix may be committed before
            // the first actual native start; no live delay or silent artificial gap needed.
            if let b = pending, !b.prefix.isEmpty {
                do {
                    _ = try graph.admit(outgoing: slot.lease, incoming: b.slot.lease, end: slot.end, prepared: b.prefix)
                    incoming = b.slot; pending = nil; transitionCommitted = true
                } catch {
                    guard graph.canCancelUnadmitted(b.slot.lease) else { throw error }
                    try abandonStagedSuccessor()
                    preserveRejectedQueue()
                    pendingControlEvents.append(.nextPreparationFailed)
                }
            }
            try graph.start()
            state = .running
            lastMeasuredCursor = nil; lastMeasuredAdvance = monotonic.now
            launchNextIfNeeded(ticket: epoch)
        } catch { terminate(.failed); throw error }
    }

    /// A monotonic watchdog detects a missing/frozen native clock only. It never advances media,
    /// recovers by seeking, or claims audibility. Offline synthetic rendering uses explicit frames.
    private func observeClock(_ cursor: Int64?) throws {
        guard !offlineTestClock else { return }
        let now = monotonic.now
        if let cursor, lastMeasuredCursor.map({ cursor > $0 }) ?? true {
            lastMeasuredCursor = cursor; lastMeasuredAdvance = now
        } else if let last = lastMeasuredAdvance, last.duration(to: now) >= Self.maximumUnknownClock {
            throw Failure.clockUnavailable
        }
    }

    private func validate(feed: Feed, request: Request, fadeIn: Int64, explicitSeek: Bool = false) throws -> Int64 {
        let remaining = feed.source.frames - feed.startFrame
        guard remaining > fadeIn, explicitSeek || feed.startFrame == 0 else { throw Failure.unsupportedPlan }
        if remaining - fadeIn - request.overlapToNext >= 2 * Self.admissionLead {
            return request.overlapToNext
        }
        // A manual seek changes the available outgoing duration. Only this first transition
        // may become dry; the original preference and remaining requests survive in metadata.
        guard explicitSeek, fadeIn == 0 else { throw Failure.unsupportedPlan }
        return 0
    }

    private func prepareShortSeekSuccessor(_ request: Request, after a: Slot, ticket: UUID) async throws {
        var opened: Feed?
        do {
            let feed = try await openingFeed(request); opened = feed; try verify(ticket)
            let overlap = try validate(feed: feed, request: request, fadeIn: 0)
            let lease = try graph.reserveNext(feed.source, expectedActive: a.lease, at: a.end)
            let slot = Slot(request: request, feed: feed, lease: lease, start: a.end,
                            mediaStart: 0, overlapToNext: overlap)
            pending = Pending(slot: slot, prefix: [])
            try await feed.bind(to: lease); try verify(ticket)
            let head = try await prefix(slot, count: Self.prefixFrames, ticket: ticket)
            pending = Pending(slot: slot, prefix: head)
        } catch {
            try verify(ticket)
            try abandonStagedSuccessor()
            if let opened { Task { await opened.cancel() } }
            preserveRejectedQueue()
            pendingControlEvents.append(.nextPreparationFailed)
        }
    }

    private func abandonStagedSuccessor() throws {
        if let pending {
            try graph.cancelUnadmitted(pending.slot.lease)
            self.pending = nil
            Task { await pending.slot.feed.cancel() }
        }
        preparationFailed = true
    }

    private func preserveRejectedQueue() {
        if !queue.isEmpty { remainingRequestsAfterFailure = queue; queue.removeAll() }
    }

    private func boundary(_ slot: Slot) -> Int64 {
        guard !queue.isEmpty, !preparationFailed else { return slot.end }
        return slot.end - slot.overlapToNext
    }

    /// A slow AVURLAsset open never blocks active refill. The result is checked against the exact
    /// epoch and queue generation before adoption; it cannot start or reserve any AVAudioNode.
    private func launchNextIfNeeded(ticket: UUID) {
        guard !opening, prepared == nil, pending == nil, incoming == nil, !preparationFailed,
              let request = queue.first, graph.canReserveNext else { return }
        opening = true
        let task = Task { @MainActor in try await self.openingFeed(request) }
        openTask = task
        Task { @MainActor [weak self] in
            do {
                let feed = try await task.value
                guard let self, self.epoch == ticket, (self.state == .running || self.state == .paused),
                      self.queue.first?.generation == request.generation,
                      self.queue.first?.ref == request.ref, !self.preparationFailed else {
                    await feed.cancel(); return
                }
                self.prepared = (feed, request); self.opening = false; self.openTask = nil
            } catch {
                guard let self, self.epoch == ticket, (self.state == .running || self.state == .paused), self.opening else { return }
                self.preparationFailed = true; self.opening = false; self.openTask = nil
            }
        }
    }

    /// Read one bounded source chunk and append at the exact native frontier. EOF must match
    /// metadata and actual source frames. `until` limits native queue horizon, not file duration.
    /// False means the native clock was temporarily unavailable BEFORE a submission. Retain the
    /// exact decoded chunk and retry only it; never decode again, seek, or substitute silence.
    private func fill(_ slot: inout Slot, until: Int64, ticket: UUID) async throws -> Bool {
        if slot.sealed { return true }
        var next = try graph.queuedEnd(slot.lease)
        let end = min(until, slot.end)
        while next < end {
            if slot.held.isEmpty {
                let n = AVAudioFrameCount(min(end - next, Int64(graph.maximumChunkFrames)))
                guard let chunk = try await slot.feed.read(expected: slot.lease, maxFrames: n) else { throw Failure.sourceEndedEarly }
                try verify(ticket)
                slot.held = [chunk]
            }
            guard let chunk = slot.held.first else { throw Failure.sourceEndedEarly }
            if next + chunk.frameCount > end { return true } // wait for more horizon; keep held PCM
            do { try graph.append(chunk, to: slot.lease) }
            catch SingleOutputPersistentGraph.GraphError.unavailableClock { return false }
            slot.held.removeFirst()
            next += chunk.frameCount
        }
        if next == slot.end {
            let eof = try await slot.feed.read(expected: slot.lease, maxFrames: 1)
            try verify(ticket)
            guard eof == nil else { throw Failure.sourceEndedEarly }
            try graph.seal(slot.lease)
            slot.sealed = true
        }
        return true
    }

    /// Hold a bounded contiguous prefix in the caller, not scheduled on native nodes. The source
    /// actor cannot change the lease, and cancellation of this work never writes an old generation.
    private func prefix(_ slot: Slot, count: Int64, ticket: UUID) async throws -> [SingleOutputPCMChunk] {
        guard count > 0, count <= Self.prefixFrames else { throw Failure.unsupportedPlan }
        var result: [SingleOutputPCMChunk] = [], remaining = count
        while remaining > 0 {
            guard let chunk = try await slot.feed.read(expected: slot.lease,
                maxFrames: AVAudioFrameCount(min(remaining, Int64(graph.maximumChunkFrames)))) else {
                throw Failure.sourceEndedEarly
            }
            try verify(ticket)
            result.append(chunk); remaining -= chunk.frameCount
        }
        return result
    }

    private func abandonPending(ticket: UUID) throws {
        try verify(ticket)
        if let pending {
            try graph.cancelUnadmitted(pending.slot.lease)
            self.pending = nil
            Task { await pending.slot.feed.cancel() }
        }
        prefixTask?.cancel(); prefixTask = nil
        if let prepared { self.prepared = nil; Task { await prepared.feed.cancel() } }
        openTask?.cancel(); openTask = nil; opening = false
        // Fence the reservation before asynchronous cancellation. The current native graph stays dry.
        preparationFailed = true
    }

    /// Prepare B on its worker without blocking the periodic refill of A. The completion can only
    /// publish the bounded prefix for its exact still-empty reservation, never schedule it.
    private func launchPrefix(_ b: Slot, ticket: UUID) {
        let task = Task { @MainActor in
            #if DEBUG
            while self.holdPrefixForTesting { try await Task.sleep(for: .milliseconds(5)) }
            #endif
            try await b.feed.bind(to: b.lease); try self.verify(ticket)
            return try await self.prefix(b, count: Self.prefixFrames, ticket: ticket)
        }
        prefixTask = task
        Task { @MainActor [weak self] in
            do {
                let chunks = try await task.value
                guard let self, self.epoch == ticket, self.pending?.slot.lease == b.lease,
                      !self.preparationFailed else { return }
                self.pending?.prefix = chunks; self.prefixTask = nil
            } catch {
                guard let self, self.epoch == ticket, self.pending?.slot.lease == b.lease else { return }
                self.preparationFailed = true; self.prefixTask = nil
            }
        }
    }

    /// Cancel a candidate only BEFORE commitment. A committed pair is immutable; an actual user
    /// seek/Next must explicitly stop this transport and re-enter through an ownership fence.
    func cancelNext() async throws {
        guard state == .running, !busy, !commandPending, !transitionCommitted else { throw Failure.wrongState }
        busy = true; defer { busy = false }
        if let dry = pending?.dryTail { active?.held = dry }
        try abandonPending(ticket: epoch)
    }

    /// Drive from a serialized control loop (e.g. 20 ms while running), never an audio callback.
    /// Real playback event comes only from coordinator.poll(), not decoder progress or time estimates.
    /// If there is no clock yet, caller retries without publishing progress or guessing audio.
    func step() async throws -> [Event] {
        lastStepClockObserved = false
        // A user command waiting at the next safe refill boundary has precedence over
        // periodic work. A queued command is not a backend failure.
        if commandPending || state == .paused { return [] }
        guard state == .running, !busy else { throw Failure.wrongState }
        busy = true; defer { busy = false }
        let ticket = epoch
        var events: [Event] = pendingControlEvents
        pendingControlEvents.removeAll()
        do {
            let update: SingleOutputGraphCoordinator.Update
            let cursor: Int64
            // Capture conservative cursor first so a transient second clock failure cannot swallow promotion.
            do { cursor = try graph.renderCursor(); try observeClock(cursor); update = try graph.poll(); lastStepClockObserved = true }
            catch SingleOutputPersistentGraph.GraphError.unavailableClock { try observeClock(nil); return events }
            try apply(update, events: &events)
            if state == .ended { return events }
            guard var a = active else { throw Failure.wrongState }
            let target = cursor + Self.targetLookahead
            // Fill the current source FIRST. Slow B decoding cannot hold up the native A frontier.
            let limit = transitionCommitted ? a.end : boundary(a)
            let aReady = try await fill(&a, until: min(target, limit), ticket: ticket); active = a
            if !aReady { return events }
            launchNextIfNeeded(ticket: ticket)
            if let item = prepared, graph.canReserveNext, !preparationFailed, !transitionCommitted {
                prepared = nil
                do {
                    let overlap = try validate(feed: item.feed, request: item.request, fadeIn: a.overlapToNext)
                    let at = boundary(a)
                    let lease = try graph.reserveNext(item.feed.source, expectedActive: a.lease, at: at)
                    let b = Slot(request: item.request, feed: item.feed, lease: lease, start: at,
                                 mediaStart: 0, overlapToNext: overlap)
                    pending = Pending(slot: b, prefix: [])
                    launchPrefix(b, ticket: ticket)
                } catch SingleOutputPersistentGraph.GraphError.unavailableClock {
                    prepared = item // reserve had no native mutation; retry the same file at its boundary
                    return events
                } catch {
                    try abandonPending(ticket: ticket)
                    Task { await item.feed.cancel() }
                }
            }
            if preparationFailed, !queue.isEmpty {
                if let dry = pending?.dryTail { a.held = dry; active = a }
                try abandonPending(ticket: ticket)
                preserveRejectedQueue(); events.append(.nextPreparationFailed)
            }
            if !transitionCommitted, var b = pending, !b.prefix.isEmpty, try graph.queuedEnd(a.lease) == b.slot.start,
               b.slot.start - cursor <= Self.targetLookahead - Self.prefixFrames {
                // A zero-overlap natural join still requires known B prefix; existing short
                // admission works once A is sealed, without an artificial silence region.
                let lead: Int64
                do { lead = b.slot.start - (try graph.renderCursor()) }
                catch SingleOutputPersistentGraph.GraphError.unavailableClock { return events }
                if lead < Self.admissionLead {
                    if let dry = b.dryTail { a.held = dry; active = a }
                    try abandonPending(ticket: ticket)
                    preserveRejectedQueue(); events.append(.nextPreparationFailed)
                } else {
                    // Read A only after B prefix is proven. Until commit these samples remain dry.
                    let tail: [SingleOutputPCMChunk]
                    if let dry = b.dryTail { tail = dry }
                    else if a.overlapToNext == 0 { tail = [] }
                    else { tail = try await prefix(a, count: min(a.overlapToNext, Self.prefixFrames), ticket: ticket) }
                    b.dryTail = tail; pending = b
                    do {
                        if a.overlapToNext == 0 {
                            _ = try graph.admit(outgoing: a.lease, incoming: b.slot.lease, end: a.end, prepared: b.prefix)
                        } else {
                            _ = try graph.admitStreaming(outgoing: a.lease, incoming: b.slot.lease, end: a.end,
                                                         outgoingPrefix: tail, incomingPrefix: b.prefix)
                        }
                        incoming = b.slot; pending = nil; transitionCommitted = true
                    } catch {
                        // A preflight rejection does not invalidate a healthy A. Recover only if B
                        // provably had ZERO native schedules and A's dry prefix still fits native lead.
                        // Any partial native commit, or an inability to enqueue dry A, is terminal.
                        guard graph.canCancelUnadmitted(b.slot.lease) else { throw error }
                        if (error as? SingleOutputPersistentGraph.GraphError) == .unavailableClock { return events }
                        a.held = tail; active = a
                        try abandonPending(ticket: ticket)
                        preserveRejectedQueue(); events.append(.nextPreparationFailed)
                    }
                }
            } else if !transitionCommitted, !queue.isEmpty {
                let fresh: Int64
                do { fresh = try graph.renderCursor() }
                catch SingleOutputPersistentGraph.GraphError.unavailableClock { return events }
                if boundary(a) - fresh < Self.admissionLead {
                    if let dry = pending?.dryTail { a.held = dry; active = a }
                    try abandonPending(ticket: ticket)
                    preserveRejectedQueue(); events.append(.nextPreparationFailed)
                }
            }
            if transitionCommitted {
                let ready = try await fill(&a, until: target, ticket: ticket); active = a
                if !ready { return events }
                if var b = incoming {
                    let readyB = try await fill(&b, until: target, ticket: ticket); incoming = b
                    if !readyB { return events }
                }
            } else if queue.isEmpty {
                _ = try await fill(&a, until: target, ticket: ticket); active = a
            }
            return events
        } catch {
            if ticket == epoch {
                appendPromotionBeforeFailure(to: &events)
                eventsBeforeFailure = events; terminate(.failed)
            }
            throw error
        }
    }

    private func appendPromotionBeforeFailure(to events: inout [Event]) {
        if let promotion = graph.promotionBeforeFailure, incoming?.lease == promotion.active,
           active?.lease == promotion.retired, !events.contains(.promoted(promotion.active)) {
            events.append(.promoted(promotion.active))
        }
    }

    private func apply(_ update: SingleOutputGraphCoordinator.Update, events: inout [Event]) throws {
        if let promotion = update.promotion {
            guard let b = incoming, b.lease == promotion.active, let old = active,
                  old.lease == promotion.retired, old.feed !== b.feed,
                  queue.first?.ref == b.request.ref, queue.first?.generation == b.request.generation else {
                throw Failure.staleWork
            }
            active = b; incoming = nil; transitionCommitted = false
            queue.removeFirst()
            events.append(.promoted(b.lease))
            Task { await old.feed.cancel() }
        }
        if let ended = update.naturalEnd {
            guard active?.lease == ended else { throw Failure.staleWork }
            events.append(.ended(ended)); terminate(.ended)
        }
    }

    /// Commands wait only for the already executing serialized refill to finish, not for
    /// background B opening/prefix work. The command reservation blocks any subsequent
    /// periodic step; epoch changes (explicit stop) cancel a stale waiter.
    private func acquireCommand(allowPaused: Bool) async throws -> UUID {
        guard !commandPending, state == .running || (allowPaused && state == .paused) else { throw Failure.wrongState }
        commandPending = true
        let ticket = epoch
        do {
            let requestedAt = monotonic.now
            while busy {
                try await Task.sleep(for: .milliseconds(5))
                guard epoch == ticket, state == .running || (allowPaused && state == .paused) else { throw Failure.staleWork }
                // A faulty worker may not finish promptly. Do not lose its decoded position
                // or force a seek/restart; report a bounded rejected command to the owner.
                guard requestedAt.duration(to: monotonic.now) < Self.maximumCommandWait else { throw Failure.commandBusy }
            }
            try Task.checkCancellation()
            guard epoch == ticket, state == .running || (allowPaused && state == .paused) else { throw Failure.staleWork }
            busy = true
            return ticket
        } catch {
            commandPending = false
            throw error
        }
    }

    /// User pause freezes both native schedules and the logical position. Background B
    /// preparation may finish into a held prefix but cannot schedule or promote while paused.
    func pause() async throws -> [Event] {
        let ticket = try await acquireCommand(allowPaused: false)
        defer { busy = false; commandPending = false }
        guard ticket == epoch else { throw Failure.staleWork }
        var events = pendingControlEvents; pendingControlEvents.removeAll()
        do {
            let update = try graph.pause()
            try apply(update, events: &events)
            if state != .ended {
                state = .paused
                lastStepClockObserved = !graph.positionNeedsReconciliation // exact offline only; live is a lower bound
                lastMeasuredAdvance = nil; lastMeasuredCursor = nil
            }
            return events
        } catch SingleOutputPersistentGraph.GraphError.unavailableClock {
            // Native rejected pause before changing schedules. Keep ownership and the
            // pending observations; a command failure is not an implicit seek/restart.
            if graph.isRunning && !graph.isPaused { pendingControlEvents = events; throw SingleOutputPersistentGraph.GraphError.unavailableClock }
            appendPromotionBeforeFailure(to: &events)
            eventsBeforeFailure = events; terminate(.failed); throw Failure.clockUnavailable
        } catch {
            appendPromotionBeforeFailure(to: &events)
            eventsBeforeFailure = events; terminate(.failed); throw error
        }
    }

    /// User resume continues the exact paused graph; no new graph, decoder, lease or seek.
    func resume() throws {
        guard state == .paused, !busy, !commandPending, graph.isPaused else { throw Failure.wrongState }
        do {
            try graph.resume()
            state = .running
            lastStepClockObserved = false
            lastMeasuredCursor = nil; lastMeasuredAdvance = monotonic.now
            launchNextIfNeeded(ticket: epoch)
        } catch { terminate(.failed); throw error }
    }

    /// Explicit user seek only. Check actual ownership at the serialized boundary; a
    /// handoff that has already promoted invalidates the old UI lease instead of seeking B.
    /// The old graph is terminal and must prove stop before exposing a one-use plan.
    func stopForSeek(to frame: Int64, expected lease: Lease, generation: UInt64) async throws -> SeekPlan {
        let ticket = try await acquireCommand(allowPaused: true)
        defer { busy = false; commandPending = false }
        // This is the serialized preflight, before graph polling or any destructive stop.
        // A later track may already own the requested generation even while A is active.
        guard ticket == epoch, generation > lease.source.generation,
              generation > (maximumQueuedSourceGeneration ?? lease.source.generation),
              (0..<lease.source.frames).contains(frame) else { throw Failure.invalidSeek }
        let wasPaused = state == .paused
        // The last measured pause cursor can predate an actual handoff by one render
        // quantum. Do not select or stop for the wrong logical track in that ambiguity.
        guard !wasPaused || !graph.pausedOwnerUncertain else { throw Failure.pausedOwnerUncertain }
        var events = pendingControlEvents; pendingControlEvents.removeAll()
        if !wasPaused {
            do { try apply(graph.poll(), events: &events); lastStepClockObserved = true }
            catch SingleOutputPersistentGraph.GraphError.unavailableClock {
                pendingControlEvents = events; throw SingleOutputPersistentGraph.GraphError.unavailableClock
            } catch {
                appendPromotionBeforeFailure(to: &events)
                eventsBeforeFailure = events; terminate(.failed); throw error
            }
        }
        guard state != .ended, let current = active, current.lease == lease else {
            if state == .ended { eventsBeforeFailure = events } else { pendingControlEvents = events }
            throw Failure.staleWork
        }
        let previous = current.request
        let remaining = queuedRequests
        let sought = Request(ref: previous.ref, generation: generation, requirements: previous.requirements,
                             parameters: previous.parameters, leveler: previous.leveler,
                             overlapToNext: remaining.isEmpty ? 0 : previous.overlapToNext)
        let planRequests = [sought] + remaining
        terminate(.stopped)
        let stopped = graph.stopObservation
        guard stopped.quiescent else { state = .failed; throw Failure.stopNotConfirmed }
        return SeekPlan(origin: lease, targetFrame: frame, requests: planRequests, wasPaused: wasPaused,
                        oldStop: stopped, precedingEvents: events)
    }

    /// Explicit terminal stop. Late decode/open tasks cannot touch the old or a new graph.
    func stop() { terminate(.stopped) }
    private func terminate(_ final: State) {
        epoch = UUID(); state = final; lastStepClockObserved = false
        openTask?.cancel(); openTask = nil; opening = false
        prefixTask?.cancel(); prefixTask = nil
        let feeds = [active?.feed, incoming?.feed, pending?.slot.feed, prepared?.feed].compactMap { $0 }
        if final == .failed { preserveRejectedQueue() }
        active = nil; incoming = nil; pending = nil; prepared = nil; queue.removeAll(); pendingControlEvents.removeAll()
        graph.stop()
        for feed in feeds { Task { await feed.cancel() } }
    }

    #if DEBUG
    var holdPrefixForTesting = false
    func enableOfflineRendering() throws { try graph.enableOfflineRendering(); offlineTestClock = true }
    func start(_ requests: [Request]) async throws { try await prepare(requests); try startPrepared() }
    func start(_ plan: SeekPlan) async throws { try await prepare(plan); try startPrepared() }
    func renderOffline(frames: AVAudioFrameCount) throws -> AVAudioPCMBuffer { try graph.renderOffline(frames: frames) }
    // In a synthetic offline test, computation can advance faster than a detached file open. Do not
    // use this await in production refills; it only allows deterministic native offline test scheduling.
    func waitForPreparation() async throws {
        if let task = openTask { _ = try await task.value; while opening { await Task.yield() } }
        if let task = prefixTask { _ = try await task.value; while prefixTask != nil { await Task.yield() } }
    }
    func queuedCoverage() throws -> [Int64] {
        let cursor = try graph.renderCursor()
        return try [active, incoming].compactMap { $0 }.map { max(0, try graph.queuedEnd($0.lease) - cursor) }
    }
    #endif
}
