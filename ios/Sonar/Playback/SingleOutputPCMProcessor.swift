import AVFoundation
import AudioToolbox

/// Worker-owned processor for one continuous, fixed-format file decode. This is intentionally not an
/// audio-device callback or a render clock: blocks are processed *before* scheduling. Its private DSP
/// observations must never qualify as live playback, promotion readiness, or acoustic output.
///
/// The snapshot is immutable for this decoded segment. If settings change, the owner must stop feeding
/// old work at a generation fence and either select a compatible transport or explicitly reprepare from
/// the current media position. A new seek/source receives a new processor, never a reset of another slot.
/// Live Blend programs, live rate changes, time-pitch processing, and effects automation at the speaker
/// clock are deliberately not implemented by this adapter. In particular, never attach the Blend
/// controller's live deck DSP directly to ahead-of-render decoding.
final class SingleOutputPCMProcessor {
    enum Failure: Error, Equatable {
        case unsupportedFormat, invalidParameters, invalidPosition, invalidBuffer, nonFiniteInput
        case processingFailed, nonFiniteOutput, unusable
    }

    static let maxChunkFrames: AVAudioFrameCount = 4096
    private let sampleRate: Int32
    private let context: TapContext
    private let snapshot: AudioTapParams.Values
    private var poisoned = false
    private(set) var nextFrame: AVAudioFramePosition

    /// Call on the same serial decoder worker that owns `process`; do not share across tasks/slots.
    init(format: AVAudioFormat, startFrame: AVAudioFramePosition,
         parameters: AudioTapParams.Values, leveler: Bool) throws {
        guard Self.validFormat(format) else { throw Failure.unsupportedFormat }
        guard Self.validParameters(parameters) else { throw Failure.invalidParameters }
        guard startFrame >= 0 else { throw Failure.invalidPosition }
        sampleRate = Int32(format.sampleRate)
        nextFrame = startFrame
        snapshot = parameters

        // The global AudioTap.params changes on the main actor during track handoff. A private copy
        // prevents B's prepared buffers or A's tail from inheriting the other track's settings.
        let params = AudioTapParams()
        params.update(gains: parameters.gains, eqEnabled: parameters.eqEnabled, normalize: parameters.normalize)
        params.updateEffects(pitchRatio: parameters.pitchRatio, reverb: parameters.reverb, space: parameters.space)
        params.updateHeadphones(parameters.headphone, on: parameters.headphoneOn)
        // Reuse the production processing path, including the stereo-linked peak limiter. This idle
        // BlendDeckDSP is strictly owned by this processor; it is not registered with PlaybackEngine.
        let dsp = BlendDeckDSP()
        context = TapContext(params: params, leveler: leveler, blend: dsp)
        context.prepare(format: format.streamDescription.pointee, maxFrames: Int(Self.maxChunkFrames))
    }

    deinit { context.unprepare() }

    /// Compare effective fields, not just version (which may belong to a different account/source).
    /// A caller must separately compare transport speed, linked pitch, Blend mode and source identity.
    func matches(_ parameters: AudioTapParams.Values) -> Bool {
        !poisoned && snapshot.gains == parameters.gains && snapshot.eqEnabled == parameters.eqEnabled
            && snapshot.normalize == parameters.normalize && snapshot.pitchRatio == parameters.pitchRatio
            && snapshot.reverb == parameters.reverb && snapshot.space == parameters.space
            && snapshot.headphone == parameters.headphone && snapshot.headphoneOn == parameters.headphoneOn
    }

    /// Process in place. The caller must not mutate or reuse the buffer after handing it to the graph.
    /// Rejected input does not advance histories or the range. If processing itself fails, discard this
    /// output and the poisoned processor: its internal histories may already have changed.
    func process(_ buffer: AVAudioPCMBuffer, startingFrame: AVAudioFramePosition) throws {
        guard !poisoned else { throw Failure.unusable }
        guard startingFrame == nextFrame else { throw Failure.invalidPosition }
        let count = buffer.frameLength
        guard count > 0, count <= Self.maxChunkFrames, count <= buffer.frameCapacity,
              Self.validFormat(buffer.format), buffer.format.sampleRate == Double(sampleRate) else {
            throw Failure.invalidBuffer
        }
        // AVAudioBuffer exposes two views: audioBufferList describes valid frameLength,
        // mutableAudioBufferList describes frameCapacity (and may refresh its metadata
        // on access). TapContext mutates only the PCM storage addressed by mData, never
        // the list structure. Use the valid-length view, not capacity as evidence.
        try processOwnedList(UnsafeMutablePointer(mutating: buffer.audioBufferList),
                             frameCount: count, startingFrame: startingFrame)
    }

