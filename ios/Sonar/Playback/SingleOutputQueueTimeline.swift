import Foundation

/// Control-plane ownership for a persistent native graph. All clock arguments are
/// frames on that graph's common render timeline, never individual player sample
/// times or wall-clock timestamps. The caller serializes mutations and native
/// graph operations, and validates local file identity before providing Source.
struct SingleOutputQueueTimeline: Sendable {
    enum Node: Int, Sendable { case a, b
        var other: Node { self == .a ? .b : .a }
    }

    /// generation is the application's load generation; repeated refs are valid.
    struct Source: Equatable, Sendable {
        let ref: String
        let generation: UInt64
        let frames: Int64
        let sampleRate: Double
        let channels: Int
        /// Every admitted decoder open has its own identity, even with repeated refs/generations.
        let identity: UUID

        init(ref: String, generation: UInt64, frames: Int64, sampleRate: Double, channels: Int, identity: UUID = UUID()) {
            self.ref = ref; self.generation = generation; self.frames = frames
            self.sampleRate = sampleRate; self.channels = channels; self.identity = identity
        }

        var valid: Bool {
            !ref.isEmpty && frames > 0 && frames <= Int64(UInt32.max)
                && (8_000...96_000).contains(sampleRate) && (1...2).contains(channels)
        }
    }

    struct Lease: Equatable, Sendable {
        let graph: UUID
        let node: Node
        let epoch: UInt64
        let source: Source
    }

    enum Failure: Error, Equatable, Sendable {
        case invalidSource, invalidPosition, invalidRate, invalidClock
        case staleLease, wrongState, busyNode, insufficientFrames
        case graphReconfigurationRequired, epochExhausted
    }

    struct Position: Equatable, Sendable {
        let lease: Lease
        let mediaFrame: Int64
        let rate: Double
    }

    struct Handoff: Equatable, Sendable {
        let outgoing, incoming: Lease
        let start, end: Int64
        func gains(at frame: Int64) -> (outgoing: Float, incoming: Float) {
            if end == start { return frame < start ? (1, 0) : (0, 1) }
            let fraction = Double(min(end, max(start, frame)) - start) / Double(end - start)
            return SingleOutputPairPlan.gains(at: fraction)
        }
    }

    struct Promotion: Equatable, Sendable {
        let active, retired: Lease
        /// Deadline for *acknowledged* retirement. A timeout blocks reuse; it
        /// never authorizes stopping or resetting a node whose ownership changed.
        let retirementDeadline: Int64
    }

    struct Seek: Equatable, Sendable {
        /// Old leases must be invalidated in the native callback dispatcher
        /// before unscheduling. Only an explicit user seek may use this result.
        let invalidate: [Lease]
        let active: Lease
        let mediaFrame: Int64
        let rate: Double
    }

    private struct Track: Sendable {
        let lease: Lease
        var anchor: Int64
        var media: Double
        var rate: Double
        var prepared: Bool

        func exact(at graphFrame: Int64, graphRate: Double) -> Double {
            let passed = Double(max(0, graphFrame - anchor))
            return min(Double(lease.source.frames),
                       media + passed * lease.source.sampleRate / graphRate * rate)
        }

        func position(at graphFrame: Int64, graphRate: Double) -> Position {
            .init(lease: lease, mediaFrame: Int64(exact(at: graphFrame, graphRate: graphRate).rounded(.down)), rate: rate)
        }
    }

    let graph: UUID
    let graphRate: Double
    let retirementWindowFrames: Int64
    private(set) var now: Int64 = 0
    private(set) var handoff: Handoff?
    private(set) var retirement: Promotion?
    private(set) var paused = false
    private(set) var requiresExplicitRecovery = false
    private var epoch: UInt64 = 0
    private var current: Track?
    private var standby: Track?

    var active: Lease? { current?.lease }
    var inactive: Lease? { standby?.lease }
    var position: Position? { current?.position(at: now, graphRate: graphRate) }

    init?(graph: UUID = UUID(), graphRate: Double, retirementWindowFrames: Int64) {
        guard (8_000...192_000).contains(graphRate),
              retirementWindowFrames > 0, retirementWindowFrames <= Int64(graphRate * 10) else { return nil }
        self.graph = graph
        self.graphRate = graphRate
        self.retirementWindowFrames = retirementWindowFrames
    }

    private func checkClock(_ frame: Int64) throws {
        // Headroom prevents arithmetic overflow in all deadline/anchor operations.
        guard frame >= now, frame <= Int64.max / 4 else { throw Failure.invalidClock }
    }

