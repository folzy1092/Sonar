import XCTest
@testable import Sonar

final class BlendLocalEnvelopeTests: XCTestCase {
    func testDipAcrossShortCallbacksHasNoStepAtTheBoundary() {
        let d = BlendDeckDSP()
        d.prepare(sampleRate: 48000, channels: 2, maxFrames: 512)
        for down in [true, false] {
            d.setDip(down)
            var previous: Float = down ? 1 : 0
            var jump: Float = 0
            for count in [17, 31, 63, 97, 127, 145, 32] {
                let active = d.begin(startMs: nil, durationMs: Double(count) / 48, frames: count)
                for frame in 0..<count {
                    let sample = active ? d.process(1, channel: 0, frame: frame) : 1
                    jump = max(jump, abs(sample - previous))
                    previous = sample
                }
            }
            XCTAssertLessThanOrEqual(jump, 1.001 / 480)
            XCTAssertEqual(previous, down ? 0 : 1, accuracy: 0.00001)
        }
    }

    func testEchoKeepsMillisecondsWhenRouteChangesRate() throws {
        let d = BlendDeckDSP()
        let key = BlendCurveKey(bar: 0, v: 1, shape: .lin)
        let curves = BlendCurves(a: [:], b: [.echoSend: [key]], promoteBar: 4, endBar: 4,
                                 echoDelaySec: 0.01, rest: BlendDeckAutomation.rest)
        let program = BlendDeckProgram(curves: curves, side: .b, gainMul: 1,
                                       map: BlendBarMap(bar0: 0, ms0: 0, msPerBar: 1000))
        d.start(program, echoDelaySec: 0.01)
        for hz in [48000, 44100, 16000, 48000] {
            d.prepare(sampleRate: Double(hz), channels: 1, maxFrames: 512)
            XCTAssertTrue(d.begin(startMs: 0, durationMs: 512000 / Double(hz), frames: 512))
            let samples = (0..<512).map { d.process($0 == 0 ? 1 : 0, channel: 0, frame: $0) }
            XCTAssertEqual(samples.dropFirst().firstIndex(where: { abs($0) > 0.5 }), hz / 100)
            d.unprepare()
        }
    }

