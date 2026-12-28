import AVFoundation
import Foundation
import XCTest
@testable import Sonar

// Дек сведения на iPhone (docs/BLEND.md §13): автоматизация по времени файла, рампы поверх кривых, цепочка в тапе.

final class BlendDeckDSPTests: XCTestCase {
    private let eps = 1e-6

    private func key(_ bar: Double, _ v: Double) -> BlendCurveKey {
        BlendCurveKey(bar: bar, v: v, shape: .lin)
    }

    private func curves(b: BlendDeckCurves) -> BlendCurves {
        BlendCurves(a: [:], b: b, promoteBar: 4, endBar: 4, echoDelaySec: 0.01, rest: BlendDeckAutomation.rest)
    }

    /// B: такт 0 — 0 мс файла, такт — секунда.
    private func program(_ b: BlendDeckCurves) -> BlendDeckProgram {
        BlendDeckProgram(curves: curves(b: b), side: .b, gainMul: 1, map: BlendBarMap(bar0: 0, ms0: 0, msPerBar: 1000))
    }

    func testRouteFormatAndInvalidReasonAreScopedToCurrentTapPreparation() {
        let dsp = BlendDeckDSP()
        dsp.noteFormat(rate: 44_100, channels: 2, maxFrames: 4096, id: 1, flags: 33, bits: 32, stride: 4)
        let sample = BlendPCMFlightTiming(entered: 10, sourceReady: 11, requested: 8, flags: 0)
        dsp.recordFlight(sample, ended: 12, frames: 0, rate: 44_100, mask: 1, error: -33)
        dsp.recordFlight(sample, ended: 13, frames: 0, rate: 44_100, mask: 4)
        XCTAssertEqual(dsp.routeFormat.badMask, 5)
        XCTAssertEqual(dsp.routeFormat.badCode, -33)
        dsp.noteFormat(rate: 48_000, channels: 1, maxFrames: 2048, id: 1, flags: 1, bits: 32, stride: 4)
        XCTAssertEqual(dsp.routeFormat.rate, 48_000)
        XCTAssertEqual(dsp.routeFormat.channels, 1)
        XCTAssertEqual(dsp.routeFormat.badMask, 0)
        XCTAssertEqual(dsp.routeFormat.badCode, 0)
    }

    func testReturnEdgeCannotCrossGraphOrManualCancellation() {
        let d = BlendDeckDSP()
        d.prepare(sampleRate: 48000, channels: 2, maxFrames: 512)
        func block() -> Double {
            _ = d.begin(startMs: nil, durationMs: 10, frames: 480)
            return d.takeReturnEdge()
        }
        d.returnEdge(0.08)
        XCTAssertEqual(block(), 0.08)
        XCTAssertEqual(block(), 0)
        d.returnEdge(-0.07)
        d.unprepare()
        d.prepare(sampleRate: 44100, channels: 2, maxFrames: 512)
        XCTAssertEqual(block(), 0)
        d.returnEdge(0.05)
        d.returnEdge(0)
        XCTAssertEqual(block(), 0)
    }

    func testReturnOnStereoTonesComparedWithLinearInterpolation() {
        let n = 2048
        for delta in [0.083, -0.1] {
            let tones = [440.0, 8_000.0]
            func sample(_ x: Double, _ c: Int) -> Double {
                0.8 * sin(x * (2 * Double.pi * tones[c] / 48_000) + 0.17)
            }
            let input = (0..<(2*n)).map { Float(sample(Double($0 / 2), $0 % 2)) }
            var output = input
            for c in 0...1 {
                output.withUnsafeMutableBufferPointer { p in
                    BlendDeckDSP.smooth(p.baseAddress! + c, stride: 2, frames: n, delta: delta)
                }
                var sum = 0.0, linear = 0.0
                for i in 1..<(n-1) {
                    let x = Double(i) * (1 + delta * pow(1 - Double(i)/Double(n-1), 6))
                    let j = Int(x), t = x - Double(j)
                    let expected = sample(x, c)
                    let previous = sample(Double(j), c) * (1 - t) + sample(Double(j+1), c) * t
                    let observed = Double(output[2*i+c])
                    XCTAssertTrue(observed.isFinite && abs(observed) <= 1)
                    sum += (observed - expected) * (observed - expected)
                    linear += (previous - expected) * (previous - expected)
                }
                XCTAssertEqual(input[c], output[c])
                XCTAssertEqual(input[2*(n-1)+c], output[2*(n-1)+c])
                XCTAssertLessThan(sqrt(sum / Double(n)), sqrt(linear / Double(n)) * 0.25)
            }
        }
        var full = (0..<n).map { Float(($0 / 3).isMultiple(of: 2) ? -1 : 1) }
        BlendDeckDSP.smooth(&full, stride: 1, frames: n, delta: -0.12)
        XCTAssertTrue(full.allSatisfy { abs($0) <= 1 })
    }