    private func validate(_ source: Source, media: Int64, rate: Double) throws {
        guard source.valid else { throw Failure.invalidSource }
        guard (0..<source.frames).contains(media) else { throw Failure.invalidPosition }
        guard (0.25...4).contains(rate) else { throw Failure.invalidRate }
    }

    private mutating func makeLease(_ source: Source, node: Node) throws -> Lease {
        guard epoch < UInt64.max else { throw Failure.epochExhausted }
        epoch += 1
        return Lease(graph: graph, node: node, epoch: epoch, source: source)
    }

    /// Native adapter starts its graph and schedules this file on node A. The
    /// start anchor is the actual common graph frame of its first scheduled sample.
    mutating func start(_ source: Source, mediaFrame: Int64 = 0, rate: Double = 1,
                        at frame: Int64) throws -> Lease {
        guard current == nil, retirement == nil, !paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        try checkClock(frame)
        try validate(source, media: mediaFrame, rate: rate)
        let lease = try makeLease(source, node: .a)
        now = frame
        current = Track(lease: lease, anchor: frame, media: Double(mediaFrame), rate: rate, prepared: true)
        return lease
    }

    /// Reserve only the inactive slot. The native graph keeps permanent nodes in canonical format.
    /// No API returns permission to reconfigure a current or retiring node.
    mutating func prepare(_ source: Source, mediaFrame: Int64 = 0, rate: Double = 1,
                          expectedActive: Lease) throws -> Lease {
        guard let current, current.lease == expectedActive else { throw Failure.staleLease }
        guard !paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        guard standby == nil, retirement == nil else { throw Failure.busyNode }
        try validate(source, media: mediaFrame, rate: rate)
        let lease = try makeLease(source, node: current.lease.node.other)
        standby = Track(lease: lease, anchor: now, media: Double(mediaFrame), rate: rate, prepared: false)
        return lease
    }

    /// Confirm only after the actual native file identity, frame count, format,
    /// generation and inactive node have been revalidated and prepared.
    mutating func markPrepared(_ lease: Lease) throws {
        guard standby?.lease == lease else { throw Failure.staleLease }
        guard handoff == nil, !paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        standby?.prepared = true
    }

    /// Cancel admission before native scheduling. Caller must acknowledge
    /// retirement even on cancellation before it can reuse the physical node.
    mutating func cancelPrepared(_ lease: Lease) throws -> Promotion {
        guard let current, standby?.lease == lease else { throw Failure.staleLease }
        guard handoff == nil else { throw Failure.wrongState }
        standby = nil
        let result = Promotion(active: current.lease, retired: lease,
                               retirementDeadline: now + retirementWindowFrames)
        retirement = result
        return result
    }

    /// Authorizes an immutable interval for the native adapter to schedule on
    /// the graph. No timer should infer or recreate this from currentPosition.
    /// Adapter must publish the returned plan only if native scheduling succeeds;
    /// otherwise call failGraph() (no automatic stop/restart or hidden seek).
    mutating func scheduleHandoff(active: Lease, incoming: Lease, start: Int64,
                                 end: Int64) throws -> Handoff {
        guard let a = current, var b = standby, a.lease == active, b.lease == incoming else { throw Failure.staleLease }
        guard !paused, !requiresExplicitRecovery, handoff == nil, b.prepared else { throw Failure.wrongState }
        try checkClock(start)
        guard end >= start, end <= Int64.max / 4 else { throw Failure.invalidClock }
        // Do not schedule an overlap which extends beyond either decoded file.
        let requiredA = a.media + Double(max(0, end - a.anchor)) * a.lease.source.sampleRate / graphRate * a.rate
        let requiredB = b.media + Double(end - start) * b.lease.source.sampleRate / graphRate * b.rate
        guard requiredA <= Double(a.lease.source.frames) + 0.000001,
              requiredB < Double(b.lease.source.frames) else { throw Failure.insufficientFrames }
        b.anchor = start
        standby = b
        let plan = Handoff(outgoing: active, incoming: incoming, start: start, end: end)
        handoff = plan
        return plan
    }

