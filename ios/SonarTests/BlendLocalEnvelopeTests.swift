import XCTest
@testable import Sonar

final class BlendLocalEnvelopeTests: XCTestCase {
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
