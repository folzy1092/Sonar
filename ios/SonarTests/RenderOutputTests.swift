import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class RenderOutputTests: XCTestCase {
    private let output = RenderOutput()
    private var clock = 0
    private var peaks = SIMD2<Float>(repeating: 0)
    private var maxGap = 0
    private var gap = 0
    private var clips = 0

    private func start() throws {
        let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: fmt, maximumFrameCount: 4096)
        try output.start()
    }

    private func pull(_ n: Int) throws -> [SIMD2<Float>] {
        let engine = output.engine
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: engine.manualRenderingFormat, frameCapacity: 4096))
        guard try engine.renderOffline(AVAudioFrameCount(n), to: buffer) == .success else {
            XCTFail("offline render"); return []
        }
        clock += n
        XCTAssertEqual(engine.manualRenderingSampleTime, Int64(clock))
        XCTAssertEqual(output.bus.frames.load(ordering: .acquiring), clock)
        XCTAssertEqual(Int(buffer.frameLength), n)
        let planes = try XCTUnwrap(buffer.floatChannelData)
        return (0..<n).map { i in
            let x = SIMD2(planes[0][i], planes[1][i])
            if !x.x.isFinite || !x.y.isFinite || abs(x.x) >= 1 || abs(x.y) >= 1 { clips += 1 }
            peaks.x = max(peaks.x, abs(x.x))
            peaks.y = max(peaks.y, abs(x.y))
            gap = max(abs(x.x), abs(x.y)) < 0.0001 ? gap + 1 : 0
            maxGap = max(gap, maxGap)
            return x
        }
    }

    private func tone(_ stream: RenderStream, start: Int, n: Int) {
        XCTAssertTrue(stream.append(n) { j in
            let t = Double(start + j) * 2 * .pi / 48_000
            let distance = min(start + j - 72_000, 76_000 - start - j)
            let marker: Float = 1 + 0.9 * min(1, max(0, Float(distance) / 240))
            return SIMD2(Float(0.34 * sin(400 * t)), Float(0.19 * cos(600 * t))) * marker
        })
    }

    private func make(_ slot: Int, silent: Bool = false) -> RenderBus.Input {
        let source = RenderStream(origin: 0, end: 240_000)
        if !silent { tone(source, start: 0, n: 60_000) }
        let voice = RenderVoice(leveler: false, params: AudioTapParams())
        voice.playing.store(true, ordering: .releasing)
        let input = RenderBus.Input(voice, source)
        output.bus.install(input, at: slot)
        return input
    }

    func testAlternatingMixerWithStarvationAnd63msReuse() throws {
        try start()
        defer { output.stop() }
        var a = make(0)
        _ = try pull(1024)
        for k in 0..<32 {
            let slot = (k + 1) % 2
            if k == 8 {
                let empty = make(slot, silent: true)
                let before = a.stream.position.load(ordering: .relaxed)
                _ = try pull(4096)
                XCTAssertEqual(a.stream.position.load(ordering: .relaxed), before + 4096)
                XCTAssertEqual(empty.stream.position.load(ordering: .relaxed), 0)
                XCTAssertEqual(empty.stream.underruns.load(ordering: .relaxed), 1)
            }
            let b = make(slot)
            a.voice.fadeOut(frames: 1920)
            b.voice.fadeIn(frames: 1920)
            for _ in 0..<5 { _ = try pull(480) }
            output.bus.install(nil, at: 1 - slot)
            _ = try pull(3024)
            XCTAssertEqual(b.stream.position.load(ordering: .relaxed), 5424)
            XCTAssertTrue(output.engine.isRunning)
            a = b
        }
        print("mix 32 clock=\(clock) L=\(peaks.x) R=\(peaks.y) clip=\(clips) maxGap=\(maxGap)")
        XCTAssertLessThanOrEqual(maxGap, 2)
        XCTAssertEqual(clips, 0)
        XCTAssertGreaterThan(peaks.x, peaks.y * 1.2)
        XCTAssertGreaterThan(peaks.y, 0.17)
    }

    func testContinuousTimeStretchThroughNativeMixer() throws {
        for initial in [0.935, 0.962, 1.083] {
            if clock == 0 { try start() }
            let input = make(0)
            input.voice.rate.store(initial, ordering: .releasing)
            _ = try pull(2400)
            input.voice.rate.store(1, ordering: .releasing)
            var sent = 60_000
            var arrival: Int?
            var frame = 0
            var last: SIMD2<Float>?
            var crossings = SIMD2<Int>(repeating: 0)
            var jump: Float = 0
            for block in 1...200 {
                if input.stream.writable >= 8192 {
                    tone(input.stream, start: sent, n: 8192)
                    sent += 8192
                }
                for x in try pull(480) {
                    if arrival == nil, abs(x.x) > 0.48 { arrival = frame }
                    frame += 1
                    if let last {
                        if last.x < 0 && x.x >= 0 { crossings.x += 1 }
                        if last.y < 0 && x.y >= 0 { crossings.y += 1 }
                        jump = max(jump, abs(x.x - last.x), abs(x.y - last.y))
                    }
                    last = x
                }
                let rate = initial + (1 - initial) * Double(block) / 200
                XCTAssertEqual(input.stream.actualRate.load(ordering: .acquiring), rate, accuracy: 1e-8)
                let expected = 2400 * initial + Double(block * 480) * (initial + rate) / 2
                XCTAssertEqual(input.stream.position.load(ordering: .acquiring), expected, accuracy: 0.01)
            }
            let curve = try SingleOutputRateTrajectory(outputStart: 0, duration: 96_000, mediaStart: 2400 * initial,
                                                       from: initial, to: 1)
            let predicted = try curve.outputFrame(at: 72_000)
            XCTAssertEqual(Double(try XCTUnwrap(arrival)), predicted, accuracy: 720)
            print("mark=\(arrival ?? -1) expected=\(predicted)")
            print("WSOLA \(initial) crossings=\(crossings) maxStep=\(jump)")
            XCTAssertLessThan(abs(crossings.x - 800), 4)
            XCTAssertLessThan(abs(crossings.y - 1200), 4)
            XCTAssertLessThan(jump, 0.06)
            XCTAssertEqual(clips, 0)
            XCTAssertLessThan(maxGap, 3)
        }
        output.stop()
    }

    private func fixture(_ dir: URL) throws -> RenderStream.File {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let ref = "sc:123"
        let track = Track(ref: ref, title: ref, artist: "test", artists: [], album: nil, durationMs: 3000,
                          coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil)
        let name = DownloadStore.fileName(ref: ref, ext: "wav")
        let url = dir.appendingPathComponent(name)
        let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: 144_000))
        buffer.frameLength = buffer.frameCapacity
        let channels = try XCTUnwrap(buffer.floatChannelData)
        for i in 0..<144_000 {
            channels[0][i] = Float(sin(Double(i) * 0.05)) * 0.25
            channels[1][i] = Float(cos(Double(i) * 0.04)) * 0.14
        }
        do { try AVAudioFile(forWriting: url, settings: fmt.settings).write(from: buffer) }
        let bytes = try XCTUnwrap(url.resourceValues(forKeys: [.fileSizeKey]).fileSize)
        let entry = DownloadStore.Entry(track: track, file: name, quality: "PCM", bytes: Int64(bytes))
        try JSONEncoder().encode([entry]).write(to: dir.appendingPathComponent("downloads.json"))
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        return try XCTUnwrap(store.singleOutputAuthorization(ref: ref))
    }

    func testPauseSeekAndStaleReleaseOnReusedSlot() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir)
        try start()
        defer { output.stop() }
        func next() async throws -> RenderDeck {
            let stream = try await RenderStream.prepare(file, seconds: 0)
            let deck = RenderDeck(output: output, slot: 0, file: file, stream: stream, quality: "PCM", leveler: false)
            output.install(deck)
            deck.play()
            return deck
        }
        let old = try await next()
        _ = try pull(3024)
        XCTAssertFalse(old.outputConfirmed())
        _ = try pull(480)
        XCTAssertTrue(old.outputConfirmed())
        old.pause()
        let at = old.currentTime
        let silence = try pull(480)
        XCTAssertTrue(silence.allSatisfy { $0 == .zero })
        XCTAssertEqual(old.currentTime, at)
        let oldStream = old.stream
        let latency: Double? = await withCheckedContinuation { c in old.position(at) { c.resume(returning: $0) } }
        XCTAssertNotNil(latency)
        XCTAssertFalse(old.stream === oldStream)
        XCTAssertTrue(old.isPaused)
        XCTAssertEqual(old.currentTime, at, accuracy: 1 / 48_000)
        old.play()
        _ = try pull(480)
        XCTAssertFalse(old.outputConfirmed())
        XCTAssertEqual(old.currentTime, at + 0.01, accuracy: 1 / 48_000)
        var cancelled = false
        old.position(1) { seconds in XCTAssertNil(seconds); cancelled = true }
        output.release(old)
        _ = try pull(3024)
        let fresh = try await next()
        output.release(old)
        old.pause()
        for _ in 0..<100 where !cancelled { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(cancelled)
        _ = try pull(480)
        XCTAssertTrue(output.slots[0] === fresh)
        XCTAssertEqual(fresh.currentTime, 0.01, accuracy: 1 / 48_000)
        XCTAssertTrue(output.engine.isRunning)
    }

    func testInterruptedRouteAndCancelledFade() throws {
        try start()
        defer { output.stop() }
        let a = make(0)
        _ = try pull(480)
        let b = make(1)
        b.voice.fadeIn(frames: 240_000)
        a.voice.fadeOut(frames: 240_000)
        _ = try pull(480)
        let action = RenderOutput.routeAction
        XCTAssertEqual(action(false, true, true, false, true, true, false), .pause)
        XCTAssertEqual(action(true, false, false, false, true, true, true), .pause)
        XCTAssertEqual(action(false, true, false, true, true, true, true), .pause)
        let before = b.stream.position.load(ordering: .relaxed)
        output.pause()
        XCTAssertFalse(output.engine.isRunning)
        XCTAssertEqual(action(false, true, false, false, false, true, false), .pause)
        XCTAssertEqual(b.stream.position.load(ordering: .relaxed), before)
        b.voice.finishFadeIn()
        output.bus.install(nil, at: 0)
        XCTAssertEqual(action(false, true, false, false, true, true, false), .restart)
        try output.start()
        XCTAssertEqual(action(false, true, false, false, true, true, true), .keep)
        _ = try pull(480)
        let samples = try pull(480)
        XCTAssertGreaterThan(samples.map { abs($0.x) }.max() ?? 0, 0.33)
        XCTAssertEqual(b.stream.position.load(ordering: .relaxed), before + 960)
        XCTAssertEqual(a.stream.position.load(ordering: .relaxed), 960)
    }

    func testPartialRenderInvalidatesPromotionProof() throws {
        try start()
        defer { output.stop() }
        let input = make(0, silent: true)
        tone(input.stream, start: 0, n: 3000)
        _ = try pull(480)
        XCTAssertGreaterThan(input.stream.lastBlock.load(ordering: .acquiring), 0)
        _ = try pull(480)
        XCTAssertEqual(input.stream.lastBlock.load(ordering: .acquiring), 0)
        XCTAssertEqual(input.stream.position.load(ordering: .relaxed), 952)
        XCTAssertEqual(input.stream.underruns.load(ordering: .relaxed), 1)
        XCTAssertTrue(input.stream.unavailable)
        tone(input.stream, start: 3000, n: 4096)
        _ = try pull(480)
        XCTAssertFalse(input.stream.unavailable)
    }
}
