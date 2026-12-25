import AVFoundation
import Foundation

/// Connects the common timeline to actual scheduled native buffers. This is the first
/// integrated local-queue path, not the ordinary PlaybackEngine yet. Only canonical,
/// already-decoded and processed stereo 1x input is admitted; unsupported live effects
/// must not be silently mapped here. Native graph life is independent of track identity.
@MainActor
final class SingleOutputGraphCoordinator {
    typealias Timeline = SingleOutputQueueTimeline
    typealias Native = SingleOutputPersistentGraph
    typealias Lease = Timeline.Lease

    enum Failure: Error, Equatable {
        case unsupportedSource, staleLease, wrongState, incomplete, invalidBoundary, underflow
    }

    private struct Entry {
        let logical: Lease
        let native: Native.Lease
        let start: Int64
        var mediaStart: Int64 = 0
        var next: Int64
        var sealed = false
        var admitted = false
        // Streaming plans bake the immutable equal-power envelope into each bounded PCM block.
        // A plan is installed only after BOTH prepared prefixes pass admission.
        var fadeIn: Range<Int64>?
        var fadeOut: Range<Int64>?
        var naturalEnd: Int64 { start + logical.source.frames - mediaStart }
    }

    private let graph: Native
    private var timeline: Timeline
    private var entries: [Int: Entry] = [:]
    private var started = false
    private var failed = false
    private var reportedEnd = false
    private(set) var promotionBeforeFailure: Timeline.Promotion?
    var active: Lease? { timeline.active }
    var position: Timeline.Position? { timeline.position }
    var identity: Native.Identity { graph.identity }
    var format: AVAudioFormat { graph.format }
    var isRunning: Bool { graph.isRunning }
    var isPaused: Bool { timeline.paused && graph.isPaused }
    /// A live pause reports only its last measured native lower bound; the first resumed
    /// node/mixer proof reconciles the actual preserved schedule before new progress.
    var positionNeedsReconciliation: Bool { graph.positionNeedsReconciliation }
    var pausedOwnerUncertain: Bool {
        guard isPaused, positionNeedsReconciliation else { return false }
        guard let evidence = graph.pauseEvidence else { return true }
        if let plan = timeline.handoff {
            return Self.pauseMayCrossBoundary(evidence, boundary: plan.end)
        }
        if let active, let a = entries[active.node.rawValue] {
            return Self.pauseMayCrossBoundary(evidence, boundary: a.naturalEnd)
        }
        return true
    }
    /// The upper bound is only an acceptance allowance, not a measured cursor. It is
    /// used to reject ambiguous owner changes, never to advance the logical timeline.
    static func pauseMayCrossBoundary(_ evidence: SingleOutputPauseEvidence, boundary: Int64) -> Bool {
        !evidence.exactManual && evidence.lowerBound < boundary && evidence.upperAcceptanceBound >= boundary
    }
    /// Exact current slot's native start receipt; not sample-clock or acoustic evidence.
    var nativeStartConfirmed: Bool {
        guard !failed, let active, let entry = entries[active.node.rawValue],
              entry.logical == active, entry.admitted else { return false }
        return graph.startObservation(for: entry.native).running
    }
    var nativeOutputActive: Bool { graph.nativeOutputActive }
    var stopObservation: SingleOutputOwnership.GraphStop { graph.stopObservation }
    var maximumQueuedFrames: Int64 { graph.maximumQueuedFrames }
    var maximumChunkFrames: AVAudioFrameCount { graph.maximumChunkFrames }
    var canReserveNext: Bool { !failed && !timeline.paused && !reportedEnd && timeline.handoff == nil && timeline.retirement == nil && timeline.inactive == nil }
    static let minimumStreamingPrefix: Int64 = 8_192

    func renderCursor() throws -> Int64 { try graph.renderedFrames() }
    func queuedEnd(_ lease: Lease) throws -> Int64 {
        guard !failed, let entry = entries[lease.node.rawValue], entry.logical == lease else { throw Failure.staleLease }
        return entry.next
    }

