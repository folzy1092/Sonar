import AVFoundation
import XCTest
@testable import Sonar

final class EqualizerResponseTests: XCTestCase {
    private let gains: [Double] = [3, 5, 7, 3, -4, 8, 4, 2, -2, 9, 2, 3]
    private let rates: [Double] = [32_000, 44_100, 48_000, 96_000]

    func testPreparedRateChangesWithoutKeepingPreviousRoute() throws {
        let dsp = BlendDeckDSP()
        let tap = TapContext(params: AudioTapParams(), leveler: false, blend: dsp)
        for rate in rates {
            let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: 2))
            XCTAssertNil(dsp.equalizerRate)
            tap.prepare(format: format.streamDescription.pointee, maxFrames: 512)
            XCTAssertEqual(dsp.equalizerRate, rate)
            let graph = EqualizerCurve.plot(gains, rate: try XCTUnwrap(dsp.equalizerRate))
            XCTAssertEqual(graph.points.count, 256)
            XCTAssertTrue(graph.points.allSatisfy { $0.hz < rate / 2 && $0.db.isFinite })
            XCTAssertEqual(graph.bands.indices.filter { graph.bands[$0] == nil }, rate == 32_000 ? [10, 11] : [])
            tap.unprepare()
            XCTAssertNil(dsp.equalizerRate)
        }
    }

    func testPeakIsNotClippedToOneBandAndUnusableBandsApplyNoGain() {
        let high = EqualizerCurve.plot(Array(repeating: 12, count: 12), rate: 48_000)
        XCTAssertGreaterThan(high.peak, 12)
        XCTAssertGreaterThanOrEqual(high.scale, high.peak)
        XCTAssertEqual(high.headroom, high.peak)
        let low = EqualizerCurve.plot(Array(repeating: -12, count: 12), rate: 48_000)
        XCTAssertEqual(low.headroom, 0)
        var onlyUnsupported = Equalizer.flat
        onlyUnsupported[10] = 12
        onlyUnsupported[11] = 12
        XCTAssertEqual(EqualizerCurve.plot(onlyUnsupported, rate: 32_000).headroom, 0)
        XCTAssertEqual(EqualizerCurve.plot(gains, rate: .nan).rate, 48_000)
        XCTAssertTrue(EqualizerCurve.plot(Equalizer.flat, rate: 44_100).points.allSatisfy { $0.db == 0 })
    }

    // Те же входы, что в windows/tests/studio/eq_response.py. Измеряем выход настоящего TapContext
    // после EQ, без нормализации, смены высоты, коррекции наушников и реверберации.
    func testResponseAgainstTap() throws {
        for rate in rates {
            let graph = EqualizerCurve.plot(gains, rate: rate)
            var checks = [[String: Double]]()
            for index in [0, 51, 105, 155, 202, 249] {
                let point = graph.points[index]
                let measured = try response(at: point.hz, rate: rate)
                let delta = abs(measured - point.db)
                checks.append(["rate": rate, "freq": point.hz, "expected": point.db, "measured": measured,
                               "delta": delta, "peak": graph.peak])
                XCTAssertLessThan(delta, 0.2, "rate=\(rate) frequency=\(point.hz)")
            }
            let encoder = JSONEncoder()
            encoder.outputFormatting = .sortedKeys
            print("SONAR_Y02", String(decoding: try encoder.encode(checks), as: UTF8.self))
        }
    }

    private func response(at hz: Double, rate: Double) throws -> Double {
        let total = Int((rate * 0.55).rounded())
        let window = Int(((0.3 * hz).rounded() * rate / hz).rounded())
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: 2))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 512))
        let params = AudioTapParams()
        params.update(gains: gains, eqEnabled: true, normalize: false)
        let tap = TapContext(params: params, leveler: false, blend: BlendDeckDSP())
        tap.prepare(format: format.streamDescription.pointee, maxFrames: 512)
        defer { tap.unprepare() }
        var energy = 0.0
        for start in stride(from: 0, to: total, by: 512) {
            let n = min(total - start, 512)
            pcm.frameLength = AVAudioFrameCount(n)
            let planes = try XCTUnwrap(pcm.floatChannelData)
            for frame in 0..<n {
                planes[0][frame] = 0.04 * Float(sin(2 * .pi * Double(start + frame) * hz / rate))
                planes[1][frame] = 0
            }
            let range = CMTimeRange(start: CMTime(value: Int64(start), timescale: Int32(rate)),
                                    duration: CMTime(value: Int64(n), timescale: Int32(rate)))
            XCTAssertTrue(tap.process(pcm.mutableAudioBufferList, frames: n, range: range))
            for frame in 0..<n where start + frame >= total - window {
                let sample = Double(planes[0][frame])
                energy += sample * sample
                guard planes[1][frame] == 0 else { throw NSError(domain: "Unexpected channel", code: 1) }
            }
        }
        return 20 * log10(sqrt(energy / Double(window)) * sqrt(2) / 0.04)
    }
}
