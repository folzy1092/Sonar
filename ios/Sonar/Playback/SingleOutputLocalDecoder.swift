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

    // No compressed ISO BMFF/QuickTime containers yet: AVAudioFile does not accept the URL asset's
    // reference restrictions. Do not pass .m4a/.mp4 (including mislabeled dref containers) to it.
    private static let supportedExtensions: Set<String> = ["wav", "aiff", "aif", "caf", "mp3", "flac", "aac"]
    private let file: AVAudioFile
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

    static func openAuthorizedDownload(at url: URL) async throws -> SingleOutputLocalDecoder {
        try Task.checkCancellation()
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
        self.file = file
        input = ConverterInput(file: file, stereo: stereo)
        sourceFrameCount = file.length
        sourceSampleRate = fmt.sampleRate
        sourceRate = rate
        frameCount = outputFrames
        outputFormat = canonical
        converter = resampler
    }

    /// Callback state is confined to the synchronous AVAudioConverter.convert invocation under decoder lock.
    /// Float32 stereo input explicitly duplicates mono before sample rate conversion; never downmix stereo.
    private final class ConverterInput: @unchecked Sendable {
        let file: AVAudioFile
        let stereo: AVAudioFormat
        var error: (any Error)?
        init(file: AVAudioFile, stereo: AVAudioFormat) { self.file = file; self.stereo = stereo }

        func next(_ requested: AVAudioPacketCount) throws -> AVAudioPCMBuffer? {
            try Task.checkCancellation()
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
        catch { failed = true; throw error }
    }

    private func readLocked(maxFrames: AVAudioFrameCount) throws -> Chunk? {
        try Task.checkCancellation()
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
            let remaining = sourceFrameCount - file.framePosition
            guard remaining >= 0, remaining <= Int64(Self.maxChunkFrames) else { throw Failure.conversionFailed }
            if remaining > 0 {
                guard let tail = try input.next(AVAudioFrameCount(remaining)),
                      Int64(tail.frameLength) == remaining else { throw Failure.truncatedFile }
            }
        }
        try Task.checkCancellation()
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
        input.error = nil
        converter?.reset()
        if frame == frameCount {
            file.framePosition = sourceFrameCount; cursor = frame
        } else {
            let divisor = Self.gcd(sourceRate, 48_000)
            let period = 48_000 / divisor
            cursor = frame / period * period
            let source = cursor * sourceRate / 48_000
            file.framePosition = source
            guard file.framePosition == source else { throw Failure.invalidPosition }
            while cursor < frame {
                guard try readLocked(maxFrames: AVAudioFrameCount(min(frame - cursor, Int64(Self.maxChunkFrames)))) != nil else {
                    throw Failure.truncatedFile
                }
            }
        }
        try Task.checkCancellation()
        failed = false
    }

    private static func gcd(_ x: Int64, _ y: Int64) -> Int64 {
        var a = x, b = y
        while b != 0 { (a, b) = (b, a % b) }
        return a
    }
}