    init() throws {
        let graph = try Native(sampleRate: 48_000)
        guard let timeline = Timeline(graphRate: 48_000, retirementWindowFrames: 48_000) else {
            throw Failure.wrongState
        }
        self.graph = graph
        self.timeline = timeline
    }

    private func check(_ source: Timeline.Source) throws {
        guard !failed, source.valid, source.sampleRate == format.sampleRate, source.channels == 2 else {
            throw Failure.unsupportedSource
        }
    }

    /// First source starts at the graph's zero frame. On an explicitly rebuilt graph,
    /// its source-local starting frame may be nonzero. No native seek or restart here.
    func prepareFirst(_ source: Timeline.Source, mediaFrame: Int64 = 0) throws -> Lease {
        try check(source)
        guard !started, entries.isEmpty else { throw Failure.wrongState }
        var candidate = timeline
        let logical = try candidate.start(source, mediaFrame: mediaFrame, at: 0)
        let native = try graph.reserve(slot: logical.node.rawValue, at: 0)
        entries[logical.node.rawValue] = .init(logical: logical, native: native, start: 0, mediaStart: mediaFrame, next: 0, admitted: true)
        timeline = candidate
        return logical
    }

    /// The caller sets the boundary before feeding any samples which need the
    /// incoming/outgoing envelopes. `admit` later verifies actual prepared data.
    func reserveNext(_ source: Timeline.Source, expectedActive: Lease, at start: Int64) throws -> Lease {
        try check(source)
        guard !timeline.paused, !reportedEnd, let entry = entries[expectedActive.node.rawValue], entry.logical == expectedActive,
              start >= entry.start, start <= entry.naturalEnd else { throw Failure.invalidBoundary }
        // Validate arithmetic before touching native graph state.
        guard !start.addingReportingOverflow(source.frames).overflow else { throw Failure.invalidBoundary }
        var candidate = timeline
        let lease = try candidate.prepare(source, expectedActive: expectedActive)
        let native = try graph.reserve(slot: lease.node.rawValue, at: start)
        entries[lease.node.rawValue] = .init(logical: lease, native: native, start: start, next: start)
        timeline = candidate
        return lease
    }

    /// A chunk must be a continuous slice with the exact source's lease and graph
    /// position. The native graph owns an immutable buffer copy, bounded horizon
    /// and sample format. EOF and short reads are not inferred from clocks.
    func append(_ chunk: SingleOutputPCMChunk, to lease: Lease) throws {
        guard chunk.lease == lease, chunk.valid, !failed, !timeline.paused, var entry = entries[lease.node.rawValue], entry.logical == lease,
              !entry.sealed, entry.admitted else { throw Failure.staleLease }
        guard chunk.startFrame == entry.mediaStart + entry.next - entry.start else { throw Failure.invalidBoundary }
        let (end, overflow) = entry.next.addingReportingOverflow(chunk.frameCount)
        guard !overflow, end <= entry.naturalEnd else { throw Failure.invalidBoundary }
        let buffer = try chunk.makeBuffer()
        if entry.fadeIn != nil || entry.fadeOut != nil {
            guard let planes = buffer.floatChannelData else { throw Failure.invalidBoundary }
            for i in 0..<Int(buffer.frameLength) {
                let frame = entry.next + Int64(i)
                var gain: Float = 1
                if let fade = entry.fadeIn, frame < fade.upperBound {
                    gain *= SingleOutputPairPlan.gains(at: Double(frame - fade.lowerBound) / Double(max(1, fade.upperBound - fade.lowerBound - 1))).incoming
                }
                if let fade = entry.fadeOut, frame >= fade.lowerBound {
                    gain *= SingleOutputPairPlan.gains(at: Double(frame - fade.lowerBound) / Double(max(1, fade.upperBound - fade.lowerBound - 1))).outgoing
                }
                planes[0][i] *= gain; planes[1][i] *= gain
            }
        }
        try graph.append(buffer, to: entry.native, at: entry.next)
        entry.next = end
        entries[lease.node.rawValue] = entry
    }

