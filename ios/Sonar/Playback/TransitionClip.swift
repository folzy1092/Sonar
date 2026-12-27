import AVFoundation
import Observation

/// Временная шкала не обращается к основной очереди. Шаг 1/64 такта совпадает с preview.ts.
struct TransitionClip: Sendable {
    static let rate = 24_000
    struct Point: Sendable {
        let frame: Int
        let firstMs: Double
        let secondMs: Double
    }
    let first: BlendDeckProgram
    let second: BlendDeckProgram
    let points: [Point]
    let cue: Int
    let frames: Int
    let endA: Double

    init(_ plan: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis) throws {
        let curves = BlendMix.curvesFor(plan, nyquist: 12_000)
        guard a.bpm > 0, b.bpm > 0, plan.inMs >= 0, plan.inAtBar >= 0,
              Double(plan.inAtBar) <= curves.endBar, (0...128).contains(curves.endBar) else { throw Failure.length }
        let gain = pow(10, plan.gainDb / 20)
        first = BlendDeckProgram(curves: curves, side: .a, gainMul: gain, map: .a(plan, a))
        second = BlendDeckProgram(curves: curves, side: .b, gainMul: gain, map: .b(plan, b))
        endA = plan.endAMs
        func tempo(_ bar: Double) -> Double { BlendMix.tempoAt(plan, bar: bar) ?? plan.tempoA }
        func rateB(_ bar: Double) -> Double { (plan.sync ? tempo(bar) * plan.beatRatio : plan.tempoB) / b.bpm }
        var bar = 0.0, seconds = 12.0, x = plan.outMs, y = plan.inMs
        let start = x - seconds * 1000 * tempo(0) / a.bpm
        guard start >= 0, start.isFinite else { throw Failure.length }
        var path = [Point(frame: 0, firstMs: start, secondMs: y),
                    Point(frame: 12 * Self.rate, firstMs: x, secondMs: y)]
        while bar < curves.endBar {
            let next = min(bar + 1.0 / 64, curves.endBar)
            let dt = (next - bar) * 480 / (tempo(bar) + tempo(next))
            guard dt > 0, seconds + dt + 15 <= 150 else { throw Failure.length }
            x += dt * 500 * (tempo(bar) + tempo(next)) / a.bpm
            if bar >= Double(plan.inAtBar) { y += dt * 500 * (rateB(bar) + rateB(next)) }
            seconds += dt
            path.append(Point(frame: Int((seconds * Double(Self.rate)).rounded()), firstMs: x, secondMs: y))
            bar = next
        }
        cue = path[1 + plan.inAtBar * 64].frame
        frames = path.last!.frame + 15 * Self.rate
        path.append(Point(frame: frames, firstMs: x, secondMs: y + 15_000 * rateB(bar)))
        points = path
    }

    enum Failure: Error { case length, missing, silence }

    func render(_ a: RenderStream.File, _ b: RenderStream.File) async throws -> [SIMD2<Float>] {
        var out = [SIMD2<Float>](repeating: .zero, count: frames)
        try await mix(a, firstDeck: true, into: &out)
        try await mix(b, firstDeck: false, into: &out)
        var peak: Float = 0
        for frame in out { peak = max(peak, abs(frame.x), abs(frame.y)) }
        guard peak.isFinite, peak > 0 else { throw Failure.silence }
        let gain = min(1, 0.98 / peak)
        for i in out.indices {
            out[i] *= gain * min(1, Float(min(i, frames - 1 - i)) / 192)
        }
        return out
    }

