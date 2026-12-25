import AVFoundation
import Foundation

/// Value-only, bounded ownership transfer. No mutable AVAudioPCMBuffer or DSP context crosses an actor.
/// The samples stay in memory only. Do not persist, export or log this type.
struct SingleOutputPCMChunk: Sendable {
    let lease: SingleOutputQueueTimeline.Lease
    let startFrame: Int64
    let left: [Float]
    let right: [Float]

    fileprivate init(lease: SingleOutputQueueTimeline.Lease, startFrame: Int64,
                     left: [Float], right: [Float]) {
        self.lease = lease; self.startFrame = startFrame; self.left = left; self.right = right
    }

    var frameCount: Int64 { Int64(left.count) }
    var valid: Bool {
        (1...Int(SingleOutputLocalDecoder.maxChunkFrames)).contains(left.count) && left.count == right.count
            && startFrame >= 0 && left.allSatisfy(\.isFinite) && right.allSatisfy(\.isFinite)
    }

    /// Construct a fresh native buffer on the owning graph actor, only AFTER the coordinator checks lease.
    @MainActor
    func makeBuffer() throws -> AVAudioPCMBuffer {
        guard valid, let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(left.count)),
              let planes = buffer.floatChannelData else { throw SingleOutputSourceFeed.Failure.invalidChunk }
        buffer.frameLength = AVAudioFrameCount(left.count)
        left.withUnsafeBufferPointer { if let p = $0.baseAddress { planes[0].update(from: p, count: left.count) } }
        right.withUnsafeBufferPointer { if let p = $0.baseAddress { planes[1].update(from: p, count: right.count) } }
        return buffer
    }
}

/// One worker actor, one complete authorized file, one immutable DSP snapshot, one graph lease.
/// This actor never creates/starts an audio graph, emits playback events, or changes the live player's state.
actor SingleOutputSourceFeed {
    typealias Source = SingleOutputQueueTimeline.Source
    typealias Lease = SingleOutputQueueTimeline.Lease
    enum Failure: Error, Equatable, Sendable {
        case ineligibleSource, unsupportedPlayback, staleLease, alreadyBound, invalidChunk, invalidPosition, invalidated
    }

    /// Explicit eligibility; callers must not omit live settings or silently coerce to 1x.
    struct Requirements: Sendable {
        let rate: Double
        let liveBeatSync: Bool
        let liveRateOrPitchAutomation: Bool
        var supported: Bool { rate == 1 && !liveBeatSync && !liveRateOrPitchAutomation }
    }

    nonisolated let source: Source
    nonisolated let startFrame: Int64
    private let authorized: DownloadStore.SingleOutputAuthorization
    private let decoder: SingleOutputLocalDecoder
    private let processor: SingleOutputPCMProcessor
    private var lease: Lease?
    private var nextFrame: Int64
    private var invalidated = false

    private init(authorized: DownloadStore.SingleOutputAuthorization, decoder: SingleOutputLocalDecoder,
                 generation: UInt64, startFrame: Int64, parameters: AudioTapParams.Values, leveler: Bool) throws {
        guard authorized.isCurrent(), (0..<decoder.frameCount).contains(startFrame) else { throw Failure.invalidPosition }
        try decoder.seek(to: startFrame)
        processor = try SingleOutputPCMProcessor(format: decoder.outputFormat, startFrame: startFrame,
                                                  parameters: parameters, leveler: leveler)
        source = .init(ref: authorized.ref, generation: generation, frames: decoder.frameCount,
                       sampleRate: SingleOutputLocalDecoder.sampleRate, channels: 2)
        self.authorized = authorized; self.decoder = decoder; self.startFrame = startFrame
        nextFrame = startFrame
    }

    /// The public admission path resolves the ref through the actual DownloadStore index. The caller
    /// additionally owns account/build entitlement admission and must invalidate on revocation/change.
    @MainActor
    static func open(store: DownloadStore, ref: String, generation: UInt64, startFrame: Int64 = 0,
                     requirements: Requirements, parameters: AudioTapParams.Values,
                     leveler: Bool) async throws -> SingleOutputSourceFeed {
        guard requirements.supported else { throw Failure.unsupportedPlayback }
        try Task.checkCancellation()
        guard let authorized = store.singleOutputAuthorization(ref: ref) else { throw Failure.ineligibleSource }
        let worker = Task.detached(priority: .userInitiated) {
            try Task.checkCancellation()
            let decoder = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: authorized.url, expectedBytes: authorized.bytes)
            try Task.checkCancellation()
            return try SingleOutputSourceFeed(authorized: authorized, decoder: decoder, generation: generation,
                                              startFrame: startFrame, parameters: parameters, leveler: leveler)
        }
        let result = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { worker.cancel() })
        try Task.checkCancellation()
        // Recheck the *current* inventory after the async open; never admit a removed or replaced file.
        guard let current = store.singleOutputAuthorization(ref: ref), authorized.isCurrent(),
              current.url == authorized.url, current.bytes == authorized.bytes else { throw Failure.ineligibleSource }
        return result
    }

    /// Bind exactly once to the lease issued after the owner reserves this specific per-open source UUID.
    func bind(to lease: Lease) throws {
        try Task.checkCancellation()
        guard !invalidated else { throw Failure.invalidated }
        guard self.lease == nil else { throw Failure.alreadyBound }
        guard lease.source == source else { throw Failure.staleLease }
        self.lease = lease
    }

    /// Explicitly invalidate old work on user seek/Next/account or settings generation change. A new
    /// position requires a new feed and lease; old chunks can never be re-tagged for the new lease.
    func cancel() { invalidated = true; decoder.cancel() }

    /// Decoded media position, NOT audible/presented position. Only the graph clock can advance playback UI.
    func decodedPosition(expected lease: Lease) throws -> Int64 {
        guard !invalidated else { throw Failure.invalidated }
        guard self.lease == lease else { throw Failure.staleLease }
        return nextFrame
    }

    func read(expected lease: Lease, maxFrames: AVAudioFrameCount = SingleOutputLocalDecoder.maxChunkFrames) throws -> SingleOutputPCMChunk? {
        guard !invalidated else { throw Failure.invalidated }
        guard self.lease == lease else { throw Failure.staleLease }
        do {
            try Task.checkCancellation()
            guard authorized.isCurrent() else { throw Failure.ineligibleSource }
            guard let decoded = try decoder.read(maxFrames: maxFrames) else {
                guard nextFrame == source.frames else { throw Failure.invalidChunk }
                return nil
            }
            guard decoded.startFrame == nextFrame else { throw Failure.invalidPosition }
            try processor.process(decoded.buffer, startingFrame: nextFrame)
            let count = Int(decoded.buffer.frameLength)
            guard (1...Int(SingleOutputLocalDecoder.maxChunkFrames)).contains(count),
                  let planes = decoded.buffer.floatChannelData, authorized.isCurrent() else { throw Failure.invalidChunk }
            let result = SingleOutputPCMChunk(lease: lease, startFrame: nextFrame,
                left: Array(UnsafeBufferPointer(start: planes[0], count: count)),
                right: Array(UnsafeBufferPointer(start: planes[1], count: count)))
            guard result.valid, nextFrame + result.frameCount <= source.frames else { throw Failure.invalidChunk }
            try Task.checkCancellation()
            nextFrame += result.frameCount
            return result
        } catch {
            // Decode or processing may have advanced internal state. No hidden retry/seek on any fault.
            invalidated = true
            decoder.cancel()
            throw error
        }
    }
}