    /// For stage 1, the outgoing source plays to its real EOF. Later the DJ
    /// planner may admit a shorter explicit trim before committing any PCM.
    func seal(_ lease: Lease) throws {
        guard !failed, !timeline.paused, var entry = entries[lease.node.rawValue], entry.logical == lease,
              !entry.sealed else { throw Failure.staleLease }
        guard entry.next == entry.naturalEnd else { throw Failure.incomplete }
        try graph.seal(entry.native)
        entry.sealed = true
        entries[lease.node.rawValue] = entry
    }

    /// Admission precedes any audible submission to B. Require actual contiguous
    /// prepared chunks with overlap coverage (and a bounded post-overlap buffer).
    /// A native failure during commit is terminal, never a partial fake promotion.
    func admit(outgoing: Lease, incoming: Lease, end: Int64,
               prepared: [SingleOutputPCMChunk]) throws -> Timeline.Handoff {
        guard !failed, !timeline.paused, let a = entries[outgoing.node.rawValue], a.logical == outgoing,
              var b = entries[incoming.node.rawValue], b.logical == incoming, !b.admitted,
              a.admitted, a.sealed else { throw Failure.staleLease }
        // Preflight both native schedules before logical admission; an idle clock
        // contradiction is not permission to fade the still-healthy current source.
        try graph.validateSchedulingClock(for: a.native)
        try graph.validateSchedulingClock(for: b.native)
        let cursor = try graph.renderedFrames()
        guard end == a.naturalEnd, b.start >= cursor, b.start <= end,
              !prepared.isEmpty, prepared.count <= 16 else { throw Failure.invalidBoundary }
        var coverage: Int64 = 0
        for chunk in prepared {
            guard chunk.lease == incoming, chunk.startFrame == coverage, chunk.valid,
                  chunk.frameCount <= Int64(graph.maximumChunkFrames) else { throw Failure.invalidBoundary }
            coverage += chunk.frameCount
        }
        let overlap = end - b.start
        guard coverage > overlap, coverage <= b.logical.source.frames,
              b.start + coverage - cursor <= graph.maximumQueuedFrames else { throw Failure.incomplete }
        var candidate = timeline
        // No stale UI clock: admission evaluates a fresh native cursor.
        guard try candidate.advance(to: cursor) == nil else { throw Failure.wrongState }
        try candidate.markPrepared(incoming)
        let plan = try candidate.scheduleHandoff(active: outgoing, incoming: incoming, start: b.start, end: end)
        // Commit ownership before scheduling any incoming samples. Failure is
        // explicit and terminal; do not let an unadmitted B play independently.
        timeline = candidate
        b.admitted = true
        entries[incoming.node.rawValue] = b
        do {
            for chunk in prepared { try append(chunk, to: incoming) }
        } catch {
            failed = true; timeline.failGraph(); graph.invalidate()
            throw error
        }
        return plan
    }

    func canCancelUnadmitted(_ lease: Lease) -> Bool {
        !failed && entries[lease.node.rawValue].map { $0.logical == lease && !$0.admitted && $0.next == $0.start } == true
    }

    /// Cancel only an unadmitted, completely unscheduled reservation. Never stop the current graph.
    func cancelUnadmitted(_ lease: Lease) throws {
        guard !failed, let b = entries[lease.node.rawValue], b.logical == lease,
              !b.admitted, b.next == b.start else { throw Failure.staleLease }
        var candidate = timeline
        _ = try candidate.cancelPrepared(lease)
        guard candidate.acknowledgeRetired(lease) else { throw Failure.wrongState }
        try graph.cancelEmpty(b.native)
        entries[lease.node.rawValue] = nil
        timeline = candidate
    }

