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
