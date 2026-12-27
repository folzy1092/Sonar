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

extension EqualizerResponseTests {
    func testHeadroomUsesActualCascadeAndDoesNotStackWithNormalization() throws {
        for rate in rates {
            let hot = Array(repeating: 12.0, count: 12)
            let gain = EqualizerPreamp(hot, enabled: true, normalized: false, rate: rate).gain(at: rate)
            let db = EqualizerCurve.plot(hot, rate: rate).headroom
            XCTAssertEqual(20 * log10(Double(gain)), -db, accuracy: 1e-5)
            XCTAssertEqual(EqualizerPreamp(hot, enabled: true, normalized: true, rate: rate).gain(at: rate), 1)
            XCTAssertEqual(EqualizerPreamp(hot, enabled: false, normalized: false, rate: rate).gain(at: rate), 1)
        }
        XCTAssertNil(EqualizerAudition.Levels(source: 0, filtered: 1, preamp: 1))
        XCTAssertNil(EqualizerAudition.Levels(source: .nan, filtered: 1, preamp: 1))
        let quiet = try XCTUnwrap(EqualizerAudition.Levels(source: 1, filtered: 0.25, preamp: 0.8))
        XCTAssertEqual(quiet.dry, 0.4)
        XCTAssertEqual(quiet.wet, 0.8)
    }

    func testMatchedStereoSwitchAndReturnThroughActualTap() throws {
        let rate = 48000.0, size = 480
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: 2))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(size)))
        let params = AudioTapParams()
        let audition = EqualizerAudition()
        var profile = Equalizer.flat
        profile[5] = 9
        params.update(gains: profile, eqEnabled: true, normalize: false, audition: audition)
        let tap = TapContext(params: params, leveler: false, blend: nil)
        tap.prepare(format: format.streamDescription.pointee, maxFrames: size)
        defer { tap.unprepare() }
        var offset = 0, last: Float = 0, step: Float = 0
        func render(_ blocks: Int, signal: Bool = true) throws -> Double {
            var energy = 0.0
            for _ in 0..<blocks {
                pcm.frameLength = AVAudioFrameCount(size)
                let data = try XCTUnwrap(pcm.floatChannelData)
                for i in 0..<size {
                    let x: Float = signal ? 0.04 * Float(cos(2 * .pi * Double(offset + i) * 1000 / rate)) : 0
                    data[0][i] = x
                    data[1][i] = -0.5 * x
                }
                let range = CMTimeRange(start: CMTime(value: Int64(offset), timescale: 48000),
                                        duration: CMTime(value: Int64(size), timescale: 48000))
                XCTAssertTrue(tap.process(pcm.mutableAudioBufferList, frames: size, range: range))
                energy = 0
                for i in 0..<size {
                    let x = data[0][i]
                    step = max(step, abs(x - last))
                    last = x
                    energy += Double(x) * Double(x)
                    if abs(data[1][i] + 0.5 * x) > 0.00001 { XCTFail("balance"); break }
                }
                offset += size
            }
            return 10 * log10(max(1e-12, energy / Double(size)))
        }
        _ = try render(80, signal: false)
        XCTAssertNil(audition.levels)
        let wet = try render(150)
        let levels = try XCTUnwrap(audition.levels)
        XCTAssertEqual(levels.dry, 1)
        XCTAssertEqual(20 * log10(Double(levels.wet)), -9, accuracy: 0.05)
        step = 0
        for i in 0..<24 {
            audition.select(i.isMultiple(of: 2) ? .dry : .wet)
            _ = try render(1)
        }
        audition.select(.dry)
        let dry = try render(20)
        XCTAssertEqual(wet, dry, accuracy: 0.05)
        XCTAssertLessThan(step, 0.008)
        params.update(gains: profile, eqEnabled: true, normalize: false)
        let restored = try render(20)
        XCTAssertEqual(restored - dry, 9, accuracy: 0.05)
        params.update(gains: profile, eqEnabled: true, normalize: false, compensate: true)
        let compensated = try render(20)
        XCTAssertEqual(restored - compensated, EqualizerCurve.plot(profile, rate: rate).headroom, accuracy: 0.05)
        params.update(gains: profile, eqEnabled: true, normalize: true, compensate: true)
        XCTAssertEqual(try render(20), restored, accuracy: 0.05)
        params.update(gains: Equalizer.flat, eqEnabled: true, normalize: false)
        XCTAssertEqual(try render(20), dry, accuracy: 0.05)
        // Переключаем A и B быстрее, чем успевает завершиться сглаживание.
        var other = profile
        other[5] = -9
        for i in 0..<24 {
            params.update(gains: i.isMultiple(of: 2) ? profile : other, eqEnabled: true, normalize: false)
            _ = try render(1)
        }
        params.update(gains: profile, eqEnabled: true, normalize: false)
        XCTAssertEqual(try render(20), restored, accuracy: 0.05)
        XCTAssertLessThan(step, 0.019)
    }
}
