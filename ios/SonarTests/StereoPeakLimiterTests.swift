import AVFoundation
import XCTest
@testable import Sonar

final class StereoPeakLimiterTests: XCTestCase {
    func testHotAsymmetricFrameRetainsStereoWidth() {
        for (l, r) in [(Float(1.8), Float(1.675)), (1.2, 0.95), (1.8, -1.675), (-1.8, -1.675), (0.4, -0.5)] {
            let (a, b) = StereoPeakLimiter.frame(l, r)
            let oldPeak = max(abs(StereoPeakLimiter.soft(l)), abs(StereoPeakLimiter.soft(r)))
            XCTAssertEqual(max(abs(a), abs(b)), oldPeak, accuracy: 1e-6)
            XCTAssertEqual(b / a, r / l, accuracy: 1e-6)
        }
    }

    func testOneSidedAntiPhaseAndNonFiniteFallback() {
        let (_, right) = StereoPeakLimiter.frame(0, -1.5)
        XCTAssertEqual(right, StereoPeakLimiter.soft(-1.5))
        XCTAssertEqual(StereoPeakLimiter.frame(0, -1.5).0, 0)
        let (l, r) = StereoPeakLimiter.frame(1.7, -1.7)
        XCTAssertEqual(l, -r)
        let (quiet, invalid) = StereoPeakLimiter.frame(0.13, .nan)
        XCTAssertEqual(quiet, 0.13)
        XCTAssertTrue(invalid.isNaN)
        let (inf, finite) = StereoPeakLimiter.frame(.infinity, -1.2)
        XCTAssertEqual(inf, 1)
        XCTAssertEqual(finite, StereoPeakLimiter.soft(-1.2))
    }

    func testKneeAndDominantChannelAreContinuousAndBothChannelsBounded() {
        for i in 1...1000 {
            let p = Float(i) / 500
            let (a,b) = StereoPeakLimiter.frame(p, -p + 0.00001)
            let (c,d) = StereoPeakLimiter.frame(p, -p - 0.00001)
            XCTAssertLessThanOrEqual(max(abs(a), abs(b), abs(c), abs(d)), 1)
            XCTAssertEqual(a, c, accuracy: 0.00003)
            XCTAssertEqual(b, d, accuracy: 0.00003)
            if p < 0.9 { XCTAssertEqual(a, p); XCTAssertEqual(b, -p + 0.00001) }
        }
    }