    @MainActor
    func testDiskUpgradePreservesOldMapsAndSavesOnlyCompleteCurrentMap() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        for v in [1, 2] {
            let ref = "sc:\(v)"
            var old = BlendFixtures.track(ref)
            old.version = v
            if v == 2 { old.bars.kicks = old.bars.energy.map { _ in 0x1111 } }
            XCTAssertTrue(BlendAnalysisFiles.write(old, in: root))
            var finish: (@MainActor (Result<BlendAnalysis, Error>) -> Void)?
            var computes = 0, writes = 0
            let queue = BlendAnalyzeQueue(deps: BlendAnalyzeDeps(
                load: { refs, _, done in done(BlendAnalysisFiles.read(refs, in: root)) },
                compute: { _, _, done in computes += 1; finish = done },
                save: { map, _, done in
                    writes += 1
                    XCTAssertTrue(BlendAnalysisFiles.write(map, in: root))
                    done()
                }))
            var received: [Int] = []
            queue.request(ref, from: .builder) { if let map = $0 { received.append(map.version) } }
            queue.request(ref) { if let map = $0 { received.append(map.version) } }
            XCTAssertEqual(queue.peek(ref)?.version, v)
            XCTAssertEqual(computes, 1)
            XCTAssertEqual(writes, 0)
            var fresh = old
            fresh.version = 3
            fresh.bars.kicks = old.bars.energy.map { _ in 0x1111 }
            XCTAssertFalse(BlendAnalysisFiles.write(fresh, in: root))
            XCTAssertEqual(BlendAnalysisFiles.read([ref], in: root)[ref], old)
            fresh.bars.highAttack = old.bars.energy.map { _ in 0.75 }
            fresh.localLufs = Array(repeating: -18, count: Int(ceil(fresh.durationMs / 1000)))
            finish?(.success(fresh))
            XCTAssertEqual(writes, 1)
            XCTAssertEqual(queue.peek(ref), fresh)
            XCTAssertEqual(BlendAnalysisFiles.read([ref], in: root)[ref], fresh)
            XCTAssertEqual(received, [3, 3])
            queue.request(ref)
            XCTAssertEqual(computes, 1)
        }
    }

    /// E05. Два разных тона с целым числом периодов в 10 мс. В середине B плавный подъём на 6 дБ.
    func testTwoDeckAmbientPowerComparedWithEqualPowerWithoutGrid() {
        var a = BlendFixtures.track("sc:a", bpm: 120, gridStable: false)
        a.localLufs = Array(repeating: -30, count: 134)
        func boost(_ sec: Double) -> Double {
            guard (4...14).contains(sec) else { return 0 }
            let value = sin(Double.pi * (sec - 4) / 10)
            return 6 * value * value
        }
        var b = a
        b.ref = "ym:b"
        b.localLufs = (0..<134).map { -30.0 + boost(Double($0)) }
        let raw = BlendFixtures.planOf(.smooth) {
            $0.sync = false
            $0.bars = 8
            $0.tempoA = 120
            $0.tempoB = 120
            $0.inMs = 0
            $0.inAtBar = 0
            $0.outMs = 104000
            $0.endAMs = 120000
            $0.gainDb = 0
        }
        let adjusted = BlendPlanner.balanceAmbient(raw, a, b)
        for rate in [44100.0, 48000.0] {
            let n = Int(rate / 100)
            let x = (0..<n).map { Float(0.02 * sin(2 * Double.pi * 400 * Double($0) / rate)) }
            let y = (0..<n).map { Float(0.02 * sin(2 * Double.pi * 700 * Double($0) / rate)) }
            func spread(_ p: TransitionPlan) -> Double {
                let left = BlendDeckDSP(), right = BlendDeckDSP()
                for dsp in [left, right] { dsp.prepare(sampleRate: rate, channels: 1, maxFrames: 512) }
                defer { left.unprepare(); right.unprepare() }
                let curves = BlendMix.curvesFor(p, nyquist: rate / 2)
                left.start(.init(curves: curves, side: .a, gainMul: 1, map: .a(p, a)), echoDelaySec: 0)
                right.start(.init(curves: curves, side: .b, gainMul: 1, map: .b(p, b)), echoDelaySec: 0)
                var power = Array(repeating: 0.0, count: 16)
                for block in 0..<1600 {
                    let time = Double(block) * 10
                    let gain = Float(pow(10.0, boost(time / 1000) / 20))
                    XCTAssertTrue(left.begin(startMs: p.outMs + time, durationMs: 10, frames: n))
                    XCTAssertTrue(right.begin(startMs: time, durationMs: 10, frames: n))
                    for i in 0..<n {
                        let v = Double(left.process(x[i], channel: 0, frame: i))
                        let w = Double(right.process(y[i] * gain, channel: 0, frame: i))
                        power[block / 100] += (v + w) * (v + w)
                    }
                }
                return 10 * log10(power.max()! / power.min()!)
            }
            // У обычного Smooth есть эквализация. Для чистого equal-power задаём единичную поправку.
            var equal = raw
            equal.ambientTrim = Array(repeating: 1, count: 17)
            let smooth = spread(raw), before = spread(equal), after = spread(adjusted)
            print("E05", Int(rate), "Гц, разброс мощности в дБ. Smooth", smooth, "equal-power", before, "локальный", after)
            XCTAssertLessThan(after, smooth)
            XCTAssertGreaterThan(before, 3)
            XCTAssertLessThan(after, 1)
            XCTAssertLessThan(after, before / 3)
        }
    }

    /// Вход — моно синус, усиление рассчитывается по RMS последних 4096 кадров.
    private func response(_ program: BlendDeckProgram, hz: Double, rate: Double) throws -> Double {
        let dsp = BlendDeckDSP()
        dsp.prepare(sampleRate: rate, channels: 1, maxFrames: 512)
        defer { dsp.unprepare() }
        XCTAssertFalse(dsp.begin(startMs: 0, durationMs: 5, frames: 128))
        dsp.start(program, echoDelaySec: 0)
        var power = 0.0, input = 0.0, peak = 0.0
        for block in 0..<12 {
            let time = Double(block * 512) * 1000 / rate
            XCTAssertTrue(dsp.begin(startMs: 9800 + time, durationMs: 512000 / rate, frames: 512))
            for frame in 0..<512 {
                let x = 0.02 * sin(2 * Double.pi * hz * Double(block * 512 + frame) / rate)
                let y = Double(dsp.process(Float(x), channel: 0, frame: frame))
                peak = max(peak, abs(y))
                if block >= 4 { input += x*x; power += y*y }
            }
        }
        XCTAssertLessThan(peak, 0.021)
        XCTAssertTrue(dsp.begin(startMs: 17000, durationMs: 512000 / rate, frames: 512))
        for i in 0..<512 {
            let y = dsp.process(0.012, channel: 0, frame: i)
            if i >= 128 { XCTAssertEqual(y, 0.012, accuracy: 1e-6) }
        }
        dsp.start(nil, echoDelaySec: 0)
        XCTAssertFalse(dsp.begin(startMs: 18000, durationMs: 512000 / rate, frames: 512))
        return 10 * log10(power / input)
    }

    func testOnlyHighBandDucksWithNoOvershootAndDryExit() throws {
        var b = BlendFixtures.track("sc:2", bpm: 120)
        b.bars.energy = b.bars.energy.map { _ in 0.8 }
        b.bars.highAttack = b.bars.energy
        b.bars.onsets = b.bars.energy
        var options = BlendFixtures.opts
        options.vocalsA = .init(confidence: 0.95, spans: [.init(startMs: 112000, endMs: 116000, role: .main)])
        let raw = BlendFixtures.planOf(.smooth) {
            $0.sync = false; $0.tempoA = 120; $0.tempoB = 120; $0.bars = 8; $0.inMs = 0
            $0.outMs = 104000; $0.endAMs = 120000
        }
        let a = BlendFixtures.track("sc:1", bpm: 120)
        let plan = BlendPlanner.protectVoice(raw, a, b, options)
        XCTAssertEqual(plan.highTrimB?[20], -4.5)
        for rate in [44100.0, 48000.0] {
            func deck(_ p: TransitionPlan) -> BlendDeckProgram {
                .init(curves: BlendMix.curvesFor(p, nyquist: rate / 2), side: .b, gainMul: 1, map: .b(p, b))
            }
            var responses = [Double]()
            for hz in [100.0, 1000, 2500, 3200, 4000, 6000, 9000, 12000, 18000] {
                let delta = try response(deck(plan), hz: hz, rate: rate) - response(deck(raw), hz: hz, rate: rate)
                XCTAssertTrue(delta.isFinite)
                XCTAssertGreaterThanOrEqual(delta, -4.55)
                XCTAssertLessThanOrEqual(delta, 0.05)
                responses.append(delta)
            }
            print("E06 \(Int(rate)) Гц, отклонение, дБ", responses.map { ($0 * 100).rounded() / 100 })
            XCTAssertEqual(responses[0], 0, accuracy: 0.03)
            XCTAssertEqual(responses[3], -2.25, accuracy: 0.12)
            XCTAssertEqual(responses[8], -4.5, accuracy: 0.06)
        }
    }
}