    private func mix(_ file: RenderStream.File, firstDeck: Bool, into out: inout [SIMD2<Float>]) async throws {
        guard file.isCurrent() else { throw Failure.missing }
        let decoder = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: file.url, expectedBytes: file.bytes)
        let program = firstDeck ? first : second
        let stop = firstDeck ? points[points.count - 2].frame : frames
        var frame = firstDeck ? 0 : cue
        var index = firstDeck ? 0 : points.firstIndex { $0.frame == cue }!
        func time(_ point: Point) -> Double { firstDeck ? point.firstMs : point.secondMs }
        let start = time(points[index])
        guard start >= 0, start <= Double(decoder.frameCount) / 48 else { throw Failure.length }
        try decoder.seek(to: Int64((start * 48).rounded(.down)))
        let dsp = BlendDeckDSP()
        dsp.prepare(sampleRate: 48_000, channels: 2, maxFrames: 4096)
        defer { dsp.unprepare() }
        dsp.start(program, echoDelaySec: program.curves.echoDelaySec)
        var previous = SIMD2<Float>.zero
        var lastMs = 0.0
        while frame < stop, let chunk = try decoder.read() {
            try Task.checkCancellation()
            guard file.isCurrent(), let planes = chunk.buffer.floatChannelData else { throw Failure.missing }
            let count = Int(chunk.buffer.frameLength)
            let active = dsp.begin(startMs: Double(chunk.startFrame) / 48, durationMs: Double(count) / 48, frames: count)
            for i in 0..<count {
                let left = planes[0][i], right = planes[1][i]
                let current = active ? SIMD2(dsp.process(left, channel: 0, frame: i), dsp.process(right, channel: 1, frame: i)) : SIMD2(left, right)
                let ms = Double(chunk.startFrame + Int64(i)) / 48
                while frame < stop {
                    while index + 1 < points.count - 1, frame >= points[index + 1].frame { index += 1 }
                    let p = points[index], q = points[index + 1]
                    let at = time(p) + (time(q) - time(p)) * Double(frame - p.frame) / Double(q.frame - p.frame)
                    if at > ms { break }
                    out[frame] += current + (previous - current) * Float(max(0, min(1, (ms - at) * 48)))
                    frame += 1
                }
                previous = current
                lastMs = ms
            }
        }
        guard frame >= stop - Self.rate / 100 || (firstDeck && lastMs + 2 >= endA) else { throw Failure.length }
    }
}

/// Отдельный короткоживущий выход без очереди, пульта и публикации прослушивания.
@MainActor @Observable
final class TransitionClipSession {
    private(set) var loading = false
    private(set) var playing = false
    private(set) var failed = false
    private var serial = 0
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var node: AVAudioPlayerNode?
    @ObservationIgnored private var output: AVAudioEngine?

    static func file(_ ref: String) -> RenderStream.File? {
        DownloadStore.shared.singleOutputAuthorization(ref: ref) ??
            WaveCache.shared.renderFile(ref) ?? RecentCache.shared.renderFile(ref)
    }

    func stop() {
        serial &+= 1
        task?.cancel()
        task = nil
        node?.stop()
        output?.stop()
        node = nil
        output = nil
        loading = false
        playing = false
        failed = false
    }

    func start(_ next: BlendNext, a: BlendAnalysis, b: BlendAnalysis, valid: @escaping @MainActor () -> Bool) {
        stop()
        guard valid(), let first = Self.file(next.from), let second = Self.file(next.to) else { failed = true; return }
        let run = serial
        loading = true
        task = Task { [weak self] in
            let render = Task.detached(priority: .userInitiated) {
                let clip = try TransitionClip(next.plan, a: a, b: b)
                return try await clip.render(first, second)
            }
            do {
                let audio = try await withTaskCancellationHandler { try await render.value } onCancel: { render.cancel() }
                guard let self, serial == run else { return }
                guard valid(), Self.file(next.from) == first, Self.file(next.to) == second else { stop(); return }
                try play(audio, run: run)
                task = nil
            } catch {
                guard let self, serial == run else { return }
                stop()
                failed = true
            }
        }
    }

    private func play(_ samples: [SIMD2<Float>], run: Int) throws {
        guard let format = AVAudioFormat(standardFormatWithSampleRate: Double(TransitionClip.rate), channels: 2),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples.count)),
              let channels = buffer.floatChannelData else { throw TransitionClip.Failure.missing }
        buffer.frameLength = buffer.frameCapacity
        for i in samples.indices {
            channels[0][i] = samples[i].x
            channels[1][i] = samples[i].y
        }
        let engine = AVAudioEngine(), player = AVAudioPlayerNode()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        node = player
        output = engine
        try engine.start()
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, self.serial == run else { return }
                self.stop()
            }
        }
        player.play()
        loading = false
        playing = true
    }
}