    func testIndependentChannelsThroughDeckEQAndLinkedLimiter() throws {
        // Одна и та же пара в двух раскладках. Тихие прогоны каждого канала отдельно
        // дают эталон до лимитера с той же автоматизацией и теми же фильтрами.
        let n = 1024
        let left = (0..<n).map { Float(($0 * 71 % 127) - 63) / 64 }
        let right = (0..<n).map { Float(($0 * 29 % 101) - 50) / 64 }
        for interleaved in [false, true] {
            let format = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48_000,
                                                    channels: 2, interleaved: interleaved))
            func process(_ lg: Float, _ rg: Float) throws -> [(Float, Float)] {
                let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(n)))
                pcm.frameLength = AVAudioFrameCount(n)
                let list = pcm.mutableAudioBufferList
                let buffers = UnsafeMutableAudioBufferListPointer(list)
                let l = try XCTUnwrap(buffers[0].mData).assumingMemoryBound(to: Float.self)
                let r = interleaved ? l.advanced(by: 1) :
                    try XCTUnwrap(buffers[1].mData).assumingMemoryBound(to: Float.self)
                let step = interleaved ? 2 : 1
                for i in 0..<n { l[i * step] = left[i] * lg; r[i * step] = right[i] * rg }
                let params = AudioTapParams(), deck = BlendDeckDSP()
                var gains = Equalizer.flat
                gains[gains.count - 1] = 6
                params.update(gains: gains, eqEnabled: true, normalize: false)
                let tap = TapContext(params: params, leveler: false, blend: deck)
                tap.prepare(format: format.streamDescription.pointee, maxFrames: n)
                deck.ramp(.gain(0.85, seconds: 0.008))
                let range = CMTimeRange(start: .zero, duration: CMTime(value: Int64(n), timescale: 48_000))
                XCTAssertTrue(tap.process(list, frames: n, range: range))
                return withExtendedLifetime(pcm) { (0..<n).map { (l[$0 * step], r[$0 * step]) } }
            }
            let a = try process(0.125, 0), b = try process(0, 0.125), pair = try process(1, 1)
            XCTAssertTrue(a.allSatisfy { $0.1 == 0 } && b.allSatisfy { $0.0 == 0 })
            var hot = 0
            for i in 0..<n {
                let x = a[i].0 * 8, y = b[i].1 * 8
                let peak = max(abs(x), abs(y))
                if peak > 0.9 { hot += 1 }
                let gain: Float = peak > 0.9 ? StereoPeakLimiter.soft(peak) / peak : 1
                XCTAssertEqual(pair[i].0, x * gain, accuracy: 0.00001)
                XCTAssertEqual(pair[i].1, y * gain, accuracy: 0.00001)
            }
            XCTAssertGreaterThan(hot, 0)
            XCTAssertLessThan(hot, n)
        }
    }

    func testStereoMatrixAcrossEffectsAndLayouts() throws {
        // Пространство намеренно даёт перекрёстный сигнал. Проверяем ширину и обе раскладки.
        let n = 2048
        for mask in 0..<8 {
            for space in 0...16 {
                let eq = mask & 1 != 0, normalize = mask & 2 != 0, mixing = mask & 4 != 0
                func render(_ packed: Bool, _ right: Bool) throws -> [Float] {
                    let fmt = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48000,
                                                         channels: 2, interleaved: packed))
                    let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(n)))
                    pcm.frameLength = AVAudioFrameCount(n)
                    let buffers = UnsafeMutableAudioBufferListPointer(pcm.mutableAudioBufferList)
                    let l = try XCTUnwrap(buffers[0].mData).assumingMemoryBound(to: Float.self)
                    let r = packed ? l + 1 : try XCTUnwrap(buffers[1].mData).assumingMemoryBound(to: Float.self)
                    let stride = packed ? 2 : 1
                    let params = AudioTapParams(), deck = mixing ? BlendDeckDSP() : nil
                    var gains = Equalizer.flat
                    gains[3] = 5
                    params.update(gains: gains, eqEnabled: eq, normalize: normalize)
                    params.updateEffects(pitchRatio: 1, reverb: 0, space: space)
                    let tap = TapContext(params: params, leveler: true, blend: deck)
                    tap.prepare(format: fmt.streamDescription.pointee, maxFrames: n)
                    deck?.ramp(.gain(0.72, seconds: 0.08))
                    var result: [Float] = []
                    for block in 0..<3 {
                        for i in 0..<n {
                            let v = Float(i * 43 % 113 - 56) / 128
                            l[i * stride] = right ? 0 : v
                            r[i * stride] = right ? v : 0
                        }
                        let range = CMTimeRange(start: CMTime(value: Int64(block * n), timescale: 48000),
                                                duration: CMTime(value: Int64(n), timescale: 48000))
                        XCTAssertTrue(tap.process(pcm.mutableAudioBufferList, frames: n, range: range))
                        if block == 2 {
                            for i in 0..<n {
                                result.append(l[i * stride])
                                result.append(r[i * stride])
                            }
                        }
                    }
                    return withExtendedLifetime(pcm) { result }
                }
                let left = try render(false, false), right = try render(false, true)
                for (signal, isRight) in [(left, false), (right, true)] {
                    XCTAssertTrue(signal == (try render(true, isRight)))
                    XCTAssertTrue(signal.allSatisfy { $0.isFinite && abs($0) <= 1 })
                    XCTAssertTrue((0..<n).contains { abs(signal[2*$0] - signal[2*$0+1]) > 0.01 })
                    if space == 0 {
                        XCTAssertTrue((0..<n).allSatisfy { signal[2*$0 + (isRight ? 0 : 1)] == 0 })
                    }
                }
                XCTAssertTrue(left != right)
            }
        }
    }

    func testActualEQHotAsymmetricStereoBothNativeBufferLayouts() throws {
        // Constant numeric samples, not music or a hardware output test.
        // The 32 Hz shelf boosts both channels to well above the knee; their unequal
        // linear EQ outputs must remain unequal after limiting as they did at input.
        let frames: AVAudioFrameCount = 8192
        for interleaved in [false, true] {
            let format = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48_000,
                                                    channels: 2, interleaved: interleaved))
            let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
            pcm.frameLength = frames
            let list = pcm.mutableAudioBufferList
            let buffers = UnsafeMutableAudioBufferListPointer(list)
            let l = try XCTUnwrap(buffers[0].mData).assumingMemoryBound(to: Float.self)
            let r: UnsafeMutablePointer<Float>
            if interleaved { r = l.advanced(by: 1) }
            else { r = try XCTUnwrap(buffers[1].mData).assumingMemoryBound(to: Float.self) }
            let stride = interleaved ? 2 : 1
            for i in 0..<Int(frames) { l[i * stride] = 0.85; r[i * stride] = 0.75 }
            let params = AudioTapParams()
            var gains = Equalizer.flat; gains[0] = 6
            params.update(gains: gains, eqEnabled: true, normalize: false)
            let tap = TapContext(params: params, leveler: false, blend: nil)
            tap.prepare(format: format.streamDescription.pointee, maxFrames: Int(frames))
            let range = CMTimeRange(start: .zero, duration: CMTime(value: Int64(frames), timescale: 48_000))
            XCTAssertTrue(tap.process(list, frames: Int(frames), range: range))
            let last = (Int(frames) - 1) * stride
            XCTAssertGreaterThan(l[last], 0.9)
            XCTAssertLessThanOrEqual(l[last], 1)
            XCTAssertLessThan(r[last], l[last] - 0.08)
            XCTAssertEqual(r[last] / l[last], 0.75 / 0.85, accuracy: 0.008)
        }
    }
}
