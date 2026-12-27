import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class StereoCheckTests: XCTestCase {
    func testNoImplicitStartWhenBusyOrMuted() async {
        let check = StereoCheckPlayer()
        XCTAssertFalse(check.running)
        XCTAssertNil(check.channel)
        let access = StereoCheck.Access.evaluate
        XCTAssertEqual(access(true, false, 1, 1), .busy)
        XCTAssertEqual(access(false, true, 1, 1), .muted)
        XCTAssertEqual(access(false, false, 0, 1), .muted)
        XCTAssertEqual(access(false, false, 1, 0), .muted)
        XCTAssertEqual(access(false, false, .nan, 1), .muted)
        XCTAssertEqual(access(false, false, 0.3, 0.5), .ready(0.3))
        XCTAssertEqual(access(false, false, 2, 1), .ready(1))
        for state in [StereoCheck.Access.busy, .muted] {
            check.start(rate: 48_000) { state }
            XCTAssertFalse(check.running)
        }
        // После подготовки потока пользователь уже нажал «Играть».
        var calls = 0
        check.start(rate: 48_000) {
            calls += 1
            return calls == 1 ? .ready(0.1) : .busy
        }
        XCTAssertEqual(calls, 2)
        XCTAssertFalse(check.running)
    }

    func testChannelLabelsAndAttenuation() async throws {
        XCTAssertNil(StereoCheck.channel(at: 0))
        XCTAssertEqual(StereoCheck.channel(at: 0.25), .left)
        XCTAssertNil(StereoCheck.channel(at: 0.5))
        XCTAssertEqual(StereoCheck.channel(at: 1.25), .right)
        XCTAssertNil(StereoCheck.channel(at: 1.5))
        XCTAssertNil(StereoCheck.channel(at: 2))
        XCTAssertThrowsError(try StereoCheck.signal(rate: 48_000, gain: 2))
        XCTAssertThrowsError(try StereoCheck.signal(rate: 0, gain: 1))
        for rate in [44_100, 48_000] {
            let quiet = try StereoCheck.signal(rate: rate, gain: 0.25)
            let full = try StereoCheck.signal(rate: rate, gain: 1)
            let a = try XCTUnwrap(quiet.floatChannelData), b = try XCTUnwrap(full.floatChannelData)
            XCTAssertEqual(quiet.frameLength, UInt32(rate * 2))
            for channel in 0..<2 {
                let offset = channel * rate + rate / 4
                for i in 0..<(rate * 2) {
                    guard a[channel][i] == b[channel][i] * 0.25 else { return XCTFail("level \(i)") }
                    if !(offset..<(offset + rate / 4)).contains(i), a[channel][i] != 0 { return XCTFail("isolation \(i)") }
                }
            }
        }
    }

    private func capture(rate: Int) throws -> [[Float]] {
        let graph = try StereoCheck.Graph(rate: rate, gain: 1)
        let engine = graph.engine
        try engine.enableManualRenderingMode(.offline, format: graph.buffer.format, maximumFrameCount: 1024)
        guard engine.isInManualRenderingMode else { throw StereoCheck.Failure.format }
        defer { graph.stop() }
        try graph.start()
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: engine.manualRenderingFormat, frameCapacity: 1024))
        var out = [[Float](), [Float]()]
        // Последние 1024 отсчёта после конца буфера тоже проверяем.
        while out[0].count < 2 * rate + 1024 {
            let frames = min(2 * rate + 1024 - out[0].count, 1024)
            guard try engine.renderOffline(AVAudioFrameCount(frames), to: pcm) == .success,
                  pcm.frameLength == frames else { throw StereoCheck.Failure.format }
            let data = try XCTUnwrap(pcm.floatChannelData)
            for c in 0..<2 { out[c].append(contentsOf: UnsafeBufferPointer(start: data[c], count: frames)) }
        }
        for c in 0..<2 {
            XCTAssertTrue(out[c].suffix(1024).allSatisfy { $0 == 0 })
            out[c].removeLast(1024)
        }
        return out
    }

    private func frequency(_ samples: [Float], rate: Int) throws -> Double {
        var times: [Double] = []
        for i in 1..<samples.count where samples[i - 1] < 0 && samples[i] >= 0 {
            let a = Double(samples[i - 1]), b = Double(samples[i])
            times.append(Double(i - 1) - a / (b - a))
        }
        XCTAssertGreaterThan(times.count, 100)
        return Double(rate * (times.count - 1)) / (try XCTUnwrap(times.last) - XCTUnwrap(times.first))
    }

    func testStereoEngineOffline() async throws {
        for rate in [44_100, 48_000] {
            let out = try capture(rate: rate)
            let reference = try StereoCheck.signal(rate: rate, gain: 1)
            let data = try XCTUnwrap(reference.floatChannelData)
            var error = 0.0, leakage = 0.0, delta = 0.0, peak = 0.0
            var delays = [Int](), freq = [Double](), rms = [Double]()
            for c in 0..<2 {
                let channel = out[c]
                let start = rate * c + rate / 4
                var expected = 0, actual = 0, energy = 0.0
                for i in channel.indices {
                    let x = Double(channel[i])
                    guard x.isFinite else { return XCTFail("non-finite") }
                    if abs(x) > abs(Double(channel[actual])) { actual = i }
                    if abs(data[c][i]) > abs(data[c][expected]) { expected = i }
                    if !(start..<(start + rate / 4)).contains(i) { leakage = max(leakage, abs(x)) }
                    error = max(error, abs(x - Double(data[c][i])))
                    peak = max(peak, abs(x))
                    energy += x * x
                }
                rms.append(sqrt(energy / Double(channel.count)))
                delays.append(actual - expected)
                freq.append(try frequency(channel, rate: rate))
            }
            for i in 0..<rate { delta = max(delta, abs(Double(out[0][i]) - Double(out[1][rate + i]))) }
            let frequencyError = freq.map { abs($0 - 440) }.max() ?? .infinity
            let metrics: [String: Double] = ["sampleRate": Double(rate), "frames": Double(out[0].count),
                "peak": peak, "leftHz": freq[0], "rightHz": freq[1], "frequencyErrorHz": frequencyError,
                "leftDelayFrames": Double(delays[0]), "rightDelayFrames": Double(delays[1]),
                "channelDelta": delta, "leakagePeak": leakage, "maxAbsError": error, "leftRms": rms[0], "rightRms": rms[1]]
            let encoder = JSONEncoder()
            encoder.outputFormatting = .sortedKeys
            print("SONAR_Y08", String(decoding: try encoder.encode(metrics), as: UTF8.self))
            XCTAssertEqual(delays, [0, 0])
            XCTAssertLessThanOrEqual(frequencyError, 0.01)
            XCTAssertLessThanOrEqual(error, 1e-6)
            XCTAssertLessThanOrEqual(delta, 1e-6)
            XCTAssertLessThanOrEqual(leakage, 1e-7)
            // 0,035 — верхняя граница огибающей. Максимум синуса не совпадает
            // с центром огибающей, а ближайшие отсчёты при этих частотах разные.
            XCTAssertLessThanOrEqual(peak, 0.035)
            XCTAssertEqual(peak, rate == 44_100 ? 0.0349846445 : 0.0349939354, accuracy: 1e-7)
            XCTAssertEqual(rms[0], 0.035 * sqrt(3.0 / 128), accuracy: 1e-6)
            XCTAssertEqual(rms[1], rms[0], accuracy: 1e-6)
        }
    }
}
