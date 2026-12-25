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
    }
    enum State: Equatable { case idle, preparing, prepared, running, ended, stopped, failed }
    enum Event: Equatable {
        case promoted(Lease), ended(Lease), nextPreparationFailed
    }
    private struct Slot {
        let request: Request
        let feed: Feed
        let lease: Lease
        let start: Int64
        var sealed = false
        var preparedEOF = false
        var held: [SingleOutputPCMChunk] = [] // a bounded decoded block not yet submitted
        var end: Int64 { start + lease.source.frames }
    }
    private struct Pending {
        var slot: Slot
        var prefix: [SingleOutputPCMChunk]
        var dryTail: [SingleOutputPCMChunk]? = nil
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
    private var transitionCommitted = false
    private let monotonic = ContinuousClock()
    private var lastMeasuredCursor: Int64?
    private var lastMeasuredAdvance: ContinuousClock.Instant?
    private var offlineTestClock = false
    private static let maximumUnknownClock: Duration = .seconds(2)
    private(set) var state: State = .idle
    /// Genuine graph events observed before a later terminal refill fault; caller can reconcile them.
    private(set) var eventsBeforeFailure: [Event] = []
    var position: Position? { graph.position }
    var identity: Identity { graph.identity }
    var isRunning: Bool { graph.isRunning }
    var nativeOutputActive: Bool { graph.nativeOutputActive }
    var stopObservation: SingleOutputOwnership.GraphStop { graph.stopObservation }

    init(store: DownloadStore) throws { self.store = store; graph = try SingleOutputGraphCoordinator() }

    private func verify(_ ticket: UUID) throws {
        try Task.checkCancellation()
        guard ticket == epoch, state == .preparing || state == .running else { throw Failure.staleWork }
    }

    private func openingFeed(_ request: Request) async throws -> Feed {
        try await Feed.open(store: store, ref: request.ref, generation: request.generation,
                            requirements: request.requirements, parameters: request.parameters, leveler: request.leveler)
    }

    /// All queue entries are metadata; only A/B decoders ever open. Plans that would require three
    /// sources simultaneously or very short tracks are explicitly unsupported at this stage.
    func prepare(_ requests: [Request]) async throws {
        guard state == .idle, !requests.isEmpty, !busy else { throw Failure.wrongState }
        guard requests.allSatisfy({ ($0.overlapToNext == 0 || (2...Self.maximumOverlap).contains($0.overlapToNext))
            && $0.requirements.supported && !$0.ref.isEmpty }), requests.last?.overlapToNext == 0 else {
            throw Failure.unsupportedPlan
        }
        busy = true; defer { busy = false }
        state = .preparing
        let ticket = epoch
        queue = Array(requests.dropFirst())
        do {
            let request = requests[0]
            let feed = try await openingFeed(request)
            try verify(ticket)
            try validate(feed: feed, request: request, fadeIn: 0)
            let lease = try graph.prepareFirst(feed.source)
            try await feed.bind(to: lease)
            try verify(ticket)
            var slot = Slot(request: request, feed: feed, lease: lease, start: 0)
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

    private func validate(feed: Feed, request: Request, fadeIn: Int64) throws {
        guard feed.startFrame == 0, feed.source.frames > fadeIn + request.overlapToNext,
              feed.source.frames - fadeIn - request.overlapToNext >= 2 * Self.admissionLead else {
            throw Failure.unsupportedPlan
        }
    }

    private func boundary(_ slot: Slot) -> Int64 {
        guard !queue.isEmpty, !preparationFailed else { return slot.end }
        return slot.end - slot.request.overlapToNext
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
                guard let self, self.epoch == ticket, self.state == .running,
                      self.queue.first?.generation == request.generation,
                      self.queue.first?.ref == request.ref, !self.preparationFailed else {
                    await feed.cancel(); return
                }
                self.prepared = (feed, request); self.opening = false; self.openTask = nil
            } catch {
                guard let self, self.epoch == ticket, self.state == .running, self.opening else { return }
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
        guard state == .running, !busy, !transitionCommitted else { throw Failure.wrongState }
        busy = true; defer { busy = false }
        if let dry = pending?.dryTail { active?.held = dry }
        try abandonPending(ticket: epoch)
    }

    /// Drive from a serialized control loop (e.g. 20 ms while running), never an audio callback.
    /// Real playback event comes only from coordinator.poll(), not decoder progress or time estimates.
    /// If there is no clock yet, caller retries without publishing progress or guessing audio.
    func step() async throws -> [Event] {
        guard state == .running, !busy else { throw Failure.wrongState }
        busy = true; defer { busy = false }
        let ticket = epoch
        var events: [Event] = []
        do {
            let update: SingleOutputGraphCoordinator.Update
            let cursor: Int64
            // Capture conservative cursor first so a transient second clock failure cannot swallow promotion.
            do { cursor = try graph.renderCursor(); try observeClock(cursor); update = try graph.poll() }
            catch SingleOutputPersistentGraph.GraphError.unavailableClock { try observeClock(nil); return [] }
            if let promotion = update.promotion {
                guard let b = incoming, b.lease == promotion.active, let old = active,
                      old.lease == promotion.retired, old.feed !== b.feed else { throw Failure.staleWork }
                active = b; incoming = nil; transitionCommitted = false
                queue.removeFirst()
                events.append(.promoted(b.lease))
                // The exact retired feed has no path to B's unique lease. Do not wait on its worker.
                Task { await old.feed.cancel() }
            }
            if let ended = update.naturalEnd {
                events.append(.ended(ended)); terminate(.ended); return events
            }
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
                    try validate(feed: item.feed, request: item.request, fadeIn: a.request.overlapToNext)
                    let at = boundary(a)
                    let lease = try graph.reserveNext(item.feed.source, expectedActive: a.lease, at: at)
                    let b = Slot(request: item.request, feed: item.feed, lease: lease, start: at)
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
                queue.removeAll(); events.append(.nextPreparationFailed)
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
                    queue.removeAll(); events.append(.nextPreparationFailed)
                } else {
                    // Read A only after B prefix is proven. Until commit these samples remain dry.
                    let tail: [SingleOutputPCMChunk]
                    if let dry = b.dryTail { tail = dry }
                    else if a.request.overlapToNext == 0 { tail = [] }
                    else { tail = try await prefix(a, count: min(a.request.overlapToNext, Self.prefixFrames), ticket: ticket) }
                    b.dryTail = tail; pending = b
                    do {
                        if a.request.overlapToNext == 0 {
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
                        queue.removeAll(); events.append(.nextPreparationFailed)
                    }
                }
            } else if !transitionCommitted, !queue.isEmpty {
                let fresh: Int64
                do { fresh = try graph.renderCursor() }
                catch SingleOutputPersistentGraph.GraphError.unavailableClock { return events }
                if boundary(a) - fresh < Self.admissionLead {
                    if let dry = pending?.dryTail { a.held = dry; active = a }
                    try abandonPending(ticket: ticket)
                    queue.removeAll(); events.append(.nextPreparationFailed)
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
                if let promotion = graph.promotionBeforeFailure, incoming?.lease == promotion.active,
                   active?.lease == promotion.retired, !events.contains(.promoted(promotion.active)) {
                    events.append(.promoted(promotion.active))
                }
                eventsBeforeFailure = events; terminate(.failed)
            }
            throw error
        }
    }

    /// Explicit terminal stop. Late decode/open tasks cannot touch the old or a new graph.
    func stop() { terminate(.stopped) }
    private func terminate(_ final: State) {
        epoch = UUID(); state = final
        openTask?.cancel(); openTask = nil; opening = false
        prefixTask?.cancel(); prefixTask = nil
        let feeds = [active?.feed, incoming?.feed, pending?.slot.feed, prepared?.feed].compactMap { $0 }
        active = nil; incoming = nil; pending = nil; prepared = nil; queue.removeAll()
        graph.stop()
        for feed in feeds { Task { await feed.cancel() } }
    }

    #if DEBUG
    var holdPrefixForTesting = false
    func enableOfflineRendering() throws { try graph.enableOfflineRendering(); offlineTestClock = true }
    func start(_ requests: [Request]) async throws { try await prepare(requests); try startPrepared() }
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