    /// The common processing boundary for already-qualified planar Float32 storage.
    /// Callers must retain actual backing memory throughout the synchronous call;
    /// list metadata is read-only, sample contents are mutable. A malformed-list
    /// regression supplies independent metadata here rather than modifying AVAudioBuffer's
    /// self-managed capacity view. The production wrapper uses this exact same path.
    func processOwnedList(_ list: UnsafeMutablePointer<AudioBufferList>, frameCount count: AVAudioFrameCount,
                          startingFrame: AVAudioFramePosition) throws {
        guard !poisoned else { throw Failure.unusable }
        guard startingFrame == nextFrame else { throw Failure.invalidPosition }
        guard count > 0, count <= Self.maxChunkFrames else { throw Failure.invalidBuffer }
        let (end, overflow) = startingFrame.addingReportingOverflow(Int64(count))
        guard !overflow else { throw Failure.invalidPosition }
        let planes = UnsafeMutableAudioBufferListPointer(list)
        let bytes = Int(count) * MemoryLayout<Float>.stride
        guard planes.count == 2, planes[0].mNumberChannels == 1, planes[1].mNumberChannels == 1,
              Int(planes[0].mDataByteSize) >= bytes, Int(planes[1].mDataByteSize) >= bytes,
              let left = planes[0].mData, let right = planes[1].mData else { throw Failure.invalidBuffer }
        // Require independent Float-aligned, non-overlapping arrays across the entire decoded range.
        let laddr = UInt(bitPattern: left), raddr = UInt(bitPattern: right)
        guard laddr % UInt(MemoryLayout<Float>.alignment) == 0,
              raddr % UInt(MemoryLayout<Float>.alignment) == 0,
              max(laddr, raddr) - min(laddr, raddr) >= UInt(bytes) else { throw Failure.invalidBuffer }
        let l = left.assumingMemoryBound(to: Float.self), r = right.assumingMemoryBound(to: Float.self)
        for i in 0..<Int(count) where !l[i].isFinite || !r[i].isFinite { throw Failure.nonFiniteInput }
        let range = CMTimeRange(start: CMTime(value: startingFrame, timescale: sampleRate),
                                duration: CMTime(value: Int64(count), timescale: sampleRate))
        guard context.process(list, frames: Int(count), range: range) else {
            poisoned = true
            throw Failure.processingFailed
        }
        for i in 0..<Int(count) where !l[i].isFinite || !r[i].isFinite {
            poisoned = true
            throw Failure.nonFiniteOutput
        }
        nextFrame = end
    }

    private static func validFormat(_ format: AVAudioFormat) -> Bool {
        let rate = format.sampleRate
        guard rate.isFinite, (8_000...192_000).contains(rate), rate.rounded() == rate,
              format.commonFormat == .pcmFormatFloat32, format.channelCount == 2,
              !format.isInterleaved else { return false }
        let asbd = format.streamDescription.pointee
        return asbd.mFormatID == kAudioFormatLinearPCM
            && asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0
            && asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0
            && asbd.mFormatFlags & kAudioFormatFlagIsBigEndian == 0
            && asbd.mBitsPerChannel == 32 && asbd.mBytesPerFrame == UInt32(MemoryLayout<Float>.stride)
    }

    private static func validParameters(_ p: AudioTapParams.Values) -> Bool {
        guard p.gains.count == Equalizer.frequencies.count,
              p.gains.allSatisfy({ $0.isFinite && abs($0) <= Equalizer.maxDb }),
              p.pitchRatio.isFinite, (0.5...2).contains(p.pitchRatio),
              p.reverb.isFinite, (0...1).contains(p.reverb), (0...SpaceParams.maxD).contains(p.space) else { return false }
        guard let h = p.headphone else { return true }
        return h.preampDb.isFinite && (-30...10).contains(h.preampDb)
            && !h.filters.isEmpty && h.filters.count <= HeadphoneEQ.maxFilters
            && h.filters.allSatisfy { f in
                f.fc.isFinite && (10...24000).contains(f.fc) && f.q.isFinite && (0.05...20).contains(f.q)
                    && f.gainDb.isFinite && (-30...30).contains(f.gainDb)
            }
    }
}