    /// Called using the last observed common render clock. A callback for one
    /// player node cannot advance promotion on its own. Late observations
    /// preserve B's original time anchor, rather than resetting its track clock.
    mutating func advance(to frame: Int64) throws -> Promotion? {
        guard !paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        try checkClock(frame)
        now = frame
        guard let plan = handoff, let b = standby, frame >= plan.end else { return nil }
        current = b
        standby = nil
        handoff = nil
        let result = Promotion(active: plan.incoming, retired: plan.outgoing,
                               retirementDeadline: plan.end + retirementWindowFrames)
        retirement = result
        return result
    }

    /// Both native callback dispatch and stop/reset must check this immediately
    /// on the serialized control queue. Snapshot values alone grant no access.
    func mayRetire(_ lease: Lease) -> Bool {
        retirement?.retired == lease && current?.lease.node != lease.node && standby?.lease.node != lease.node
    }

    @discardableResult
    mutating func acknowledgeRetired(_ lease: Lease) -> Bool {
        guard mayRetire(lease) else { return false }
        retirement = nil
        return true
    }

    var retirementOverdue: Bool { retirement.map { now > $0.retirementDeadline } ?? false }

    /// A native completion is diagnostic, never permission to stop the graph.
    func isCurrentCallback(_ lease: Lease) -> Bool {
        !requiresExplicitRecovery && current?.lease == lease
    }

    /// Rate writes (native graph time-stretcher) take effect at a measured common
    /// frame, preserving continuous media position. No rate change during an
    /// admitted immutable overlap: native planner must admit a new plan first.
    mutating func changeRate(_ rate: Double, active: Lease, at frame: Int64) throws {
        guard var a = current, a.lease == active else { throw Failure.staleLease }
        guard !paused, !requiresExplicitRecovery, handoff == nil else { throw Failure.wrongState }
        guard (0.25...4).contains(rate) else { throw Failure.invalidRate }
        try checkClock(frame)
        a.media = a.exact(at: frame, graphRate: graphRate)
        a.anchor = frame
        a.rate = rate
        current = a
        now = frame
    }

    /// Native pauses both nodes together. Call advance(to:) before pause if
    /// promotion may be due; a concealed promotion is intentionally rejected.
    mutating func pause(at frame: Int64) throws {
        guard current != nil, !paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        try checkClock(frame)
        guard handoff.map({ frame < $0.end }) ?? true else { throw Failure.wrongState }
        now = frame
        paused = true
    }

    /// Native resumes intact schedules together. Caller must prove the same
    /// graph/clock survived pause/interruption. Otherwise failGraph and explicit
    /// recovery; silently recreating a player schedule is not this operation.
    mutating func resume(at frame: Int64, schedulesIntact: Bool) throws {
        guard paused, !requiresExplicitRecovery else { throw Failure.wrongState }
        guard schedulesIntact else {
            requiresExplicitRecovery = true
            throw Failure.graphReconfigurationRequired
        }
        try checkClock(frame)
        let delta = frame - now
        current?.anchor += delta
        standby?.anchor += delta
        if let plan = handoff {
            handoff = Handoff(outgoing: plan.outgoing, incoming: plan.incoming,
                              start: plan.start + delta, end: plan.end + delta)
        }
        if let old = retirement {
            retirement = Promotion(active: old.active, retired: old.retired,
                                   retirementDeadline: old.retirementDeadline + delta)
        }
        now = frame
        paused = false
    }

    /// Used when route/configuration or media services destroys continuity.
    /// Neither PCM freshness nor a successful native callback proves audibility.
    mutating func failGraph() {
        requiresExplicitRecovery = true
        paused = true
    }

    /// Explicit user seek only. The caller must invalidate all returned leases,
    /// reset their local node schedules, then schedule the new active lease;
    /// graph output must not be reset just to perform this operation. If native
    /// graph continuity failed, create a new timeline/graph explicitly instead.
    mutating func seek(active: Lease, mediaFrame: Int64, at frame: Int64) throws -> Seek {
        guard let a = current, a.lease == active else { throw Failure.staleLease }
        guard !requiresExplicitRecovery else { throw Failure.graphReconfigurationRequired }
        try checkClock(frame)
        try validate(active.source, media: mediaFrame, rate: a.rate)
        let invalidate = [current?.lease, standby?.lease, retirement?.retired].compactMap { $0 }
        let lease = try makeLease(active.source, node: active.node)
        current = Track(lease: lease, anchor: frame, media: Double(mediaFrame), rate: a.rate, prepared: true)
        standby = nil
        handoff = nil
        retirement = nil
        now = frame
        return Seek(invalidate: invalidate, active: lease, mediaFrame: mediaFrame, rate: a.rate)
    }
}
