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

    /// IOS-03. На выходе одного и того же микшера различаем стерео, моно,
    /// выключенную громкость и поток из нулей, у которого всё равно идёт время.
    func testStereoIdentityBeforeAndAfterDSPAndTransfer() throws {
        try start()
        defer { output.stop() }
        func install(_ slot: Int, eq: Bool, mono: Bool = false, zero: Bool = false) -> RenderBus.Input {
            let params = AudioTapParams()
            var gains = Equalizer.flat
            gains[4] = 4
            params.update(gains: gains, eqEnabled: eq, normalize: false)
            let stream = RenderStream(origin: 0, end: 48_000)
            XCTAssertTrue(stream.append(48_000) { i in
                if zero { return SIMD2<Float>.zero }
                let t = Double(i) * 2 * .pi / 48_000
                let l = Float(0.28 * sin(400 * t))
                return SIMD2(l, mono ? l : Float(0.16 * cos(600 * t)))
            })
            let voice = RenderVoice(leveler: false, params: params)
            voice.playing.store(true, ordering: .releasing)
            let input = RenderBus.Input(voice, stream)
            output.bus.install(input, at: slot)
            return input
        }
        func inspect(_ tag: String, mono: Bool = false) throws -> SIMD2<Float> {
            _ = try pull(2400)
            let frames = try pull(2400)
            var peak = SIMD2<Float>.zero
            var left = 0.0, right = 0.0, cross = 0.0
            var frequency = SIMD2<Int>.zero
            for (i, f) in frames.enumerated() {
                let x = Double(f.x), y = Double(f.y)
                left += x * x
                right += y * y
                cross += x * y
                for k in 0..<2 {
                    peak[k] = max(peak[k], abs(f[k]))
                    if i > 0 && frames[i-1][k] <= 0 && f[k] > 0 { frequency[k] += 20 }
                }
            }
            let correlation = cross / sqrt(left * right)
            print("IOS-03 \(tag) hz=\(frequency) peaks=\(peak) corr=\(correlation)")
            XCTAssertEqual(frequency.x, 400, accuracy: 20)
            XCTAssertEqual(frequency.y, mono ? 400 : 600, accuracy: 20)
            XCTAssertEqual(correlation, mono ? 1 : 0, accuracy: 0.005)
            XCTAssertGreaterThan(peak.x, 0.05)
            XCTAssertGreaterThan(peak.y, 0.05)
            return peak
        }

        let a = install(0, eq: false)
        let dry = try inspect("dry")
        XCTAssertEqual(dry.x, 0.28, accuracy: 0.005)
        XCTAssertEqual(dry.y, 0.16, accuracy: 0.005)
        let b = install(1, eq: true)
        a.voice.fadeOut(frames: 1920)
        b.voice.fadeIn(frames: 1920)
        _ = try pull(1920)
        output.bus.install(nil, at: 0)
        let wet = try inspect("eq")
        XCTAssertGreaterThan(wet.x, dry.x * 1.05)
        XCTAssertGreaterThan(wet.y, dry.y * 1.05)
        b.voice.gain.store(0, ordering: .releasing)
        let muted = try pull(2400)
        XCTAssertTrue(muted.allSatisfy { $0 == .zero })
        XCTAssertEqual(b.stream.position.load(ordering: .acquiring), 9120)
        output.bus.install(nil, at: 1)
        _ = install(0, eq: true, mono: true)
        _ = try inspect("mono", mono: true)
        let silent = install(0, eq: true, zero: true)
        let zeros = try pull(2400)
        XCTAssertTrue(zeros.allSatisfy { $0 == .zero })
        XCTAssertEqual(silent.stream.position.load(ordering: .acquiring), 2400)
        XCTAssertEqual(clips, 0)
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

    func testMutedSeekDoesNotLeakPreviousStereoBoundary() throws {
        try start()
        defer { output.stop() }
        let original = make(0)
        _ = try pull(480)
        // Как при перемотке, меняем кольцо, оставляя голос и его DSP на месте.
        original.voice.gain.store(0, ordering: .releasing)
        let replacement = RenderStream(origin: 0, end: 60_000)
        tone(replacement, start: 0, n: 60_000)
        output.bus.install(.init(original.voice, replacement), at: 0)
        let muted = try pull(480)
        XCTAssertEqual(replacement.position.load(ordering: .acquiring), 480)
        XCTAssertTrue(muted.allSatisfy { $0 == .zero })
        XCTAssertEqual(output.bus.peakLeft.load(ordering: .acquiring), 0)
        XCTAssertEqual(output.bus.peakRight.load(ordering: .acquiring), 0)
        XCTAssertEqual(original.stream.position.load(ordering: .acquiring), 480)

        original.voice.gain.store(1, ordering: .releasing)
        let block = try pull(480)
        let stereo = BlendPCMFlightBucket.Stereo.measure(frames: block.count) { (block[$0].x, block[$0].y) }
        XCTAssertLessThan(abs(try XCTUnwrap(stereo.correlationMilli)), 5)
        XCTAssertEqual(output.bus.peakLeft.load(ordering: .acquiring), 0.34, accuracy: 0.001)
        XCTAssertEqual(output.bus.peakRight.load(ordering: .acquiring), 0.19, accuracy: 0.001)
        // В 10 мс помещаются ровно четыре периода левого канала и шесть правого.
        func periods(channel: Int) -> Int {
            block.indices.filter { i in
                let previous = i == 0 ? block.count - 1 : i - 1
                return block[previous][channel] < 0 && block[i][channel] >= 0
            }.count
        }
        XCTAssertEqual(periods(channel: 0), 4)
        XCTAssertEqual(periods(channel: 1), 6)
    }

    private func smooth(_ t: Double) -> Double { t * t * (3 - 2 * t) }

    func testContinuousTimeStretchThroughNativeMixer() throws {
        for initial in [0.935, 0.962, 1.035, 1.083] {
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
                let progress = Double(block) / 200
                let rate = initial + (1 - initial) * smooth(progress)
                XCTAssertEqual(input.stream.actualRate.load(ordering: .acquiring), rate, accuracy: 1e-8)
                XCTAssertEqual(input.stream.position.load(ordering: .acquiring), expectedMedia(Double(block * 480)), accuracy: 0.01)
            }
            func expectedMedia(_ outputFrame: Double) -> Double {
                let x = outputFrame / 96_000
                return (2400 + outputFrame) * initial + 96_000 * (1 - initial) * (pow(x, 3) - pow(x, 4) / 2)
            }
            let measured = expectedMedia(Double(try XCTUnwrap(arrival)))
            XCTAssertEqual(measured, 72_000, accuracy: 720)
            print("mark=\(arrival ?? -1) measuredSource=\(measured)")
            print("WSOLA \(initial) crossings=\(crossings) maxStep=\(jump)")
            XCTAssertLessThan(abs(crossings.x - 800), 4)
            XCTAssertLessThan(abs(crossings.y - 1200), 4)
            XCTAssertLessThan(jump, 0.06)
            XCTAssertEqual(clips, 0)
            XCTAssertLessThan(maxGap, 3)
        }
        output.stop()
    }

    /// TRIAL08. Меняем направление возврата точно на заданном выходном кадре.
    /// Эталон интегрирует кубическую скорость по Симпсону независимо от RenderStream.
    func testRetargetingAtFiveOffsetsThroughNativeStereoMixer() throws {
        try start()
        defer { output.stop() }
        var runs = 0
        var maxFrameError = 0.0
        var maxRateError = 0.0
        var maxDisplayError = 0.0
        var maxToneError = 0.0
        var maxStep: Float = 0
        for preserve in [true, false] {
            for (initial, target) in [(0.935, 0.962), (1.083, 1.035)] {
                for offset in [0, 24_000, 48_000, 91_200, 96_000] {
                    let stream = RenderStream(origin: 0, end: 300_000)
                    let voice = RenderVoice(leveler: false, params: AudioTapParams())
                    output.bus.install(.init(voice, stream), at: 0)
                    voice.preserve.store(preserve, ordering: .releasing)
                    voice.playing.store(true, ordering: .releasing)
                    XCTAssertFalse(voice.requestRate(1), "1 → 1 не пишет rate")
                    XCTAssertTrue(voice.requestRate(initial))
                    var sent = 0
                    func feed() {
                        while stream.writable >= 8192 {
                            let ok = stream.append(8192) { j in
                                let t = Double(sent + j) * 2 * .pi / 48_000
                                return SIMD2(Float(0.34 * sin(400 * t)), Float(0.19 * cos(600 * t)))
                            }
                            XCTAssertTrue(ok)
                            if !ok { return }
                            sent += 8192
                        }
                    }
                    feed()
                    var last = try XCTUnwrap(pull(2400).last)
                    var priorRate = initial
                    var cursor = 2400 * initial
                    func leg(from start: Double, to goal: Double, slope: Double, frames: Int) throws -> Double {
                        XCTAssertTrue(voice.requestRate(goal))
                        XCTAssertFalse(voice.requestRate(goal))
                        func speed(_ t: Double) -> Double {
                            start + (goal - start) * t * t * (3 - 2 * t) + slope * t * (1 - t) * (1 - t)
                        }
                        var crossings = SIMD2<Int>(repeating: 0)
                        var distance = 0.0
                        for block in 0..<(frames / 480) {
                            feed()
                            for sample in try pull(480) {
                                if last.x < 0 && sample.x >= 0 { crossings.x += 1 }
                                if last.y < 0 && sample.y >= 0 { crossings.y += 1 }
                                maxStep = max(maxStep, abs(sample.x - last.x), abs(sample.y - last.y))
                                last = sample
                            }
                            let n = Double((block + 1) * 480)
                            let t = n / 96_000
                            distance = n * (start + 4 * speed(t / 2) + speed(t)) / 6
                            let actual = stream.actualRate.load(ordering: .acquiring)
                            let consumed = stream.position.load(ordering: .acquiring)
                            maxFrameError = max(maxFrameError, abs(consumed - cursor - distance))
                            maxRateError = max(maxRateError, abs(actual - speed(t)))
                            XCTAssertLessThan(abs(actual - priorRate), 0.002)
                            priorRate = actual
                            if (block + 1) % 10 == 0 {
                                // Те же наблюдаемые часы и округление, что у экрана блокировки и кнопки плеера.
                                let ui = PlaybackPresentationSnapshot(transport: .playing, hasOwner: true, failed: false,
                                    elapsed: consumed / 48_000, heardRate: Float(actual), targetRate: Float(goal))
                                XCTAssertEqual(ui.displayPosition(fallback: 0), (cursor + distance) / 48_000, accuracy: 1e-6)
                                XCTAssertEqual(ui.clockRate, speed(t), accuracy: 1e-6)
                                let display = PlaybackEngine.displayRate(ui.heardRate)
                                maxDisplayError = max(maxDisplayError, abs(Double(display) - speed(t)))
                                let pitch = PlaybackEngine.displaySemitones(rate: ui.heardRate, pitch: 0, linked: !preserve)
                                maxToneError = max(maxToneError, abs(pitch - (preserve ? 0 : 12 * log2(speed(t)))))
                            }
                        }
                        let periods = preserve ? Double(frames) : distance
                        XCTAssertEqual(Double(crossings.x), periods / 120, accuracy: 2)
                        XCTAssertEqual(Double(crossings.y), periods / 80, accuracy: 2)
                        cursor += distance
                        return speed(Double(frames) / 96_000)
                    }
                    let changedAt = try leg(from: initial, to: 1, slope: 0, frames: offset)
                    let x = Double(offset) / 96_000
                    let slope = (1 - initial) * 6 * x * (1 - x)
                    _ = try leg(from: changedAt, to: target, slope: slope, frames: 96_000)
                    XCTAssertEqual(stream.actualRate.load(ordering: .acquiring), target)
                    XCTAssertEqual(stream.underruns.load(ordering: .acquiring), 0)
                    runs += 1
                }
            }
        }
        XCTAssertEqual(runs, 20)
        XCTAssertLessThan(maxFrameError, 1e-5)
        XCTAssertLessThan(maxRateError, 1e-9)
        XCTAssertLessThan(maxDisplayError, 0.005001)
        XCTAssertLessThan(maxToneError, 0.15)
        XCTAssertLessThan(maxStep, 0.028)
        XCTAssertLessThan(maxGap, 3)
        XCTAssertEqual(clips, 0)
        print("TRIAL08 runs=\(runs) frames=\(clock) maxFrameError=\(maxFrameError) maxRateError=\(maxRateError) maxDisplayError=\(maxDisplayError) maxToneError=\(maxToneError) maxStep=\(maxStep) maxGap=\(maxGap) clips=\(clips)")
    }

    private func fixture(_ dir: URL, frames: Int = 144_000, ref: String = "sc:123") throws -> RenderStream.File {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let track = Track(ref: ref, title: ref, artist: "test", artists: [], album: nil, durationMs: frames / 48,
                          coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil)
        let name = DownloadStore.fileName(ref: ref, ext: "wav")
        let url = dir.appendingPathComponent(name)
        let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(frames)))
        buffer.frameLength = buffer.frameCapacity
        let channels = try XCTUnwrap(buffer.floatChannelData)
        for i in 0..<frames {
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

    func testOneClockDuringRapidComparison() throws {
        let a = [SIMD2<Float>](repeating: SIMD2(0.2, 0), count: 9600)
        let b = [SIMD2<Float>](repeating: SIMD2(0, 0.7), count: 9600)
        let mix = try ClipComparison(a, b)
        var left = [Float](repeating: 0, count: 96), right = left
        for i in 0..<100 {
            mix.selected.store((1...10).contains(i) ? 1 : i % 2, ordering: .releasing)
            mix.read(&left, &right, count: 96)
            if i < 98 {
                for j in left.indices { XCTAssertEqual(left[j] + right[j], 0.2, accuracy: 1e-6) }
            }
            if i == 8 { XCTAssertEqual(right[0], 0.2, accuracy: 1e-6) }
            XCTAssertEqual(mix.finished.load(ordering: .acquiring), i == 99)
        }
        let longer = try ClipComparison(a, Array(b.prefix(480)))
        for _ in 0..<20 { longer.read(&left, &right, count: 96) }
        XCTAssertFalse(longer.finished.load(ordering: .acquiring))
        longer.selected.store(1, ordering: .releasing)
        longer.read(&left, &right, count: 96)
        XCTAssertTrue(longer.finished.load(ordering: .acquiring))
        XCTAssertThrowsError(try ClipComparison(a, [.zero]))
    }

    @MainActor
    func testRapidComparisonThroughSourceNode() throws {
        let clip = try ClipComparison(Array(repeating: SIMD2(0.2, 0), count: 24_000),
                                      Array(repeating: SIMD2(0, 0.7), count: 24_000))
        let engine = try TransitionClipSession.makeEngine(clip)
        XCTAssertEqual(engine.attachedNodes.filter { $0 is AVAudioSourceNode }.count, 1)
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: Double(TransitionClip.rate), channels: 2))
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 240)
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 240))
        try engine.start()
        defer { engine.stop() }
        for i in 0..<100 {
            clip.selected.store((i / 2) % 2, ordering: .releasing)
            let status = try engine.renderOffline(240, to: pcm)
            XCTAssertEqual(status, .success)
            XCTAssertEqual(pcm.frameLength, 240)
            let channels = try XCTUnwrap(pcm.floatChannelData)
            if i < 99 {
                for j in 0..<240 {
                    XCTAssertEqual(channels[0][j] + channels[1][j], 0.2, accuracy: 1e-5)
                }
                if !i.isMultiple(of: 2) { XCTAssertEqual(channels[(i / 2) % 2][239], 0.2, accuracy: 1e-5) }
            }
            XCTAssertEqual(clip.finished.load(ordering: .acquiring), i == 99)
        }
    }

    func testIndependentTransitionClip() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 48_000 * 40)
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000 }
        let a = BlendFixtures.track("a"), b = BlendFixtures.track("b")
        let clip = try TransitionClip(plan, a: a, b: b)
        XCTAssertEqual(clip.cue, 12 * TransitionClip.rate)
        XCTAssertEqual(clip.frames, 42 * TransitionClip.rate)
        let data = try await clip.render(file, file)
        XCTAssertEqual(data.count, clip.frames)
        XCTAssertEqual(data.first, .zero)
        XCTAssertEqual(data.last, .zero)
        for sec in [10, 40] {
            let part = data[(sec * TransitionClip.rate)..<((sec + 1) * TransitionClip.rate)]
            XCTAssertGreaterThan(part.map { abs($0.x) }.max() ?? 0, 0.18)
            XCTAssertGreaterThan(part.map { abs($0.y) }.max() ?? 0, 0.08)
            XCTAssertGreaterThan(part.map { abs($0.x - $0.y) }.max() ?? 0, 0.25)
        }
        XCTAssertThrowsError(try TransitionClip(BlendFixtures.planOf(.bass) { $0.outMs = 1000 }, a: a, b: b))
        try FileManager.default.removeItem(at: file.url)
        do {
            _ = try await clip.render(file, file)
            XCTFail("удалённый файл не должен начать воспроизведение")
        } catch TransitionClip.Failure.missing {}
    }

    func testTwoLocalFilesThroughR128AndEQOnIndependentChannels() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let params = AudioTapParams()
        var gains = Equalizer.flat
        gains[4] = 4 // 500 Гц, рядом с частотами обоих каналов фикстуры
        params.update(gains: gains, eqEnabled: true, normalize: true)
        let reference = try fixture(dir.appendingPathComponent("A"), frames: 48_000)
        let incoming = try fixture(dir.appendingPathComponent("B"), frames: 48_000)
        func install(_ file: RenderStream.File, slot: Int, lufs: Double) async throws -> RenderVoice {
            let stream = try await RenderStream.prepare(file, seconds: 0)
            let voice = RenderVoice(leveler: false, params: params)
            voice.gain.store(Float(Loudness.gain(lufs: lufs, enabled: true)), ordering: .releasing)
            voice.playing.store(true, ordering: .releasing)
            output.bus.install(.init(voice, stream), at: slot)
            return voice
        }
        try start()
        defer { output.stop() }
        let a = try await install(reference, slot: 0, lufs: -8)
        _ = try pull(4096)
        let quiet = try pull(4096)
        let b = try await install(incoming, slot: 1, lufs: -14)
        b.fadeIn(frames: 4096)
        a.fadeOut(frames: 4096)
        _ = try pull(4096)
        output.bus.install(nil, at: 0)
        let loud = try pull(4096)
        for channel in 0...1 {
            let first = try XCTUnwrap(quiet.map { abs($0[channel]) }.max())
            let last = try XCTUnwrap(loud.map { abs($0[channel]) }.max())
            XCTAssertEqual(first / last, Float(pow(10.0, -6.0 / 20)), accuracy: 0.005)
            XCTAssertGreaterThan(last, channel == 0 ? 0.25 : 0.14, "полосы EQ подняли уровень")
            let crossings = (1..<loud.count).filter { loud[$0-1][channel] < 0 && loud[$0][channel] >= 0 }
            XCTAssertEqual(Double(crossings.count), 4096 * (channel == 0 ? 0.05 : 0.04) / (2 * .pi), accuracy: 1)
        }
        XCTAssertEqual(clips, 0)
        XCTAssertLessThan(maxGap, 3)
    }

    /// TRIAL02. Окно в 480 кадров по обе стороны передачи — все отмены на границе,
    /// выход читается из нативного микшера, часы продвигает только renderOffline.
    func testThirtyLocalTransfersWithEQAndR128() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let files = try (0..<3).map { i in
            try fixture(dir.appendingPathComponent("file-\(i)"), frames: 48_000, ref: "sc:\(200+i)")
        }
        let params = AudioTapParams()
        var gains = Equalizer.flat
        gains[4] = 4
        params.update(gains: gains, eqEnabled: true, normalize: true)
        let levels = [-8.0, -14.0, -11.0]
        func prepare(_ i: Int) async throws -> RenderBus.Input {
            let stream = try await RenderStream.prepare(files[i], seconds: 0)
            let voice = RenderVoice(leveler: false, params: params)
            voice.gain.store(Float(Loudness.gain(lufs: levels[i], enabled: true)), ordering: .releasing)
            voice.playing.store(true, ordering: .releasing)
            return .init(voice, stream)
        }
        func levelsOfBlock() throws -> SIMD2<Float> {
            let data = try pull(2048)
            return SIMD2(data.map { abs($0.x) }.max() ?? 0, data.map { abs($0.y) }.max() ?? 0)
        }
        try start()
        defer { output.stop() }
        var current = try await prepare(0)
        output.bus.install(current, at: 0)
        _ = try pull(4096)
        let first = try levelsOfBlock()
        let reference = first / current.voice.gain.load(ordering: .acquiring)
        var before = 0, after = 0
        for i in 1...30 {
            let slot = i % 2
            if i % 3 == 1 {
                let cancelled = try await prepare(i % 3)
                cancelled.voice.fadeIn(frames: 4096)
                output.bus.install(cancelled, at: slot)
                _ = try pull(480)
                output.bus.install(nil, at: slot)
                let at = cancelled.stream.position.load(ordering: .acquiring)
                _ = try pull(480)
                XCTAssertEqual(cancelled.stream.position.load(ordering: .acquiring), at)
                before += 1
            }
            let next = try await prepare(i % 3)
            output.bus.install(next, at: slot)
            current.voice.fadeOut(frames: 4096)
            next.voice.fadeIn(frames: 4096)
            _ = try pull(480)
            if i % 3 == 2 {
                next.voice.finishFadeIn()
                after += 1
            } else { _ = try pull(3616) }
            output.bus.install(nil, at: 1-slot)
            let retired = current.stream.position.load(ordering: .acquiring)
            _ = try pull(1024)
            let gain = Float(pow(10.0, (-14.0 - levels[i % 3]) / 20))
            let expected = reference * gain
            let actual = try levelsOfBlock()
            next.voice.dsp.ramp(.gain(0.5, seconds: 0.01))
            _ = try pull(1024)
            let dipped = try levelsOfBlock()
            next.voice.dsp.start(nil, echoDelaySec: 0)
            let restored = try levelsOfBlock()
            for ch in 0...1 {
                XCTAssertEqual(actual[ch], expected[ch], accuracy: 0.002)
                XCTAssertEqual(dipped[ch], expected[ch] / 2, accuracy: 0.002)
                XCTAssertEqual(restored[ch], expected[ch], accuracy: 0.002)
            }
            XCTAssertEqual(current.stream.position.load(ordering: .acquiring), retired)
            XCTAssertEqual(next.stream.underruns.load(ordering: .acquiring), 0)
            current = next
        }
        XCTAssertEqual(before, 10)
        XCTAssertEqual(after, 10)
        XCTAssertGreaterThan(reference.x, 0.25)
        XCTAssertGreaterThan(reference.y, 0.14)
        XCTAssertEqual(clips, 0)
        XCTAssertLessThan(maxGap, 3)
        print("TRIAL02 frames=\(clock) before=\(before) after=\(after) normalized=\(reference) peaks=\(peaks) clip=\(clips) maxGap=\(maxGap)")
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

    /// B06. На середине возврата остановили выход и перемотали дважды,
    /// без единого выходного кадра между заменами декодера.
    func testPausedSeeksKeepActualRateAndSlopeAcrossRouteRestart() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 60_000)
        try start()
        defer { output.stop() }
        var maxRateError = 0.0
        var maxFrameError = 0.0
        for (initial, changed) in [(0.935, false), (1.083, true)] {
            let stream = try await RenderStream.prepare(file, seconds: 0)
            let deck = RenderDeck(output: output, slot: 0, file: file, stream: stream, quality: "PCM", leveler: false)
            output.install(deck)
            deck.preservesPitch = changed
            deck.rate = initial
            deck.play()
            _ = try pull(480)
            deck.rate = 1
            for _ in 0 ..< 12 { _ = try pull(4000) }
            let midpoint = (initial + 1) / 2
            let slope = 1.5 * (1 - initial)
            XCTAssertEqual(stream.actualRate.load(ordering: .acquiring), midpoint, accuracy: 1e-10)
            output.pause()
            deck.pause()
            for seconds in [0.25, 0] {
                let moved: Double? = await withCheckedContinuation { c in
                    deck.position(seconds) { c.resume(returning: $0) }
                }
                XCTAssertNotNil(moved)
                XCTAssertEqual(deck.currentTime, seconds, accuracy: 1 / 48_000)
                XCTAssertEqual(deck.stream.actualRate.load(ordering: .acquiring), midpoint, accuracy: 1e-10)
            }
            if changed { deck.rate = 1.035 }
            try output.start()
            XCTAssertTrue(try pull(128).allSatisfy { $0 == .zero })
            XCTAssertEqual(deck.currentTime, 0)
            deck.play()
            func speed(_ t: Double) -> Double {
                if !changed { return initial + (1 - initial) * smooth(0.5 + t) }
                return midpoint + (1.035 - midpoint) * smooth(t) + slope * t * (1 - t) * (1 - t)
            }
            for i in 1 ... 12 {
                let block = try pull(4000)
                XCTAssertGreaterThan(block.map { abs($0.x) }.max() ?? 0, 0.1)
                XCTAssertGreaterThan(block.map { abs($0.y) }.max() ?? 0, 0.05)
                let frames = Double(i * 4000)
                let t = frames / 96_000
                let expected = frames * (speed(0) + 4 * speed(t / 2) + speed(t)) / 6
                maxRateError = max(maxRateError, abs(deck.stream.actualRate.load(ordering: .acquiring) - speed(t)))
                maxFrameError = max(maxFrameError, abs(deck.currentTime * 48_000 - expected))
            }
            XCTAssertEqual(deck.stream.underruns.load(ordering: .acquiring), 0)
            output.release(deck)
        }
        XCTAssertEqual(clips, 0)
        XCTAssertLessThan(maxRateError, 1e-9)
        XCTAssertLessThan(maxFrameError, 1e-5)
        print("B06 seeks=4 frames=\(clock) maxFrameError=\(maxFrameError) maxRateError=\(maxRateError) clips=\(clips)")
    }

    func testSlotPinsSameRefAndStaleReleaseAreExact() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 24_000)
        var counts: [Int] = []
        output.onOwnedFilesChanged = { files in
            XCTAssertTrue(files.allSatisfy { $0 == file })
            counts.append(files.count)
        }
        defer { output.stop(); output.onOwnedFilesChanged = nil }
        let a = RenderDeck(output: output, slot: 0, file: file,
                           stream: try await RenderStream.prepare(file, seconds: 0), quality: "PCM", leveler: false)
        let b = RenderDeck(output: output, slot: 1, file: file,
                           stream: try await RenderStream.prepare(file, seconds: 0), quality: "PCM", leveler: false)
        output.install(a); output.install(b)
        let replacement = RenderDeck(output: output, slot: 0, file: file,
            stream: try await RenderStream.prepare(file, seconds: 0), quality: "PCM", leveler: false)
        output.install(replacement); output.release(a)
        XCTAssertEqual(counts, [0, 1, 2, 2], "no transient unpin on same-ref replacement/stale release")
        output.release(replacement)
        XCTAssertEqual(counts.last, 1)
        output.release(b)
        XCTAssertEqual(counts, [0, 1, 2, 2, 1, 0])
    }

    func testFullyBufferedDeletedFileCannotStartOrPromote() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 24_000)
        let stream = try await RenderStream.prepare(file, seconds: 0)
        XCTAssertEqual(stream.buffered, 24_000, "producer exhausted; no refill will catch revocation")
        let deck = RenderDeck(output: output, slot: 0, file: file, stream: stream, quality: "PCM", leveler: false)
        output.install(deck)
        try start(); defer { output.stop() }
        try FileManager.default.removeItem(at: file.url)
        deck.play()
        XCTAssertTrue(deck.isPaused)
        XCTAssertTrue(stream.failed.load(ordering: .acquiring))
        XCTAssertFalse(deck.outputConfirmed())
        XCTAssertTrue(try pull(480).allSatisfy { $0 == .zero })
        XCTAssertEqual(stream.position.load(ordering: .acquiring), 0)
    }

    func testSeekRejectsRevokedIndexAfterPreparation() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 24_000)
        let source = try await RenderStream.prepare(file, seconds: 0)
        var permitted = true
        let deck = RenderDeck(output: output, slot: 0, file: file, stream: source, quality: "PCM", leveler: false,
                              isAuthorizationCurrent: { permitted })
        output.install(deck); defer { output.stop() }
        let value: Double? = await withCheckedContinuation { c in
            deck.position(0.1) { c.resume(returning: $0) }
            // File remains intact but the authoritative index lease is revoked
            // before the async preparation returns to the main actor.
            permitted = false
        }
        XCTAssertNil(value)
        XCTAssertTrue(deck.stream === source)
        XCTAssertTrue(deck.isPaused)
        XCTAssertTrue(source.failed.load(ordering: .acquiring))
        XCTAssertFalse(deck.outputConfirmed())
    }

    func testRollingCorrectionRevalidatesAtCommitAndDoesNotResetInFlightRamp() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir)
        try start()
        defer { output.stop() }
        let stream = try await RenderStream.prepare(file, seconds: 0)
        let deck = RenderDeck(output: output, slot: 0, file: file, stream: stream, quality: "PCM", leveler: false)
        output.install(deck)
        deck.play()
        _ = try pull(480)
        var closureCalled = false
        // The authorization has changed by the time the prepared decoder is ready.
        let late: Double? = await withCheckedContinuation { c in
            deck.blendSeek(toSec: 0.5, ifStillQuiet: { closureCalled = true; return false }) { c.resume(returning: $0) }
        }
        XCTAssertTrue(closureCalled)
        XCTAssertNil(late)
        XCTAssertTrue(deck.stream === stream)
        XCTAssertEqual(deck.currentTime, 0.01, accuracy: 1 / 48_000)
        _ = try pull(480)
        XCTAssertEqual(deck.currentTime, 0.02, accuracy: 1 / 48_000)
        // A settled, genuinely quiet correction is still supported; not blanket-disabled.
        let accepted: Double? = await withCheckedContinuation { c in
            deck.blendSeek(toSec: 0.5, ifStillQuiet: { true }) { c.resume(returning: $0) }
        }
        XCTAssertNotNil(accepted)
        XCTAssertFalse(deck.stream === stream)
        let current = deck.stream
        _ = try pull(480)
        deck.rate = 0.935
        _ = try pull(480)
        let before = deck.currentTime, actual = current.actualRate.load(ordering: .acquiring)
        XCTAssertLessThan(actual, 1)
        XCTAssertGreaterThan(actual, 0.935)
        let blocked: Double? = await withCheckedContinuation { c in
            deck.blendSeek(toSec: 1, ifStillQuiet: { true }) { c.resume(returning: $0) }
        }
        XCTAssertNil(blocked)
        XCTAssertTrue(deck.stream === current)
        XCTAssertEqual(deck.currentTime, before, accuracy: 1 / 48_000)
        _ = try pull(480)
        let after = current.actualRate.load(ordering: .acquiring)
        XCTAssertEqual(after, 1 - 0.065 * smooth(960 / 96_000), accuracy: 1e-8)
        XCTAssertGreaterThan(deck.currentTime, before)
        // Explicit user seek remains available and is not constrained by the rolling gate.
        deck.pause()
        let user: Double? = await withCheckedContinuation { c in deck.position(1) { c.resume(returning: $0) } }
        XCTAssertNotNil(user)
        XCTAssertEqual(deck.currentTime, 1, accuracy: 1 / 48_000)
        XCTAssertEqual(Double(deck.actualRate), after, accuracy: 1e-7)
        deck.play()
        _ = try pull(128)
        XCTAssertEqual(Double(deck.actualRate), 1 - 0.065 * smooth(1088 / 96_000), accuracy: 1e-7)
        XCTAssertGreaterThan(deck.currentTime, 1)
    }

    func testResumeDuringRollingCorrectionKeepsOriginalStreamAndRateRamp() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 48_000)
        try start()
        defer { output.stop() }
        for initial in [0.962, 1.035, 1.083, 1.0] {
            let stream = try await RenderStream.prepare(file, seconds: 0)
            let deck = RenderDeck(output: output, slot: 1, file: file, stream: stream, quality: "PCM", leveler: false)
            output.install(deck)
            deck.rate = initial
            deck.play()
            _ = try pull(480)
            deck.rate = 1
            _ = try pull(480)
            let before = deck.currentTime
            let cancelled: Double? = await withCheckedContinuation { continuation in
                // BlendController.pause отзывает допуск к коррекции до возвращения декодера.
                deck.blendSeek(toSec: 0.5, ifStillQuiet: { false }) { continuation.resume(returning: $0) }
                deck.pause()
                deck.play()
            }
            XCTAssertNil(cancelled)
            XCTAssertTrue(deck.stream === stream)
            XCTAssertFalse(deck.isPaused)
            XCTAssertFalse(deck.seeking)
            let block = try pull(480)
            XCTAssertGreaterThan(deck.currentTime, before)
            XCTAssertEqual(stream.actualRate.load(ordering: .acquiring),
                           initial + (1 - initial) * smooth(960 / 96_000), accuracy: 1e-8)
            XCTAssertGreaterThan(block.map { abs($0.x) }.max() ?? 0, 0.1)
            XCTAssertGreaterThan(block.map { abs($0.y) }.max() ?? 0, 0.05)
            output.release(deck)
        }
    }

    func testRollingCorrectionCannotCancelExplicitSeek() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 48_000)
        try start()
        defer { output.stop() }
        let stream = try await RenderStream.prepare(file, seconds: 0)
        let deck = RenderDeck(output: output, slot: 1, file: file, stream: stream, quality: "PCM", leveler: false)
        output.install(deck)
        deck.play()
        let explicit: Double? = await withCheckedContinuation { continuation in
            deck.position(0.25) { continuation.resume(returning: $0) }
            deck.blendSeek(toSec: 0.75, ifStillQuiet: { true }) { XCTAssertNil($0) }
        }
        XCTAssertNotNil(explicit)
        XCTAssertEqual(deck.currentTime, 0.25, accuracy: 1 / 48_000)
        XCTAssertEqual(deck.epoch, 1)
        _ = try pull(480)
        XCTAssertGreaterThan(deck.currentTime, 0.25)
    }

    func testLegacyCorrectionChecksQuietWindowBeforeDipAndAgainBeforeSeek() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir, frames: 48_000)
        let player = AVQueuePlayer()
        let item = AVPlayerItem(url: file.url)
        player.insert(item, after: nil)
        let deck = BlendPlayerDeck(player: player, item: item, hls: false)
        deck.dsp.prepare(sampleRate: 48_000, channels: 2, maxFrames: 480)
        defer { deck.stop(); deck.dsp.unprepare(); player.removeAllItems() }

        let refused: Double? = await withCheckedContinuation { continuation in
            deck.blendSeek(toSec: 0.25, ifStillQuiet: { false }) { continuation.resume(returning: $0) }
            XCTAssertFalse(deck.dsp.begin(startMs: 0, durationMs: 10, frames: 480))
        }
        XCTAssertNil(refused)
        var checks = 0
        let revoked: Double? = await withCheckedContinuation { continuation in
            deck.blendSeek(toSec: 0.5, ifStillQuiet: {
                checks += 1
                return checks == 1
            }) { continuation.resume(returning: $0) }
        }
        XCTAssertNil(revoked)
        XCTAssertEqual(checks, 2)
        XCTAssertEqual(deck.currentTime, 0, accuracy: 1 / 48_000)
        XCTAssertFalse(deck.dsp.begin(startMs: 0, durationMs: 10, frames: 480))
    }

    func testPrivateRouteLossDuringInterruptionCancelsAutomaticResume() {
        // Смена конфигурации движка может прийти без отдельного oldDeviceUnavailable.
        let headphones = RenderOutput.routeAction(removed: false, wasPrivate: true, speaker: false,
            interrupted: true, allowed: true, playing: false, running: false)
        let speaker = RenderOutput.routeAction(removed: false, wasPrivate: true, speaker: true,
            interrupted: true, allowed: true, playing: false, running: false)
        let unplugged = RenderOutput.routeAction(removed: true, wasPrivate: true, speaker: false,
            interrupted: true, allowed: true, playing: false, running: false)
        XCTAssertEqual(speaker, .pause)
        XCTAssertEqual(unplugged, .pause)
        XCTAssertNotEqual(headphones, speaker)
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
        XCTAssertEqual(action(false, true, false, true, true, true, true), .suspend)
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
    /// Real RenderOutput/RenderDeck lifecycle. Explicit Pause of the normal
    /// graph overlap discards the old A exactly; Resume may never replay it.
    func testPlainTailCancellationBeforePauseDoesNotResumeOldDeck() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = try fixture(dir)
        try start()
        defer { output.stop() }
        func deck(_ slot: Int) async throws -> RenderDeck {
            let stream = try await RenderStream.prepare(file, seconds: 0)
            let result = RenderDeck(output: output, slot: slot, file: file, stream: stream, quality: "PCM", leveler: false)
            output.install(result)
            return result
        }
        let a = try await deck(0)
        a.play()
        _ = try pull(480)
        let b = try await deck(1)
        b.voice.fadeIn(frames: 96_000)
        a.voice.fadeOut(frames: 96_000)
        b.play()
        _ = try pull(480)
        let aAt = a.currentTime, bAt = b.currentTime
        output.cancelPlainTail(a, keeping: b)
        output.pause()
        b.pause()
        XCTAssertNil(output.slots[0]); XCTAssertTrue(output.slots[1] === b)
        XCTAssertTrue(a.isPaused)
        b.play()
        try output.start()
        _ = try pull(480)
        let data = try pull(480)
        XCTAssertGreaterThan(data.map { abs($0.x) }.max() ?? 0, 0.2)
        XCTAssertEqual(a.currentTime, aAt, accuracy: 1 / 48_000)
        XCTAssertEqual(b.currentTime, bAt + 960 / 48_000, accuracy: 1 / 48_000)
        // Stale tail cancellation after reuse cannot remove or affect either current slot.
        let replacement = try await deck(0)
        output.cancelPlainTail(a, keeping: b)
        XCTAssertTrue(output.slots[0] === replacement)
        XCTAssertTrue(output.slots[1] === b)
    }

}