    func testOneWriteRateEdgeAgainstStepAndLinearRamp() {
        for delta in [0.083, -0.038, 0.077, -0.1] {
            let n = 2048
            // Индекс исходного кадра даёт мгновенную скорость через первую разность.
            var xy = (0..<n).flatMap { [Float($0), -Float($0)] }
            xy.withUnsafeMutableBufferPointer { samples in
                for c in 0...1 {
                    BlendDeckDSP.smooth(samples.baseAddress! + c, stride: 2, frames: n, delta: delta)
                }
            }
            let v = (1..<n).map { Double(xy[2*$0] - xy[2*$0-2]) }
            XCTAssertEqual(v[0], 1 + delta, accuracy: 0.001)
            XCTAssertEqual(v.last!, 1, accuracy: 0.001)
            XCTAssertTrue(zip(v, v.dropFirst()).allSatisfy { abs($0 - $1) < 0.002 })
            XCTAssertTrue(v.allSatisfy { $0 > 0 && abs($0 - 1) <= abs(delta) + 0.001 })
            XCTAssertEqual(xy[2*n-2], Float(n-1))
            XCTAssertTrue((0..<n).allSatisfy { xy[2*$0] == -xy[2*$0+1] })
            let linearDrift = delta * Double(n-1) / 2
            XCTAssertGreaterThan(abs(linearDrift), 30)
        }
    }

    func testPCMLayoutRequiresAllFramesAndChannelsButNotNonzeroSamples() {
        var planar = BlendPCMLayout(frames: 8, channels: 2)
        XCTAssertFalse(planar.complete)
        XCTAssertTrue(planar.add(channels: 1, bytes: 32, hasData: true))
        XCTAssertFalse(planar.complete)
        XCTAssertFalse(planar.add(channels: 1, bytes: 32, hasData: false))
        XCTAssertFalse(planar.add(channels: 1, bytes: 31, hasData: true))
        XCTAssertFalse(planar.add(channels: 0, bytes: 32, hasData: true))
        XCTAssertTrue(planar.add(channels: 1, bytes: 32, hasData: true))
        XCTAssertTrue(planar.complete)
        XCTAssertFalse(planar.add(channels: 1, bytes: 32, hasData: true))
        var interleaved = BlendPCMLayout(frames: 8, channels: 2)
        XCTAssertFalse(interleaved.add(channels: 2, bytes: 32, hasData: true))
        XCTAssertTrue(interleaved.add(channels: 2, bytes: 64, hasData: true))
        XCTAssertTrue(interleaved.complete)
    }

