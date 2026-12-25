import AVFoundation
import Foundation

/// Worker-owned bounded decoder for the persistent output graph. The caller must pass a URL
/// from its own *complete, authorized* download inventory; this class does not grant authorization,
/// download anything, or consult a remote service. The authorized file must remain immutable for
/// this decoder's lifetime. Only one owner may read/seek at a time.
final class SingleOutputLocalDecoder: @unchecked Sendable {
    enum Failure: Error, Equatable, Sendable {
        case unavailableFile, unsupportedFormat, invalidPosition, invalidChunkSize
        case corruptPCM, truncatedFile, conversionFailed, resetRequired
    }

    struct Chunk {
        /// Position on the canonical 48 kHz media timeline (not decoded input read-ahead).
        let startFrame: Int64
        let buffer: AVAudioPCMBuffer
    }

    static let sampleRate: Double = 48_000
    static let maxChunkFrames: AVAudioFrameCount = 4096
    let sourceFrameCount: Int64
    let sourceSampleRate: Double
    let frameCount: Int64
    let outputFormat: AVAudioFormat

    // AVAudioFile never receives ISO BMFF. M4A has a separate restricted
    // AVAssetReader path with structural self-contained admission.
    private static let supportedExtensions: Set<String> = ["wav", "aiff", "aif", "caf", "mp3", "flac", "aac"]
    private let input: ConverterInput
    private let sourceRate: Int64
    private let converter: AVAudioConverter?
    private var cursor: Int64 = 0
    private var failed = false

    // Serialize accidental overlapping calls too. This is a decoder/worker lock, NEVER the render callback.
    private let lock = NSLock()

