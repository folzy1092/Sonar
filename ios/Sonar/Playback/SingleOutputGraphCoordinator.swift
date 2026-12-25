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
        var next: Int64
        var sealed = false
        var admitted = false
        var naturalEnd: Int64 { start + logical.source.frames }
    }

    private let graph: Native
    private var timeline: Timeline
    private var entries: [Int: Entry] = [:]
    private var started = false
    private var failed = false
    private var reportedEnd = false
    var active: Lease? { timeline.active }
    var position: Timeline.Position? { timeline.position }
    var identity: Native.Identity { graph.identity }
    var format: AVAudioFormat { graph.format }
    var isRunning: Bool { graph.isRunning }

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

    /// First source starts at the graph's zero frame. Schedule actual PCM before start.
    func prepareFirst(_ source: Timeline.Source) throws -> Lease {
        try check(source)
        guard !started, entries.isEmpty else { throw Failure.wrongState }
        var candidate = timeline
        let logical = try candidate.start(source, at: 0)
        let native = try graph.reserve(slot: logical.node.rawValue, at: 0)
        entries[logical.node.rawValue] = .init(logical: logical, native: native, start: 0, next: 0, admitted: true)
        timeline = candidate
        return logical
    }

    /// The caller sets the boundary before feeding any samples which need the
    /// incoming/outgoing envelopes. `admit` later verifies actual prepared data.
    func reserveNext(_ source: Timeline.Source, expectedActive: Lease, at start: Int64) throws -> Lease {
        try check(source)
        guard !reportedEnd, let entry = entries[expectedActive.node.rawValue], entry.logical == expectedActive,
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
    func append(_ chunk: SingleOutputLocalDecoder.Chunk, to lease: Lease) throws {
        let buffer = chunk.buffer
        guard !failed, var entry = entries[lease.node.rawValue], entry.logical == lease,
              !entry.sealed, entry.admitted else { throw Failure.staleLease }
        guard chunk.startFrame == entry.next - entry.start else { throw Failure.invalidBoundary }
        let (end, overflow) = entry.next.addingReportingOverflow(Int64(buffer.frameLength))
        guard !overflow, end <= entry.naturalEnd else { throw Failure.invalidBoundary }
        try graph.append(buffer, to: entry.native, at: entry.next)
        entry.next = end
        entries[lease.node.rawValue] = entry
    }

    /// For stage 1, the outgoing source plays to its real EOF. Later the DJ
    /// planner may admit a shorter explicit trim before committing any PCM.
    func seal(_ lease: Lease) throws {
        guard !failed, var entry = entries[lease.node.rawValue], entry.logical == lease,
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
               prepared: [SingleOutputLocalDecoder.Chunk]) throws -> Timeline.Handoff {
        guard !failed, let a = entries[outgoing.node.rawValue], a.logical == outgoing,
              var b = entries[incoming.node.rawValue], b.logical == incoming, !b.admitted,
              a.admitted, a.sealed else { throw Failure.staleLease }
        let cursor = try graph.renderedFrames()
        guard end == a.naturalEnd, b.start >= cursor, b.start <= end,
              !prepared.isEmpty, prepared.count <= 16 else { throw Failure.invalidBoundary }
        var coverage: Int64 = 0
        for chunk in prepared {
            let buffer = chunk.buffer
            guard chunk.startFrame == coverage, buffer.frameLength > 0,
                  buffer.frameLength <= graph.maximumChunkFrames,
                  buffer.format.commonFormat == .pcmFormatFloat32, !buffer.format.isInterleaved,
                  buffer.format.channelCount == 2, buffer.format.sampleRate == format.sampleRate,
                  let channels = buffer.floatChannelData else { throw Failure.invalidBoundary }
            for channel in 0..<2 {
                for i in 0..<Int(buffer.frameLength) where !channels[channel][i].isFinite {
                    throw Failure.invalidBoundary
                }
            }
            coverage += Int64(buffer.frameLength)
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
        guard !failed, started, let active, let a = entries[active.node.rawValue] else {
            throw Failure.wrongState
        }
        let cursor = try graph.renderedFrames()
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
                  old.logical == retired.retired, old.sealed else { return try underflow() }
            do { try graph.retire(old.native) }
            catch Native.GraphError.unavailableClock {
                // Clock uncertainty neither retires a node nor stops the live graph.
                // Keep the pending retirement fence; a later poll may prove it.
                return .init(promotion: promotion, naturalEnd: nil)
            }
            catch { failed = true; timeline.failGraph(); graph.invalidate(); throw error }
            entries[retired.retired.node.rawValue] = nil
            guard timeline.acknowledgeRetired(retired.retired) else { return try underflow() }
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