    /// Admit a long immutable overlap without queuing it all. A is still unsealed and scheduled
    /// up to (but never through) the fade boundary. Both source-bound initial prefixes are held
    /// in memory; no outgoing gain change or incoming schedule occurs before preflight succeeds.
    /// A native scheduling failure after commit is terminal; no rollback/hidden seek is attempted.
    func admitStreaming(outgoing: Lease, incoming: Lease, end: Int64,
                        outgoingPrefix: [SingleOutputPCMChunk], incomingPrefix: [SingleOutputPCMChunk]) throws -> Timeline.Handoff {
        guard !failed, !timeline.paused, var a = entries[outgoing.node.rawValue], a.logical == outgoing,
              var b = entries[incoming.node.rawValue], b.logical == incoming,
              a.admitted, !a.sealed, !b.admitted, a.next == b.start,
              a.fadeOut == nil, a.fadeIn.map({ $0.upperBound <= b.start }) ?? true else { throw Failure.staleLease }
        try graph.validateSchedulingClock(for: a.native)
        try graph.validateSchedulingClock(for: b.native)
        let cursor = try graph.renderedFrames()
        let overlap = end - b.start
        guard end == a.naturalEnd, overlap >= 2, b.start - cursor >= Self.minimumStreamingPrefix,
              b.logical.source.frames > overlap else { throw Failure.invalidBoundary }
        func coverage(_ chunks: [SingleOutputPCMChunk], lease: Lease, from: Int64) throws -> Int64 {
            guard !chunks.isEmpty, chunks.count <= 16 else { throw Failure.incomplete }
            var next = from
            for chunk in chunks {
                guard chunk.lease == lease, chunk.startFrame == next, chunk.valid,
                      chunk.frameCount <= Int64(graph.maximumChunkFrames) else { throw Failure.invalidBoundary }
                next += chunk.frameCount
            }
            return next - from
        }
        let countA = try coverage(outgoingPrefix, lease: outgoing, from: a.mediaStart + b.start - a.start)
        let countB = try coverage(incomingPrefix, lease: incoming, from: 0)
        guard countA >= min(overlap, Self.minimumStreamingPrefix), countA <= overlap,
              countB >= min(b.logical.source.frames, Self.minimumStreamingPrefix), countB <= b.logical.source.frames,
              b.start + max(countA, countB) - cursor <= graph.maximumQueuedFrames else { throw Failure.incomplete }
        var candidate = timeline
        guard try candidate.advance(to: cursor) == nil else { throw Failure.wrongState }
        try candidate.markPrepared(incoming)
        let plan = try candidate.scheduleHandoff(active: outgoing, incoming: incoming, start: b.start, end: end)
        // One control actor transaction; no native samples can precede this committed boundary.
        a.fadeOut = b.start..<end
        b.fadeIn = b.start..<end
        b.admitted = true
        entries[outgoing.node.rawValue] = a
        entries[incoming.node.rawValue] = b
        timeline = candidate
        do {
            for chunk in outgoingPrefix { try append(chunk, to: outgoing) }
            for chunk in incomingPrefix { try append(chunk, to: incoming) }
        } catch {
            failed = true; timeline.failGraph(); graph.invalidate()
            throw error
        }
        return plan
    }

    func start() throws {
        guard !failed, !started, let active, let a = entries[active.node.rawValue],
              a.sealed || a.next - a.start >= 2 * Int64(graph.maximumChunkFrames) else {
            throw Failure.incomplete
        }
        try graph.start()
        started = true
    }

    struct Update {
        let promotion: Timeline.Promotion?
        let naturalEnd: Lease?
    }

    /// Called only from the actual graph sample clock, not the UI wall clock.
    /// Reject a confirmed source coverage gap instead of recording a silent
    /// fake play. Unknown clock errors are returned without guessing progress.
    func poll() throws -> Update {
        guard !failed, started, !timeline.paused else { throw Failure.wrongState }
        return try reconcileCursor(graph.renderedFrames(), mayRetireNative: true)
    }