    /// Intentionally requires recognizable self-contained container bytes *before* AVFoundation opens
    /// the path. Extensions alone are not a security check. Reject unknown variants, do not sniff via network.
    private static func checkContainer(_ url: URL) throws {
        let ext = url.pathExtension.lowercased()
        guard url.isFileURL, (url.host ?? "").isEmpty || url.host == "localhost",
              supportedExtensions.contains(ext),
              try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]).isRegularFile == true,
              try url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else {
            throw Failure.unavailableFile
        }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let b = Array(try handle.read(upToCount: 12) ?? Data())
        func has(_ bytes: [UInt8], at index: Int = 0) -> Bool {
            b.count >= index + bytes.count && b[index..<(index + bytes.count)].elementsEqual(bytes)
        }
        func ascii(_ value: String, at index: Int = 0) -> Bool { has(Array(value.utf8), at: index) }
        let matches: Bool
        switch ext {
        case "wav": matches = ascii("RIFF") && ascii("WAVE", at: 8)
        case "aiff", "aif": matches = ascii("FORM") && (ascii("AIFF", at: 8) || ascii("AIFC", at: 8))
        case "caf": matches = ascii("caff")
        case "flac": matches = ascii("fLaC")
        case "mp3": matches = ascii("ID3") || (b.count >= 2 && b[0] == 0xff && b[1] & 0xe6 == 0xe2)
        case "aac": matches = b.count >= 2 && b[0] == 0xff && b[1] & 0xf6 == 0xf0 // ADTS only
        default: matches = false
        }
        guard matches else { throw Failure.unsupportedFormat }
    }

    static func openAuthorizedDownload(at url: URL, expectedBytes: Int64? = nil) async throws -> SingleOutputLocalDecoder {
        try Task.checkCancellation()
        if url.pathExtension.lowercased() == "m4a" {
            // Expected size comes from immutable DownloadStore authorization.
            // There is no AVAudioFile fallback for a rejected ISO BMFF source.
            guard let expectedBytes else { throw Failure.unavailableFile }
            return try await openM4A(url: url, expectedBytes: expectedBytes)
        }
        try checkContainer(url)
        let asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: NSNumber(value: AVAssetReferenceRestrictions.forbidAll.rawValue)
        ])
        guard !(try await asset.load(.hasProtectedContent)) else { throw Failure.unavailableFile }
        try Task.checkCancellation()
        let file = try AVAudioFile(forReading: url, commonFormat: .pcmFormatFloat32, interleaved: false)
        let result = try SingleOutputLocalDecoder(file: file, ext: url.pathExtension.lowercased())
        try Task.checkCancellation()
        return result
    }

    private init(file: AVAudioFile, ext: String) throws {
        let fmt = file.processingFormat
        let codec = file.fileFormat.streamDescription.pointee.mFormatID
        // For each independently recognized elementary container, restrict the actual decoded codec as well.
        let allowedCodec: Bool
        switch ext {
        case "wav", "aiff", "aif", "caf": allowedCodec = codec == kAudioFormatLinearPCM
        case "mp3": allowedCodec = codec == kAudioFormatMPEGLayer3
        case "flac": allowedCodec = codec == kAudioFormatFLAC
        case "aac": allowedCodec = codec == kAudioFormatMPEG4AAC
        default: allowedCodec = false
        }
        guard allowedCodec, fmt.commonFormat == .pcmFormatFloat32, !fmt.isInterleaved,
              (1...2).contains(fmt.channelCount), (8_000...96_000).contains(fmt.sampleRate),
              fmt.sampleRate.rounded() == fmt.sampleRate, file.length > 0,
              file.length <= Int64(UInt32.max),
              let stereo = AVAudioFormat(standardFormatWithSampleRate: fmt.sampleRate, channels: 2),
              let canonical = AVAudioFormat(standardFormatWithSampleRate: Self.sampleRate, channels: 2) else {
            throw Failure.unsupportedFormat
        }
        let rate = Int64(fmt.sampleRate)
        // Round duration down to a whole output sample. Input and output limits avoid overflow.
        let outputFrames = file.length * 48_000 / rate
        guard outputFrames > 0, outputFrames <= Int64(UInt32.max) else { throw Failure.unsupportedFormat }
        let resampler: AVAudioConverter?
        if rate == 48_000 {
            resampler = nil
        } else {
            guard let c = AVAudioConverter(from: stereo, to: canonical) else { throw Failure.unsupportedFormat }
            // No artificial leading/trailing priming frames in the canonical timeline.
            c.primeMethod = .none
            resampler = c
        }
        input = ConverterInput(file: file, stereo: stereo)
        sourceFrameCount = file.length
        sourceSampleRate = fmt.sampleRate
        sourceRate = rate
        frameCount = outputFrames
        outputFormat = canonical
        converter = resampler
    }

    private init(m4a: M4AReader, sourceFrames: Int64) throws {
        let rate = Int64(m4a.sampleRate)
        guard sourceFrames > 0, sourceFrames <= Int64(UInt32.max),
              let canonical = AVAudioFormat(standardFormatWithSampleRate: Self.sampleRate, channels: 2) else {
            throw Failure.unsupportedFormat
        }
        let outputFrames = sourceFrames * 48_000 / rate
        guard outputFrames > 0, outputFrames <= Int64(UInt32.max) else { throw Failure.unsupportedFormat }
        if rate == 48_000 {
            converter = nil
        } else {
            guard let c = AVAudioConverter(from: m4a.stereo, to: canonical) else { throw Failure.unsupportedFormat }
            c.primeMethod = .none
            converter = c
        }
        input = ConverterInput(m4a: m4a)
        sourceFrameCount = sourceFrames
        sourceSampleRate = m4a.sampleRate
        sourceRate = rate
        frameCount = outputFrames
        outputFormat = canonical
    }

    private static func openM4A(url: URL, expectedBytes: Int64) async throws -> SingleOutputLocalDecoder {
        guard let stamp = M4AFileIdentity(url: url, expectedBytes: expectedBytes) else { throw Failure.unavailableFile }
        _ = try SingleOutputM4AAdmission.inspect(url: url, expectedBytes: expectedBytes)
        guard stamp.isCurrent else { throw Failure.unavailableFile }
        let asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: NSNumber(value: AVAssetReferenceRestrictions.forbidAll.rawValue)
        ])
        guard !(try await asset.load(.hasProtectedContent)), stamp.isCurrent else { throw Failure.unavailableFile }
        let audio = try await asset.loadTracks(withMediaType: .audio)
        guard audio.count == 1, let track = audio.first else { throw Failure.unsupportedFormat }
        let formats = try await track.load(.formatDescriptions)
        guard formats.count == 1, let format = formats.first,
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee,
              asbd.mFormatID == kAudioFormatMPEG4AAC,
              (1...2).contains(asbd.mChannelsPerFrame), (8_000...96_000).contains(asbd.mSampleRate),
              asbd.mSampleRate.rounded() == asbd.mSampleRate else { throw Failure.unsupportedFormat }
        // Only a contiguous timeline starting at zero; a nonzero edit gap is
        // not permission to insert silent media or guess a presentation position.
        let range = try await track.load(.timeRange)
        guard range.start.isNumeric, CMTimeCompare(range.start, .zero) == 0,
              range.duration.isNumeric, range.duration.seconds > 0, range.duration.seconds <= 3600,
              stamp.isCurrent else { throw Failure.unsupportedFormat }
        try Task.checkCancellation()
        let m4a = try M4AReader(asset: asset, track: track, stamp: stamp, sampleRate: asbd.mSampleRate,
                               channels: asbd.mChannelsPerFrame)
        // AAC packet counts and nominal track duration do not determine exact
        // decoded PCM (priming, padding, edit lists). Scan the restricted reader
        // in bounded blocks, retain no samples, and verify presentation continuity.
        let frames = try m4a.preflight()
        guard CMTimeCompare(range.duration, CMTime(value: frames, timescale: Int32(asbd.mSampleRate))) == 0,
              stamp.isCurrent else { throw Failure.truncatedFile }
        try m4a.reopen()
        let result = try SingleOutputLocalDecoder(m4a: m4a, sourceFrames: frames)
        try Task.checkCancellation()
        return result
    }

    /// Callback state is confined to the synchronous AVAudioConverter.convert invocation under decoder lock.
    /// Float32 stereo input explicitly duplicates mono before sample rate conversion; never downmix stereo.
    private final class ConverterInput: @unchecked Sendable {
        let file: AVAudioFile?
        let m4a: M4AReader?
        let stereo: AVAudioFormat
        var error: (any Error)?
        init(file: AVAudioFile, stereo: AVAudioFormat) { self.file = file; m4a = nil; self.stereo = stereo }
        init(m4a: M4AReader) { file = nil; self.m4a = m4a; stereo = m4a.stereo }
        var position: Int64 { file?.framePosition ?? m4a?.consumedFrames ?? 0 }
        func verifyIdentity() throws {
            if let m4a, !m4a.isCurrent { throw Failure.unavailableFile }
        }
        func cancel() { m4a?.cancel() }

        func reset(to frame: Int64) throws {
            if let file {
                file.framePosition = frame
                guard file.framePosition == frame else { throw Failure.invalidPosition }
            } else if let m4a, frame == 0 {
                try m4a.reopen()
            } else { throw Failure.invalidPosition }
        }

        func next(_ requested: AVAudioPacketCount) throws -> AVAudioPCMBuffer? {
            try Task.checkCancellation()
            if let m4a { return try m4a.next(requested) }
            guard let file else { throw Failure.conversionFailed }
            let remaining = file.length - file.framePosition
            guard remaining > 0 else { return nil }
            let n = AVAudioFrameCount(min(remaining, Int64(min(requested, SingleOutputLocalDecoder.maxChunkFrames))))
            guard n > 0,
                  let decoded = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: n),
                  let block = AVAudioPCMBuffer(pcmFormat: stereo, frameCapacity: n) else { throw Failure.conversionFailed }
            try file.read(into: decoded, frameCount: n)
            guard decoded.frameLength == n, let src = decoded.floatChannelData, let dest = block.floatChannelData else {
                throw Failure.truncatedFile
            }
            block.frameLength = decoded.frameLength
            for i in 0..<Int(block.frameLength) {
                let left = src[0][i], right = src[file.processingFormat.channelCount == 1 ? 0 : 1][i]
                guard left.isFinite, right.isFinite else { throw Failure.corruptPCM }
                dest[0][i] = left; dest[1][i] = right
            }
            return block
        }

        func provide(_ count: AVAudioPacketCount, status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
            if error != nil { status.pointee = .noDataNow; return nil }
            do {
                if let block = try next(count) { status.pointee = .haveData; return block }
                status.pointee = .endOfStream; return nil
            } catch {
                self.error = error
                status.pointee = .noDataNow; return nil
            }
        }
    }

    func read(maxFrames: AVAudioFrameCount = SingleOutputLocalDecoder.maxChunkFrames) throws -> Chunk? {
        lock.lock(); defer { lock.unlock() }
        guard (1...Self.maxChunkFrames).contains(maxFrames) else { throw Failure.invalidChunkSize }
        guard !failed else { throw Failure.resetRequired }
        do { return try readLocked(maxFrames: maxFrames) }
        catch { failed = true; input.cancel(); throw error }
    }

    /// Permanently reject old work. Explicit seek may reopen a still-authorized
    /// decoder, but a cancelled source feed never reuses it.
    func cancel() {
        lock.lock(); defer { lock.unlock() }
        failed = true
        input.cancel()
    }

    private func readLocked(maxFrames: AVAudioFrameCount) throws -> Chunk? {
        try Task.checkCancellation()
        try input.verifyIdentity()
        guard cursor < frameCount else { return nil }
        let count = AVAudioFrameCount(min(frameCount - cursor, Int64(maxFrames)))
        let block: AVAudioPCMBuffer
        if let converter {
            guard let out = AVAudioPCMBuffer(pcmFormat: outputFormat, frameCapacity: count) else {
                throw Failure.conversionFailed
            }
            let state = input
            var conversionError: NSError?
            let result = converter.convert(to: out, error: &conversionError) { count, status in
                state.provide(count, status: status)
            }
            if let error = state.error { throw error }
            if let conversionError { throw conversionError }
            // A short positive output is legal (e.g. converter internal input demand). Empty before
            // our expected media end is an error, NOT a valid silent buffer or a natural EOF.
            guard result != .error, out.frameLength > 0 else { throw Failure.truncatedFile }
            block = out
        } else {
            guard let out = try input.next(count) else { throw Failure.truncatedFile }
            block = out
        }
        guard block.frameLength > 0, block.frameLength <= count,
              let data = block.floatChannelData else { throw Failure.conversionFailed }
        for c in 0..<2 {
            for i in 0..<Int(block.frameLength) where !data[c][i].isFinite { throw Failure.corruptPCM }
        }
        // The last full canonical sample can precede the final fractional input sample. Verify
        // the bounded remaining source tail instead of declaring EOF on an unverified/truncated file.
        if cursor + Int64(block.frameLength) == frameCount {
            let remaining = sourceFrameCount - input.position
            guard remaining >= 0, remaining <= Int64(Self.maxChunkFrames) else { throw Failure.conversionFailed }
            var tailRemaining = remaining
            while tailRemaining > 0 {
                guard let tail = try input.next(AVAudioFrameCount(tailRemaining)),
                      tail.frameLength > 0, Int64(tail.frameLength) <= tailRemaining else { throw Failure.truncatedFile }
                tailRemaining -= Int64(tail.frameLength)
            }
            // Do not infer completion of a restricted AVAssetReader merely
            // from the preflight count. Confirm no extra decoded media or reader error.
            if input.m4a != nil {
                guard try input.next(1) == nil, input.position == sourceFrameCount else { throw Failure.truncatedFile }
            }
        }
        try Task.checkCancellation()
        try input.verifyIdentity()
        let chunk = Chunk(startFrame: cursor, buffer: block)
        cursor += Int64(block.frameLength)
        return chunk
    }

    /// Explicit caller seek only. Reset converter at a common integer source/output sample boundary,
    /// then discard at most one rational-rate period to reach the exact requested canonical frame.
    /// This preserves the timeline/phase grid but cannot preserve a resampling filter's pre-seek history.
    func seek(to frame: Int64) throws {
        lock.lock(); defer { lock.unlock() }
        guard (0...frameCount).contains(frame) else { throw Failure.invalidPosition }
        try Task.checkCancellation()
        failed = true
        defer { if failed { input.cancel() } }
        input.error = nil
        converter?.reset()
        if input.m4a != nil {
            // Explicit M4A seeks reopen and decode/discard from the beginning.
            // This preserves AAC priming and the resampler history exactly, at
            // the cost of bounded memory but O(position) decode time.
            try input.reset(to: 0)
            cursor = 0
            while cursor < frame {
                guard try readLocked(maxFrames: AVAudioFrameCount(min(frame - cursor, Int64(Self.maxChunkFrames)))) != nil else {
                    throw Failure.truncatedFile
                }
            }
        } else if frame == frameCount {
            try input.reset(to: sourceFrameCount)
            cursor = frame
        } else {
            let divisor = Self.gcd(sourceRate, 48_000)
            let period = 48_000 / divisor
            cursor = frame / period * period
            let source = cursor * sourceRate / 48_000
            try input.reset(to: source)
            while cursor < frame {
                guard try readLocked(maxFrames: AVAudioFrameCount(min(frame - cursor, Int64(Self.maxChunkFrames)))) != nil else {
                    throw Failure.truncatedFile
                }
            }
        }
        try Task.checkCancellation()
        failed = false
    }

    /// Additional identity fence for the parser→asset→reader window. The
    /// authoritative DownloadStore authorization still belongs to the source feed.
    private struct M4AFileIdentity: Equatable, Sendable {
        let url: URL
        let bytes: Int64
        let inode, volume: UInt64
        let modified: Date

        init?(url: URL, expectedBytes: Int64) {
            guard url.isFileURL, (url.host ?? "").isEmpty || url.host == "localhost",
                  expectedBytes > 0,
                  let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
                  values.isRegularFile == true, values.isSymbolicLink != true,
                  let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                  attrs[.type] as? FileAttributeType == .typeRegular,
                  let bytes = (attrs[.size] as? NSNumber)?.int64Value, bytes == expectedBytes,
                  let inode = (attrs[.systemFileNumber] as? NSNumber)?.uint64Value,
                  let volume = (attrs[.systemNumber] as? NSNumber)?.uint64Value,
                  let modified = attrs[.modificationDate] as? Date else { return nil }
            self.url = url; self.bytes = bytes; self.inode = inode; self.volume = volume; self.modified = modified
        }

        var isCurrent: Bool { Self(url: url, expectedBytes: bytes) == self }
    }

    /// Backend-owned AVAssetReader and at most one bounded PCM input block.
    /// No AVAssetReader or retained CMSampleBuffer crosses the decoder's lock.
    /// Source output timestamps must describe contiguous, integral source frames.
    private final class M4AReader: @unchecked Sendable {
        private static let maximumNativeBlockFrames = 16_384
        private let asset: AVURLAsset
        private let track: AVAssetTrack
        private let stamp: M4AFileIdentity
        let stereo: AVAudioFormat
        let sampleRate: Double
        private let channels: Int
        private var reader: AVAssetReader?
        private var output: AVAssetReaderTrackOutput?
        private var pending: [Float] = []
        private var pendingOffset = 0
        private var pendingLimit = 0
        private var presentedFrames: Int64 = 0
        private(set) var consumedFrames: Int64 = 0
        private var rawFrames: Int64 = 0
        private var blockCount = 0
        private var expectedFrames: Int64?
        private var completed = false

        init(asset: AVURLAsset, track: AVAssetTrack, stamp: M4AFileIdentity,
             sampleRate: Double, channels: AVAudioChannelCount) throws {
            guard let stereo = AVAudioFormat(standardFormatWithSampleRate: sampleRate, channels: 2) else {
                throw Failure.unsupportedFormat
            }
            self.asset = asset; self.track = track; self.stamp = stamp
            self.sampleRate = sampleRate; self.channels = Int(channels); self.stereo = stereo
            try reopen()
        }

        deinit { reader?.cancelReading() }

        var isCurrent: Bool { stamp.isCurrent }
        func cancel() {
            reader?.cancelReading()
            reader = nil
            output = nil
            pending.removeAll(keepingCapacity: false)
            pendingOffset = 0; pendingLimit = 0
        }

        func reopen() throws {
            try Task.checkCancellation()
            guard stamp.isCurrent else { throw Failure.unavailableFile }
            reader?.cancelReading()
            reader = nil
            output = nil
            pending.removeAll(keepingCapacity: false)
            pendingOffset = 0; pendingLimit = 0; presentedFrames = 0; consumedFrames = 0
            rawFrames = 0; blockCount = 0; completed = false

            let r = try AVAssetReader(asset: asset)
            let o = AVAssetReaderTrackOutput(track: track, outputSettings: [
                AVFormatIDKey: kAudioFormatLinearPCM,
                AVSampleRateKey: sampleRate,
                AVNumberOfChannelsKey: channels,
                AVLinearPCMBitDepthKey: 32,
                AVLinearPCMIsFloatKey: true,
                AVLinearPCMIsNonInterleaved: false,
                AVLinearPCMIsBigEndianKey: false,
            ])
            o.alwaysCopiesSampleData = true
            guard r.canAdd(o) else { throw Failure.unsupportedFormat }
            r.add(o)
            guard stamp.isCurrent, r.startReading() else { throw Failure.unavailableFile }
            reader = r; output = o
        }

        /// Full but bounded-memory decode. Called only on the source worker.
        /// Limit local M4A preflight to one hour of presented audio; an overlong
        /// or pathological source is ineligible rather than partially decoded.
        func preflight() throws -> Int64 {
            while try next(SingleOutputLocalDecoder.maxChunkFrames) != nil { try Task.checkCancellation() }
            guard completed, consumedFrames == presentedFrames, consumedFrames > 0 else { throw Failure.truncatedFile }
            expectedFrames = consumedFrames
            return consumedFrames
        }

        private func exactFrames(_ time: CMTime) throws -> Int64 {
            guard time.isNumeric, time.epoch == 0 else { throw Failure.unsupportedFormat }
            let converted = CMTimeConvertScale(time, timescale: Int32(sampleRate), method: .default)
            guard converted.isNumeric, CMTimeCompare(time, converted) == 0 else { throw Failure.unsupportedFormat }
            return converted.value
        }

        /// Read one native buffer; no implicit silence fill, speed scaling, or
        /// discontinuity correction. Output PTS/duration include AAC trim.
        private func refill() throws {
            try Task.checkCancellation()
            guard stamp.isCurrent, let reader, let output else { throw Failure.unavailableFile }
            guard let sample = output.copyNextSampleBuffer() else {
                guard reader.status == .completed, stamp.isCurrent,
                      expectedFrames.map({ $0 == presentedFrames }) ?? true else { throw Failure.truncatedFile }
                completed = true
                return
            }
            guard blockCount < SingleOutputM4AAdmission.maximumSamples else { throw Failure.unsupportedFormat }
            blockCount += 1
            guard CMSampleBufferDataIsReady(sample),
                  CMGetAttachment(sample, key: kCMSampleBufferAttachmentKey_Reverse, attachmentModeOut: nil) == nil,
                  CMGetAttachment(sample, key: kCMSampleBufferAttachmentKey_SpeedMultiplier, attachmentModeOut: nil) == nil,
                  CMGetAttachment(sample, key: kCMSampleBufferAttachmentKey_EmptyMedia, attachmentModeOut: nil) == nil,
                  CMGetAttachment(sample, key: kCMSampleBufferAttachmentKey_FillDiscontinuitiesWithSilence, attachmentModeOut: nil) == nil,
                  let desc = CMSampleBufferGetFormatDescription(sample),
                  let format = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee,
                  format.mFormatID == kAudioFormatLinearPCM, format.mSampleRate == sampleRate,
                  Int(format.mChannelsPerFrame) == channels, format.mBitsPerChannel == 32,
                  format.mFormatFlags & kAudioFormatFlagIsFloat != 0,
                  format.mFormatFlags & kAudioFormatFlagIsNonInterleaved == 0,
                  format.mFormatFlags & kAudioFormatFlagIsBigEndian == 0,
                  format.mBytesPerFrame == UInt32(channels * MemoryLayout<Float>.size) else { throw Failure.unsupportedFormat }
            let count = CMSampleBufferGetNumSamples(sample)
            guard count > 0, count <= Self.maximumNativeBlockFrames,
                  rawFrames <= Int64(sampleRate * 3602) - Int64(count) else { throw Failure.unsupportedFormat }
            rawFrames += Int64(count)
            let originalStart = try exactFrames(CMSampleBufferGetPresentationTimeStamp(sample))
            let originalDuration = try exactFrames(CMSampleBufferGetDuration(sample))
            let outputStart = try exactFrames(CMSampleBufferGetOutputPresentationTimeStamp(sample))
            let outputDuration = try exactFrames(CMSampleBufferGetOutputDuration(sample))
            let (trimStart, overflow) = outputStart.subtractingReportingOverflow(originalStart)
            guard !overflow, originalDuration == Int64(count), trimStart >= 0, trimStart <= Int64(count),
                  outputDuration >= 0, outputDuration <= Int64(count) - trimStart else { throw Failure.unsupportedFormat }
            // Entirely trimmed priming buffers are decoded but never emitted.
            // Every nonempty output must begin at the exact next media frame.
            if outputDuration > 0 {
                guard outputStart == presentedFrames,
                      outputDuration <= Int64(sampleRate * 3600) - presentedFrames,
                      expectedFrames.map({ outputDuration <= $0 - presentedFrames }) ?? true else {
                    throw Failure.truncatedFile
                }
            }

            guard let block = CMSampleBufferGetDataBuffer(sample) else { throw Failure.corruptPCM }
            let scalarCount = count * channels
            let byteCount = scalarCount * MemoryLayout<Float>.size
            guard CMBlockBufferGetDataLength(block) == byteCount else { throw Failure.corruptPCM }
            var values = [Float](repeating: 0, count: scalarCount)
            let rc = values.withUnsafeMutableBytes { raw -> OSStatus in
                guard let base = raw.baseAddress else { return kCMBlockBufferBadCustomBlockSourceErr }
                return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: raw.count, destination: base)
            }
            guard rc == kCMBlockBufferNoErr, values.allSatisfy(\.isFinite), stamp.isCurrent else { throw Failure.corruptPCM }

            pending = values
            pendingOffset = Int(trimStart)
            pendingLimit = pendingOffset + Int(outputDuration)
            presentedFrames += outputDuration
        }

        func next(_ requested: AVAudioPacketCount) throws -> AVAudioPCMBuffer? {
            try Task.checkCancellation()
            guard requested > 0, stamp.isCurrent else { throw Failure.unavailableFile }
            while pendingOffset >= pendingLimit {
                pending.removeAll(keepingCapacity: false)
                pendingOffset = 0; pendingLimit = 0
                if completed { return nil }
                try refill()
            }
            let n = min(pendingLimit - pendingOffset, Int(min(requested, SingleOutputLocalDecoder.maxChunkFrames)))
            guard n > 0, let out = AVAudioPCMBuffer(pcmFormat: stereo, frameCapacity: AVAudioFrameCount(n)),
                  let dst = out.floatChannelData else { throw Failure.conversionFailed }
            out.frameLength = AVAudioFrameCount(n)
            for i in 0..<n {
                let base = (pendingOffset + i) * channels
                dst[0][i] = pending[base]
                dst[1][i] = pending[base + (channels == 1 ? 0 : 1)]
            }
            try Task.checkCancellation()
            pendingOffset += n; consumedFrames += Int64(n)
            return out
        }
    }

    private static func gcd(_ x: Int64, _ y: Int64) -> Int64 {
        var a = x, b = y
        while b != 0 { (a, b) = (b, a % b) }
        return a
    }
}
