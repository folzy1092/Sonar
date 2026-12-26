import AVFoundation
import XCTest
@testable import Sonar

/// Real decoded local files and the same transport facade as the private iPhone experiment.
/// Deliberately never call play(): these checks do not emit audio and cannot attest to audibility.
@MainActor
final class OutputRewritePairTests: XCTestCase {
    private func localFile(_ directory: URL, name: String, rate: Double,
                           channels: AVAudioChannelCount, seconds: Double, toneHz: Double? = nil,
                           rightToneHz: Double? = nil) throws -> URL {
        let url = directory.appendingPathComponent(name + ".wav")
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: channels))
        let frames = AVAudioFrameCount(rate * seconds)
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
        buffer.frameLength = frames
        let data = try XCTUnwrap(buffer.floatChannelData)
        for channel in 0..<Int(channels) {
            if let hz = channel == 1 ? (rightToneHz ?? toneHz) : toneHz {
                for i in 0..<Int(frames) {
                    data[channel][i] = Float(0.20 * sin(2 * .pi * hz * Double(i) / rate))
                }
            } else {
                data[channel].update(repeating: 0, count: Int(frames))
            }
        }
        let file = try AVAudioFile(forWriting: url, settings: format.settings)
        try file.write(from: buffer)
        return url
    }

    func testRealMonoStereoFilesAtDifferentRatesSeekAcrossTheSameMixWithoutPlaying() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try localFile(dir, name: "a", rate: 44_100, channels: 1, seconds: 2)
        let b = try localFile(dir, name: "b", rate: 48_000, channels: 2, seconds: 3)
        let transport = SingleOutputPairTransport()
        defer { transport.stop() }
        try await transport.prepare(first: a, second: b, overlap: 0.5)
        XCTAssertFalse(transport.isPlaying)
        XCTAssertEqual(transport.transitionStart, 1.5, accuracy: 0.005)
        XCTAssertEqual(transport.duration, 4.5, accuracy: 0.005)
        for point in [0.2, 1.51, 2.01, 4.49, 1.7, 0.0] {
            try transport.seek(to: point)
            XCTAssertEqual(transport.position, point, accuracy: 0.005)
            XCTAssertFalse(transport.isPlaying, "Seeking a paused pair must never start it")
        }
        try transport.seek(to: 1.7)
        // A superseded Task may enter prepare for the very first time AFTER this pair became current.
        // It must throw before stop(), so it cannot clear our already-prepared legitimate graph.
        let cancelled = Task { @MainActor in
            withUnsafeCurrentTask { $0?.cancel() }
            try await transport.prepare(first: b, second: a, overlap: 0.1)
        }
        do {
            try await cancelled.value
            XCTFail("Cancelled work took over a newer pair")
        } catch is CancellationError { }
        XCTAssertEqual(transport.duration, 4.5, accuracy: 0.005)
        XCTAssertEqual(transport.position, 1.7, accuracy: 0.005)
        XCTAssertThrowsError(try transport.seek(to: .nan))
        transport.stop()
        transport.stop()
        XCTAssertFalse(transport.isPlaying)
        XCTAssertEqual(transport.position, 0)
        XCTAssertEqual(transport.duration, 0)
    }

    func testIneligibleDownloadedFileCannotTurnIntoAPlayingExperiment() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try localFile(dir, name: "a", rate: 44_100, channels: 2, seconds: 2)
        let corrupt = dir.appendingPathComponent("corrupt.wav")
        try Data([0, 1, 2, 3]).write(to: corrupt)
        let t = SingleOutputPairTransport()
        defer { t.stop() }
        do {
            try await t.prepare(first: a, second: corrupt, overlap: 0.5)
            XCTFail("An undecodable second file was accepted")
        } catch { }
        XCTAssertFalse(t.isPlaying)
        XCTAssertEqual(t.duration, 0)
    }

    #if DEBUG
    func testNativeOfflineMixerCarriesDistinctTracksThroughTheHandoff() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try localFile(dir, name: "440", rate: 44_100, channels: 1, seconds: 2, toneHz: 440)
        let b = try localFile(dir, name: "880", rate: 48_000, channels: 2, seconds: 3, toneHz: 880)
        let t = SingleOutputPairTransport()
        defer { t.stop() }
        try await t.prepare(first: a, second: b, overlap: 0.5)
        // 1.25–1.50: A alone; 1.50–2.00: overlap; 2.00–2.25: B alone.
        // 50 ms windows contain whole cycles of both tones. Phase-independent DFT, not peak alone.
        let samples = try t.renderCheckWindow(at: 1.25, frames: 48_000)
        XCTAssertEqual(samples.count, 48_000)
        guard samples.count == 48_000 else { return }
        let project: (Double, Double) -> Double = { start, freq in
            let offset = Int(start * 48_000), count = 2_400
            var re = 0.0, im = 0.0
            for i in 0..<count {
                let angle = 2 * Double.pi * freq * Double(i) / 48_000
                re += Double(samples[offset+i]) * cos(angle)
                im += Double(samples[offset+i]) * sin(angle)
            }
            return 2 * hypot(re, im) / Double(count)
        }
        XCTAssertGreaterThan(project(0.10, 440), 0.045)
        XCTAssertLessThan(project(0.10, 880), 0.012)
        XCTAssertGreaterThan(project(0.47, 440), 0.035)
        XCTAssertGreaterThan(project(0.47, 880), 0.035)
        XCTAssertGreaterThan(project(0.85, 880), 0.045)
        XCTAssertLessThan(project(0.85, 440), 0.012)
        // A nonzero peak in one sample must not mask a section with a prolonged silent mix.
        var minRMS = Double.infinity
        for offset in stride(from: 2_400, through: samples.count - 960, by: 960) {
            let meanSquare = samples[offset..<(offset+960)].reduce(0.0) { $0 + Double($1) * Double($1) } / 960
            minRMS = min(minRMS, sqrt(meanSquare))
        }
        XCTAssertGreaterThan(minRMS, 0.02)
        XCTAssertFalse(t.isPlaying)
    }
    func testNativeOfflineMixerPreservesDistinctLeftRightSignalsThroughHandoff() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try localFile(dir, name: "stereo-a", rate: 44_100, channels: 2, seconds: 2,
                              toneHz: 400, rightToneHz: 600)
        let b = try localFile(dir, name: "stereo-b", rate: 48_000, channels: 2, seconds: 3,
                              toneHz: 800, rightToneHz: 1000)
        let t = SingleOutputPairTransport()
        defer { t.stop() }
        try await t.prepare(first: a, second: b, overlap: 0.5)
        let channels = try t.renderCheckStereoWindow(at: 1.25, frames: 48_000)
        XCTAssertEqual(channels.left.count, 48_000)
        XCTAssertEqual(channels.right.count, 48_000)
        guard channels.left.count == 48_000, channels.right.count == 48_000 else { return }
        func project(_ samples: [Float], _ start: Double, _ freq: Double) -> Double {
            let offset = Int(start * 48_000), count = 2_400
            var re = 0.0, im = 0.0
            for i in 0..<count {
                let angle = 2 * Double.pi * freq * Double(i) / 48_000
                re += Double(samples[offset+i]) * cos(angle)
                im += Double(samples[offset+i]) * sin(angle)
            }
            return 2 * hypot(re, im) / Double(count)
        }
        // A alone, overlap, B alone. Strong signals in their own channels and low crosstalk.
        for (start, leftHz, rightHz) in [(0.10, 400.0, 600.0), (0.47, 400.0, 600.0),
                                           (0.47, 800.0, 1000.0), (0.85, 800.0, 1000.0)] {
            XCTAssertGreaterThan(project(channels.left, start, leftHz), 0.025)
            XCTAssertGreaterThan(project(channels.right, start, rightHz), 0.025)
            XCTAssertLessThan(project(channels.left, start, rightHz), 0.012)
            XCTAssertLessThan(project(channels.right, start, leftHz), 0.012)
        }
        XCTAssertFalse(t.isPlaying)
    }
    #endif
}
