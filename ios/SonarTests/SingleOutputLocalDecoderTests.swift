import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class SingleOutputLocalDecoderTests: XCTestCase {
    // Synthetic tones only, never actual downloads or network assets. Files are closed before admission.
    private func localFile(_ directory: URL, name: String, rate: Double, channels: AVAudioChannelCount,
                           frames: AVAudioFrameCount) throws -> URL {
        let url = directory.appendingPathComponent(name + ".wav")
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: channels))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
        buffer.frameLength = frames
        let data = try XCTUnwrap(buffer.floatChannelData)
        for c in 0..<Int(channels) {
            for i in 0..<Int(frames) {
                data[c][i] = Float(0.20 * sin(2 * .pi * (c == 0 ? 400 : 800) * Double(i) / rate))
            }
        }
        let file = try AVAudioFile(forWriting: url, settings: format.settings)
        try file.write(from: buffer)
        return url
    }

    /// Native AAC encoding of generated test tones, no user/provider music.
    private func localM4A(_ directory: URL, name: String, rate: Double,
                          channels: AVAudioChannelCount, frames: AVAudioFrameCount) throws -> URL {
        let url = directory.appendingPathComponent(name + ".m4a")
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: channels))
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: rate,
            AVNumberOfChannelsKey: channels,
            AVEncoderBitRateKey: channels == 1 ? 64_000 : 128_000,
        ]
        do {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
            buffer.frameLength = frames
            let data = try XCTUnwrap(buffer.floatChannelData)
            for c in 0..<Int(channels) {
                for i in 0..<Int(frames) {
                    let hz = c == 0 ? 400.0 : 800.0
                    data[c][i] = Float(0.20 * sin(2 * .pi * hz * Double(i) / rate))
                }
            }
            let file = try AVAudioFile(forWriting: url, settings: settings,
                                       commonFormat: .pcmFormatFloat32, interleaved: false)
            try file.write(from: buffer)
        }
        return url
    }

    // Keep non-Sendable AVFoundation objects in a single nonisolated async
    // context; only the independent track-duration oracle crosses to XCTest.
    private nonisolated static func nativeAACFrames(at url: URL, rate: Int32) async throws
        -> (frames: Int64, exactComparison: Int32) {
        let asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: NSNumber(value: AVAssetReferenceRestrictions.forbidAll.rawValue)
        ])
        let tracks = try await asset.loadTracks(withMediaType: .audio)
        let track = try XCTUnwrap(tracks.first)
        let range = try await track.load(.timeRange)
        let frames = CMTimeConvertScale(range.duration, timescale: rate, method: .default)
        return (frames.value, CMTimeCompare(range.duration, frames))
    }

    private func exactBytes(_ url: URL) throws -> Int64 {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        return try XCTUnwrap((attributes[.size] as? NSNumber)?.int64Value)
    }

    private func temp() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func tone(_ values: [Float], at hertz: Double) -> Double {
        let skip = 4_800, count = 4_800
        guard values.count >= skip + count else { return 0 }
        var re = 0.0, im = 0.0
        for i in 0..<count {
            let phase = Double(i) * 2 * .pi * hertz / 48_000
            re += Double(values[i + skip]) * cos(phase)
            im += Double(values[i + skip]) * sin(phase)
        }
        return 2 * hypot(re, im) / Double(count)
    }

    func testNativeFormatsStreamToExactCanonicalFramesAndKeepChannels() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        for (rate, channels) in [(44_100.0, AVAudioChannelCount(1)), (48_000, 2), (96_000, 2)] {
            let inputFrames = AVAudioFrameCount(rate) + 7 // intentionally not aligned to chunk or conversion ratio
            let url = try localFile(dir, name: "\(rate)-\(channels)", rate: rate, channels: channels, frames: inputFrames)
            let source = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url)
            XCTAssertEqual(source.sourceFrameCount, Int64(inputFrames))
            XCTAssertEqual(source.sourceSampleRate, rate)
            XCTAssertEqual(source.frameCount, Int64(inputFrames) * 48_000 / Int64(rate))
            var cursor: Int64 = 0
            var left: [Float] = [], right: [Float] = []
            while let chunk = try source.read(maxFrames: 1001) {
                XCTAssertEqual(chunk.startFrame, cursor)
                XCTAssertGreaterThan(chunk.buffer.frameLength, 0)
                XCTAssertLessThanOrEqual(chunk.buffer.frameLength, 1001)
                XCTAssertEqual(chunk.buffer.format.sampleRate, 48_000)
                XCTAssertEqual(chunk.buffer.format.channelCount, 2)
                XCTAssertEqual(chunk.buffer.format.commonFormat, .pcmFormatFloat32)
                XCTAssertFalse(chunk.buffer.format.isInterleaved)
                let c = try XCTUnwrap(chunk.buffer.floatChannelData)
                let n = Int(chunk.buffer.frameLength)
                left.append(contentsOf: UnsafeBufferPointer(start: c[0], count: n))
                right.append(contentsOf: UnsafeBufferPointer(start: c[1], count: n))
                cursor += Int64(n)
            }
            XCTAssertEqual(cursor, source.frameCount)
            XCTAssertNil(try source.read())
            XCTAssertEqual(left.count, right.count)
            XCTAssertTrue(left.allSatisfy(\.isFinite)); XCTAssertTrue(right.allSatisfy(\.isFinite))
            XCTAssertGreaterThan(tone(left, at: 400), 0.15)
            XCTAssertLessThan(tone(left, at: 800), 0.015)
            if channels == 1 {
                XCTAssertEqual(left, right)
            } else {
                XCTAssertGreaterThan(tone(right, at: 800), 0.15)
                XCTAssertLessThan(tone(right, at: 400), 0.015)
            }
        }
    }

    func testExplicitSeekUsesCanonicalFrameCoordinatesAndEOF() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = try localFile(dir, name: "seek", rate: 44_100, channels: 2, frames: 22_053)
        let source = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url)
        for frame in [Int64(123), 7_187, source.frameCount - 5, 0, 12_198] {
            try source.seek(to: frame)
            let chunk = try XCTUnwrap(source.read(maxFrames: 5))
            XCTAssertEqual(chunk.startFrame, frame)
            XCTAssertEqual(chunk.buffer.frameLength, 5)
        }
        try source.seek(to: source.frameCount)
        XCTAssertNil(try source.read())
        XCTAssertThrowsError(try source.seek(to: source.frameCount + 1))
        XCTAssertThrowsError(try source.seek(to: -1))
        XCTAssertThrowsError(try source.read(maxFrames: 4097))
        try source.seek(to: 0)
        let cancelled = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            _ = try source.read()
        }
        do { try await cancelled.value; XCTFail("Cancelled read emitted a chunk") }
        catch is CancellationError { }
        XCTAssertThrowsError(try source.read())
        try source.seek(to: 123)
        XCTAssertEqual(try source.read(maxFrames: 1)?.startFrame, 123)
    }

    func testNativeM4ADecodesLocalAACAndPreservesCanonicalStereo() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        for (rate, channels) in [(44_100.0, AVAudioChannelCount(2)), (48_000, 1)] {
            let sourceFrames = AVAudioFrameCount(rate) + 77 // exercise AAC final padding
            let url = try localM4A(dir, name: "aac-\(rate)-\(channels)", rate: rate, channels: channels, frames: sourceFrames)
            let bytes = try exactBytes(url)
            // Structural admission is mandatory even for an actual native encoder output.
            XCTAssertGreaterThan(try SingleOutputM4AAdmission.inspect(url: url, expectedBytes: bytes,
                onUnsupported: { XCTFail("native synthetic AAC structural rejection: \($0)") }).sampleCount, 0)
            let source = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url, expectedBytes: bytes)
            XCTAssertEqual(source.sourceSampleRate, rate)
            let oracle = try await Self.nativeAACFrames(at: url, rate: Int32(rate))
            XCTAssertEqual(oracle.exactComparison, 0)
            XCTAssertEqual(source.sourceFrameCount, oracle.frames)
            XCTAssertEqual(source.frameCount, oracle.frames * 48_000 / Int64(rate))
            XCTAssertLessThan(abs(source.sourceFrameCount - Int64(sourceFrames)), 4096,
                              "AAC encoder padding/trim must not create unexplained duration")
            var left: [Float] = [], right: [Float] = []
            while let chunk = try source.read(maxFrames: 1001) {
                XCTAssertEqual(chunk.startFrame, Int64(left.count))
                XCTAssertEqual(chunk.buffer.format.sampleRate, 48_000)
                XCTAssertEqual(chunk.buffer.format.channelCount, 2)
                XCTAssertFalse(chunk.buffer.format.isInterleaved)
                XCTAssertGreaterThan(chunk.buffer.frameLength, 0)
                XCTAssertLessThanOrEqual(chunk.buffer.frameLength, 1001)
                let c = try XCTUnwrap(chunk.buffer.floatChannelData)
                let n = Int(chunk.buffer.frameLength)
                left.append(contentsOf: UnsafeBufferPointer(start: c[0], count: n))
                right.append(contentsOf: UnsafeBufferPointer(start: c[1], count: n))
            }
            XCTAssertEqual(Int64(left.count), source.frameCount)
            XCTAssertEqual(left.count, right.count)
            XCTAssertNil(try source.read())
            guard left.count >= 10_000 else { return XCTFail("unexpected short AAC output") }
            XCTAssertTrue(left.allSatisfy(\.isFinite)); XCTAssertTrue(right.allSatisfy(\.isFinite))
            XCTAssertGreaterThan(tone(left, at: 400), 0.13)
            XCTAssertLessThan(tone(left, at: 800), 0.03)
            if channels == 1 {
                XCTAssertEqual(left, right, "explicit mono duplication")
            } else {
                XCTAssertGreaterThan(tone(right, at: 800), 0.13)
                XCTAssertLessThan(tone(right, at: 400), 0.03)
            }

            // Explicit M4A seek replays the restricted decoder/resampler from zero.
            // Compare actual PCM, not simply the requested seek number.
            for frame in [Int64(123), 9_001, source.frameCount - 33, 0] {
                try source.seek(to: frame)
                let seek = try XCTUnwrap(source.read(maxFrames: 33))
                XCTAssertEqual(seek.startFrame, frame)
                let c = try XCTUnwrap(seek.buffer.floatChannelData)
                for i in 0..<Int(seek.buffer.frameLength) {
                    XCTAssertEqual(c[0][i], left[Int(frame) + i], accuracy: 0.003)
                    XCTAssertEqual(c[1][i], right[Int(frame) + i], accuracy: 0.003)
                }
            }
            try source.seek(to: source.frameCount)
            XCTAssertNil(try source.read())
        }
    }

    func testM4AFailsClosedOnMissingAuthorizationWrongLengthAndCancellation() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = try localM4A(dir, name: "safe", rate: 48_000, channels: 2, frames: 16_000)
        let bytes = try exactBytes(url)
        do {
            _ = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url)
            XCTFail("M4A without expected local byte count was admitted")
        } catch { }
        do {
            _ = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url, expectedBytes: bytes + 1)
            XCTFail("wrong byte count admitted")
        } catch { }
        let cancelled = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url, expectedBytes: bytes)
        }
        do { _ = try await cancelled.value; XCTFail("cancelled M4A open returned a decoder") }
        catch is CancellationError { }

        // Preserve the actual positive decoder oracle while exposing a precise structural
        // rejection from this independently generated native fixture.
        XCTAssertGreaterThan(try SingleOutputM4AAdmission.inspect(url: url, expectedBytes: bytes,
            onUnsupported: { XCTFail("native synthetic AAC structural rejection: \($0)") }).sampleCount, 0)
        let source = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: url, expectedBytes: bytes)
        let read = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            _ = try source.read(maxFrames: 1)
        }
        do { try await read.value; XCTFail("cancelled M4A read emitted PCM") }
        catch is CancellationError { }
        XCTAssertThrowsError(try source.read())
        try source.seek(to: 0) // explicit recovery of unchanged file
        XCTAssertEqual(try source.read(maxFrames: 64)?.startFrame, 0)
        source.cancel()
        XCTAssertThrowsError(try source.read())
        try source.seek(to: 0)
        XCTAssertEqual(try source.read(maxFrames: 64)?.startFrame, 0)

        // Even if AVAudioConverter has queued/prefetched PCM, file replacement
        // invalidates all further reads (and explicit seek) before any new output.
        let handle = try FileHandle(forWritingTo: url)
        try handle.truncate(atOffset: UInt64(bytes - 1))
        try handle.close()
        XCTAssertThrowsError(try source.read(maxFrames: 64))
        XCTAssertThrowsError(try source.seek(to: 0))
    }

    func testBadFilesAndExplicitCancellationFailClosed() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let good = try localFile(dir, name: "good", rate: 48_000, channels: 2, frames: 4_800)
        let bogus = dir.appendingPathComponent("playlist.wav")
        try Data("#EXTM3U\nhttps://invalid.invalid/track\n".utf8).write(to: bogus)
        let alias = dir.appendingPathComponent("alias.wav")
        try FileManager.default.createSymbolicLink(at: alias, withDestinationURL: good)
        for bad in [bogus, alias, dir, good.deletingPathExtension().appendingPathExtension("m4a"),
                    try XCTUnwrap(URL(string: "https://invalid.invalid/track.wav"))] {
            do { _ = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: bad); XCTFail("Ineligible source accepted") }
            catch { }
        }
        let cancelled = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await SingleOutputLocalDecoder.openAuthorizedDownload(at: good)
        }
        do { _ = try await cancelled.value; XCTFail("Cancelled open accepted") }
        catch is CancellationError { }
    }
}