    /// Drive the same non-HLS callback used by AVPlayer. No device/audio output is opened.
    func testTapRejectsEmptyOrTruncatedBuffersAndStillConfirmsRealSilence() throws {
        let dsp = BlendDeckDSP()
        let params = AudioTapParams()
        params.update(gains: Equalizer.flat, eqEnabled: false, normalize: true)
        let tap = TapContext(params: params, leveler: true, blend: dsp)
        let format = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 44100,
                                                 channels: 2, interleaved: true))
        tap.prepare(format: format.streamDescription.pointee, maxFrames: 8)
        let range = CMTimeRange(start: .zero, duration: CMTime(value: 8, timescale: 44100))
        var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 2, mDataByteSize: 64, mData: nil))
        tap.process(&list, frames: 8, range: range)
        XCTAssertEqual(dsp.latestPCMBlock, 0)
        var samples = [Float](repeating: 0, count: 16)
        samples.withUnsafeMutableBufferPointer { data in
            list.mBuffers.mData = UnsafeMutableRawPointer(data.baseAddress!)
            list.mBuffers.mDataByteSize = 32
            tap.process(&list, frames: 8, range: range)
            XCTAssertEqual(dsp.latestPCMBlock, 0)
            list.mBuffers.mDataByteSize = 64
            tap.process(&list, frames: 8, range: range)
            XCTAssertNotEqual(dsp.latestPCMBlock, 0)
            XCTAssertEqual(dsp.pcmObservation.badBlocks, 2)
            XCTAssertEqual(dsp.pcmObservation.validBlocks, 1)
            XCTAssertEqual(PlaybackOutputWatch.db(dsp.pcmObservation.inputPeak), -120)
            XCTAssertEqual(PlaybackOutputWatch.db(dsp.pcmObservation.outputPeak), -120)
            XCTAssertEqual(dsp.pcmObservation.inputSignal, false)
            XCTAssertEqual(dsp.pcmObservation.outputSignal, false)
            let lastGood = dsp.latestPCMBlock
            list.mBuffers.mDataByteSize = 32
            tap.process(&list, frames: 8, range: range)
            XCTAssertEqual(dsp.latestPCMBlock, 0, "a newer invalid callback cannot confirm this deck")
            XCTAssertEqual(dsp.pcmObservation.block, lastGood, "raw evidence must remain available to diagnostics")
            list.mBuffers.mDataByteSize = 64
            data[1] = 0.3
            tap.process(&list, frames: 8, range: range)
            XCTAssertGreaterThan(dsp.latestPCMBlock, lastGood)
            XCTAssertEqual(dsp.pcmObservation.validBlocks, 2)
            XCTAssertEqual(PlaybackOutputWatch.db(dsp.pcmObservation.inputPeak), -10)
            XCTAssertNotNil(dsp.pcmObservation.outputPeak)
            XCTAssertEqual(dsp.pcmObservation.inputSignal, true)
            XCTAssertEqual(dsp.pcmObservation.outputSignal, true)
        }
        let preReset = dsp.latestPCMBlock
        tap.unprepare()
        dsp.noteBlock(frames: 8, at: preReset) // in-flight callback captured on the old graph
        XCTAssertEqual(dsp.latestPCMBlock, 0)
        XCTAssertEqual(dsp.pcmObservation.trace(now: 0), "PCM(нет)")
    }

    func testPCMTraceDistinguishesUnmeasuredAndSignal() {
        let observation = BlendPCMObservation(block: 1, inputSignal: true, outputSignal: false)
        let blockSec = BlendClock.seconds(ticks: observation.block)
        let oneSecondLater = blockSec + 1
        XCTAssertEqual(observation.trace(now: oneSecondLater), "PCM(age_ms=1000,in=1,out=0)")
        // Recreate the representation error seen with the iOS Mach clock, regardless of the host timebase.
        XCTAssertEqual(observation.trace(now: oneSecondLater.nextDown), "PCM(age_ms=1000,in=1,out=0)")
        XCTAssertEqual(observation.trace(now: blockSec + 0.9994), "PCM(age_ms=999,in=1,out=0)")
        XCTAssertEqual(BlendPCMObservation(block: 1).trace(now: 0), "PCM(age_ms=0,in=?,out=?)")
        XCTAssertFalse(BlendPCMObservation.signal(.infinity))
        XCTAssertFalse(BlendPCMObservation.signal(.nan))
        XCTAssertTrue(BlendPCMObservation.signal(-0.2))
    }

    // MARK: автоматизация

    func testBarMapFollowsPlanTempo() {
        let map = BlendBarMap(bar0: 4, ms0: 10_000, msPerBar: 2000)
        XCTAssertEqual(map.bar(atMs: 14_000), 6, accuracy: eps)
        XCTAssertEqual(map.bar(atMs: 9000), 3.5, accuracy: eps)
    }

    func testIdleWithoutProgram() {
        var auto = BlendDeckAutomation()
        XCTAssertTrue(auto.isIdle)
        XCTAssertEqual(auto.step(ms: 1000, dt: 0.1), BlendDeckAutomation.rest)
        XCTAssertTrue(auto.isIdle)
    }

    func testProgramReadsCurveByFileTime() {
        var auto = BlendDeckAutomation()
        auto.start(program([.gain: [key(0, 0), key(4, 1)]]))
        XCTAssertFalse(auto.isIdle)
        XCTAssertEqual(auto.step(ms: 2000, dt: 0.1).gain, 0.5, accuracy: eps)
        // перемотка назад — кривая назад, без накопления
        XCTAssertEqual(auto.step(ms: 1000, dt: 0.1).gain, 0.25, accuracy: eps)
        // время неизвестно — значение стоит
        XCTAssertEqual(auto.step(ms: nil, dt: 0.1).gain, 0.25, accuracy: eps)
    }

    func testRampOverridesCurveThenHolds() {
        var auto = BlendDeckAutomation()
        auto.start(program([.gain: [key(0, 1), key(4, 1)]]))
        _ = auto.step(ms: 0, dt: 0.1)
        auto.enqueue(.gain(0, seconds: 1))
        XCTAssertEqual(auto.step(ms: 500, dt: 0.5).gain, 0.5, accuracy: eps)
        XCTAssertEqual(auto.step(ms: 1000, dt: 0.5).gain, 0, accuracy: eps)
        XCTAssertEqual(auto.step(ms: 2000, dt: 0.5).gain, 0, accuracy: eps)
    }

    func testRampToValuesAndNewProgramResets() {
        var auto = BlendDeckAutomation()
        auto.start(program([.lpHz: [key(0, 500)]]))
        XCTAssertEqual(auto.step(ms: 0, dt: 0.1).lpHz, 500, accuracy: eps)
        auto.enqueue(.values(BlendDeckAutomation.rest, seconds: 0.2))
        _ = auto.step(ms: 100, dt: 0.2)
        XCTAssertEqual(auto.current, BlendDeckAutomation.rest)
        auto.start(nil)
        XCTAssertTrue(auto.isIdle)
    }

    func testFinishedRampToRestGoesIdle() {
        var auto = BlendDeckAutomation()
        auto.start(program([.gain: [key(0, 1)]]))
        _ = auto.step(ms: 0, dt: 0.1)
        auto.enqueue(.values(BlendDeckAutomation.rest, seconds: 0.1))
        _ = auto.step(ms: 100, dt: 0.2)
        XCTAssertTrue(auto.isIdle)
    }

    func testMixIsGeometricForFrequencies() {
        let from = BlendDeckAutomation.rest.with(.hpHz, 100).with(.gain, 0)
        let to = from.with(.hpHz, 10_000).with(.gain, 1)
        let mid = BlendDeckAutomation.mix(from, to, 0.5)
        XCTAssertEqual(mid.hpHz, 1000, accuracy: 1e-6)
        XCTAssertEqual(mid.gain, 0.5, accuracy: eps)
    }

    // MARK: цепочка

    private func dsp(_ program: BlendDeckProgram?, echoDelaySec: Double = 0.01, sampleRate: Double = 1000) -> BlendDeckDSP {
        let d = BlendDeckDSP()
        d.prepare(sampleRate: sampleRate, channels: 1, maxFrames: 512)
        d.start(program, echoDelaySec: echoDelaySec)
        return d
    }

    private func run(_ d: BlendDeckDSP, _ input: [Float], startMs: Double = 0, sampleRate: Double = 1000) -> [Float]? {
        let ms = Double(input.count) * 1000 / sampleRate
        guard d.begin(startMs: startMs, durationMs: ms, frames: input.count) else { return nil }
        return input.enumerated().map { d.process($0.element, channel: 0, frame: $0.offset) }
    }

    func testBypassWhenIdle() {
        let d = dsp(nil)
        XCTAssertNil(run(d, [Float](repeating: 0.5, count: 128)))
    }

    func testNeutralProgramLeavesSignalUntouched() {
        let d = dsp(program([.gain: [key(0, 1)]]))
        let input = (0 ..< 256).map { Float(sin(Double($0) * 0.3)) }
        let out = run(d, input)
        XCTAssertEqual(out, input)
    }

    func testGainCurveSilencesDeck() {
        let d = dsp(program([.gain: [key(0, 0)]]))
        let out = run(d, [Float](repeating: 1, count: 256)) ?? []
        // новая программа начинается сразу с её значения, без хода от покоя (B не хлопает на старте)
        XCTAssertEqual(out.count, 256)
        XCTAssertTrue(out.allSatisfy { abs($0) < 1e-6 })
    }

    func testEchoRepeatsImpulseAfterDelay() {
        let d = dsp(program([.echoSend: [key(0, 1)]]))
        var input = [Float](repeating: 0, count: 128)
        input[0] = 1
        let out = run(d, input) ?? []
        XCTAssertEqual(out[0], 1, accuracy: 1e-6)
        XCTAssertEqual(out[10], 1, accuracy: 1e-6)
        XCTAssertEqual(out[5], 0, accuracy: 1e-6)
    }

    func testCancelStopsPendingEchoWithoutMutingTheDeck() {
        let d = dsp(program([.echoSend: [key(0, 1)], .feedback: [key(0, 0.55)]]), echoDelaySec: 0.2)
        var impulse = [Float](repeating: 0, count: 64)
        impulse[0] = 1
        XCTAssertEqual(run(d, impulse)?.first, 1)
        d.ramp(.values(BlendDeckAutomation.rest, seconds: 0.05))
        let dry = [Float](repeating: 0.125, count: 512)
        let out = run(d, dry) ?? dry
        XCTAssertEqual(out[136], 0.125, accuracy: 0.00001)
        XCTAssertEqual(Array(out.suffix(384)), Array(dry.suffix(384)))
    }

    func testLowPassCutsHighTone() {
        let d = dsp(program([.lpHz: [key(0, 50)]]))
        // 400 Гц при 1 кГц — далеко за срезом 50 Гц
        let input = (0 ..< 512).map { Float(sin(2 * Double.pi * 400 * Double($0) / 1000)) }
        let out = run(d, input) ?? []
        let tail = out[256...].map { abs($0) }.max() ?? 1
        XCTAssertLessThan(tail, 0.05)
    }

    func testCancelRampFadesOutAndHolds() {
        let d = dsp(program([.gain: [key(0, 1)]]))
        _ = run(d, [Float](repeating: 1, count: 64))
        d.ramp(.gain(0, seconds: 0.064))
        let out = run(d, [Float](repeating: 1, count: 128), startMs: 64) ?? []
        XCTAssertEqual(out.last ?? 1, 0, accuracy: 1e-6)
    }

    /// Провал перед перемоткой: множитель громкости уходит в 0 и возвращается к 1, кривые и рампы не трогает.
    func testDipSilencesThenRestoresOutput() {
        let d = dsp(program([.gain: [key(0, 1)]]))
        let ones = [Float](repeating: 1, count: 128)
        d.setDip(true)
        let down = run(d, ones) ?? []
        XCTAssertEqual(down.first ?? 0, 1, accuracy: 1e-6)
        XCTAssertEqual(down.last ?? 1, 0, accuracy: 1e-6)
        // пока провал держится — тишина
        let held = run(d, ones, startMs: 128) ?? []
        XCTAssertTrue(held.allSatisfy { abs($0) < 1e-6 })
        d.setDip(false)
        let up = run(d, ones, startMs: 256) ?? []
        XCTAssertEqual(up.first ?? 1, 0, accuracy: 1e-6)
        XCTAssertEqual(up.last ?? 0, 1, accuracy: 1e-6)
        // и кривая громкости цела
        let after = run(d, ones, startMs: 384) ?? []
        XCTAssertEqual(after, ones)
    }

    func testDipWorksWithoutProgram() {
        let d = dsp(nil)
        d.setDip(true)
        let out = run(d, [Float](repeating: 1, count: 256)) ?? []
        XCTAssertEqual(out.last ?? 1, 0, accuracy: 1e-6)
        d.setDip(false)
        _ = run(d, [Float](repeating: 1, count: 256), startMs: 256)
        // провал снят — дек снова обычный, цепочка в обходе
        XCTAssertNil(run(d, [Float](repeating: 1, count: 256), startMs: 512))
    }

    func testFilterFormulasAtDc() {
        let hp = Biquad.highPass(frequency: 200, q: 0.707, sampleRate: 44100)
        let lp = Biquad.lowPass(frequency: 200, q: 0.707, sampleRate: 44100)
        // усиление на нуле частот: (b0+b1+b2)/(1+a1+a2)
        XCTAssertEqual((hp.b0 + hp.b1 + hp.b2) / (1 + hp.a1 + hp.a2), 0, accuracy: 1e-9)
        XCTAssertEqual((lp.b0 + lp.b1 + lp.b2) / (1 + lp.a1 + lp.a2), 1, accuracy: 1e-9)
    }
}