    /// Both native schedules freeze first. Reconcile the measured frozen frame before
    /// pausing the logical timeline: a handoff crossed during the command must still be
    /// reported exactly once. Native retirement waits until the graph resumes.
    func pause() throws -> Update {
        guard !failed, started, !timeline.paused, !reportedEnd else { throw Failure.wrongState }
        let cursor = try graph.pause()
        do {
            let update = try reconcileCursor(cursor, mayRetireNative: false)
            do { try timeline.pause(at: cursor) }
            catch { promotionBeforeFailure = update.promotion; throw error }
            return update
        } catch { failed = true; timeline.failGraph(); graph.invalidate(); throw error }
    }

    /// Resume the same frozen schedules from the same native sample epoch. No resetting
    /// either node and no timeline rebasing from elapsed wall time is permitted.
    func resume() throws {
        guard !failed, started, timeline.paused, graph.isPaused, !reportedEnd else { throw Failure.wrongState }
        var candidate = timeline
        try candidate.resume(at: timeline.now, schedulesIntact: true)
        do { try graph.resume() }
        catch { failed = true; timeline.failGraph(); graph.invalidate(); throw error }
        timeline = candidate
    }

    private func reconcileCursor(_ cursor: Int64, mayRetireNative: Bool) throws -> Update {
        guard let active, let a = entries[active.node.rawValue] else { throw Failure.wrongState }
        if cursor >= a.next, !a.sealed { return try underflow() }
        if let plan = timeline.handoff, cursor >= plan.start {
            guard let b = entries[plan.incoming.node.rawValue], b.logical == plan.incoming else {
                return try underflow()
            }
            if cursor >= b.next, !b.sealed { return try underflow() }
            if cursor >= plan.end, !a.sealed { return try underflow() }
        }
        let promotion = try timeline.advance(to: cursor)
        if let retired = timeline.retirement {
            guard timeline.mayRetire(retired.retired), let old = entries[retired.retired.node.rawValue],
                  old.logical == retired.retired, old.sealed else { promotionBeforeFailure = promotion; return try underflow() }
            guard mayRetireNative else { return .init(promotion: promotion, naturalEnd: nil) }
            do { try graph.retire(old.native) }
            catch Native.GraphError.unavailableClock {
                // Clock uncertainty neither retires a node nor stops the live graph.
                // Keep the pending retirement fence; a later poll may prove it.
                return .init(promotion: promotion, naturalEnd: nil)
            }
            catch { promotionBeforeFailure = promotion; failed = true; timeline.failGraph(); graph.invalidate(); throw error }
            entries[retired.retired.node.rawValue] = nil
            guard timeline.acknowledgeRetired(retired.retired) else { promotionBeforeFailure = promotion; return try underflow() }
            return .init(promotion: promotion, naturalEnd: nil)
        }
        if timeline.handoff == nil, !reportedEnd, a.sealed, cursor >= a.naturalEnd {
            reportedEnd = true
            return .init(promotion: nil, naturalEnd: active)
        }
        return .init(promotion: nil, naturalEnd: nil)
    }

    private func underflow() throws -> Update {
        failed = true
        timeline.failGraph()
        graph.invalidate()
        throw Failure.underflow
    }

    /// Common output observation only. This measures the mix, not Bluetooth delivery.
    func enableOutputDiagnostics(routeEpoch: UInt64) throws {
        try graph.enableOutputDiagnostics(routeEpoch: routeEpoch)
    }

    func outputDiagnostics(maxBlocks: Int = 256) -> SingleOutputMixerReport {
        graph.outputDiagnostics(maxBlocks: maxBlocks)
    }

    /// Stop is explicit (or a proven unrecoverable device/configuration failure), never natural handoff.
    func stop() {
        failed = true
        timeline.failGraph()
        graph.invalidate()
    }

    #if DEBUG
    func enableOfflineRendering() throws { try graph.enableOfflineRendering() }
    func renderOffline(frames: AVAudioFrameCount) throws -> AVAudioPCMBuffer {
        try graph.renderOffline(frames: frames)
    }
    #endif
}
