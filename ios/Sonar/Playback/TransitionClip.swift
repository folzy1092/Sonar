import AVFoundation
import Observation
import Synchronization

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
    /// Только в старом тракте возврат к цели отложен. Редактору нужны точки
    /// самого перехода, декодеру ещё и граница возврата после него.
    let returnPoint: Point?
    var playbackPoints: [Point] {
        guard let returnPoint else { return points }
        var path = points
        path.insert(returnPoint, at: path.count - 1)
        return path
    }
    let cue: Int
    let frames: Int
    let endA: Double

    init(_ plan: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis, directReturn: Bool = false) throws {
        try self.init(plan, curves: BlendMix.curvesFor(plan, nyquist: 12_000),
                      bpmA: a.bpm, bpmB: b.bpm, barA: BlendPlanner.barMs(a), barB: BlendPlanner.barMs(b), directReturn: directReturn)
    }

    init(_ plan: TransitionPlan, curves: BlendCurves, bpmA: Double, bpmB: Double, barA: Double, barB: Double,
         directReturn: Bool = false) throws {
        guard bpmA > 0, bpmB > 0, barA > 0, barB > 0, plan.inMs >= 0, plan.inAtBar >= 0,
              Double(plan.inAtBar) <= curves.endBar, (0...128).contains(curves.endBar) else { throw Failure.length }
        let gain = pow(10, plan.gainDb / 20)
        first = BlendDeckProgram(curves: curves, side: .a, gainMul: gain, map: .init(bar0: 0, ms0: plan.outMs, msPerBar: barA))
        second = BlendDeckProgram(curves: curves, side: .b, gainMul: gain, map: .init(bar0: Double(plan.inAtBar), ms0: plan.inMs, msPerBar: BlendTimeline.fileBarB(plan, barMs: barB)))
        endA = plan.endAMs
        // На iPhone скорость A не меняется до конца перехода. При Sync и
        // удвоении/делении темпа B работает в той же сетке, что и контроллер.
        let rateA = plan.tempoA / bpmA
        let rateB = (plan.sync ? plan.tempoA * plan.beatRatio : plan.tempoB) / bpmB
        let goal = plan.tempoB / bpmB
        guard [rateA, rateB, goal].allSatisfy({ $0.isFinite && $0 > 0 }) else { throw Failure.length }
        var bar = 0.0, seconds = 12.0, x = plan.outMs, y = plan.inMs
        let start = x - seconds * 1000 * rateA
        guard start >= 0, start.isFinite else { throw Failure.length }
        var path = [Point(frame: 0, firstMs: start, secondMs: y),
                    Point(frame: 12 * Self.rate, firstMs: x, secondMs: y)]
        while bar < curves.endBar {
            let next = min(bar + 1.0 / 64, curves.endBar)
            let dt = (next - bar) * 240 / plan.tempoA
            guard dt > 0, seconds + dt + 15 <= 150 else { throw Failure.length }
            x += dt * 1000 * rateA
            if bar >= Double(plan.inAtBar) { y += dt * 1000 * rateB }
            seconds += dt
            path.append(Point(frame: Int((seconds * Double(Self.rate)).rounded()), firstMs: x, secondMs: y))
            bar = next
        }
        guard path.indices.contains(1 + plan.inAtBar * 64) else { throw Failure.length }
        cue = path[1 + plan.inAtBar * 64].frame
        frames = path.last!.frame + 15 * Self.rate
        let delay = BlendRateReturn.returnDelay(held: rateB, target: goal, direct: directReturn)
        returnPoint = delay > 0 ? Point(frame: path.last!.frame + Int(delay * Double(Self.rate)), firstMs: x,
                                         secondMs: y + delay * 1000 * rateB) : nil
        let tail = (delay * rateB + (15 - delay) * goal) * 1000
        path.append(Point(frame: frames, firstMs: x, secondMs: y + tail))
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
        let points = firstDeck ? self.points : playbackPoints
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

/// Единственный читатель — аудиопоток. На нём нет декодирования, выделения памяти или ожидания.
final class ClipComparison: @unchecked Sendable {
    private let first: [SIMD2<Float>]
    private let second: [SIMD2<Float>]
    let hasAlternative: Bool
    let selected = Atomic<Int>(0)
    let finished = Atomic<Bool>(false)
    private var cursor = 0
    private var mix: Float = 0
    private let gainA: Float
    private let gainB: Float

    init(_ first: [SIMD2<Float>], _ second: [SIMD2<Float>]? = nil) throws {
        func level(_ data: [SIMD2<Float>]) throws -> (Double, Double) {
            var sum = 0.0, peak = 0.0
            for s in data {
                sum += Double(s.x) * Double(s.x) + Double(s.y) * Double(s.y)
                peak = max(peak, Double(abs(s.x)), Double(abs(s.y)))
            }
            let rms = sqrt(sum / (2 * Double(data.count)))
            guard rms.isFinite, rms > 1e-6 else { throw TransitionClip.Failure.silence }
            return (rms, peak)
        }
        let a = try level(first)
        let b = try second.map(level) ?? a
        let target = min(a.0, b.0, a.0 * 0.9 / a.1, b.0 * 0.9 / b.1)
        gainA = Float(target / a.0)
        gainB = Float(target / b.0)
        self.first = first
        self.second = second ?? first
        hasAlternative = second != nil
    }

    func read(_ left: UnsafeMutablePointer<Float>, _ right: UnsafeMutablePointer<Float>, count: Int) {
        let goal: Float = selected.load(ordering: .acquiring) == 1 ? 1 : 0
        let frames = goal == 1 ? second.count : first.count
        if cursor == 0 { mix = goal }
        for i in 0..<count {
            guard cursor < frames else {
                left[i] = 0
                right[i] = 0
                continue
            }
            mix += min(1 / 288, max(-1 / 288, goal - mix))
            let fade = min(1, Float(frames - 1 - cursor) / 192)
            let a = cursor < first.count ? first[cursor] : .zero
            let b = cursor < second.count ? second[cursor] : .zero
            let sample = a * (gainA * (1 - mix)) + b * (gainB * mix)
            left[i] = sample.x * fade
            right[i] = sample.y * fade
            cursor += 1
        }
        if cursor >= frames { finished.store(true, ordering: .releasing) }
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
    private(set) var selected = -1
    private(set) var unavailable: TransitionPlan?
    @ObservationIgnored private var comparison: ClipComparison?
    @ObservationIgnored private var output: AVAudioEngine?

    static func file(_ ref: String) -> RenderStream.File? {
        DownloadStore.shared.singleOutputAuthorization(ref: ref) ??
            WaveCache.shared.renderFile(ref) ?? RecentCache.shared.renderFile(ref)
    }

    func stop() {
        serial &+= 1
        task?.cancel()
        task = nil
        output?.stop()
        selected = -1
        comparison = nil
        output = nil
        loading = false
        playing = false
        failed = false
    }

    func start(_ next: BlendNext, alternate: TransitionPlan?, index: Int, a: BlendAnalysis, b: BlendAnalysis, directReturn: Bool = false, valid: @escaping @MainActor () -> Bool) {
        start(from: next.from, to: next.to, index: index, volume: 1, alternate: alternate,
              clip: { try TransitionClip($0 ?? next.plan, a: a, b: b, directReturn: directReturn) }, valid: valid)
    }

    func start(from: String, to: String, index: Int = 0, volume: Float, alternate: TransitionPlan? = nil,
               clip: @escaping @Sendable (TransitionPlan?) throws -> TransitionClip,
               valid: @escaping @MainActor () -> Bool) {
        stop()
        guard valid(), volume > 0, volume <= 1, let first = Self.file(from), let second = Self.file(to) else { failed = true; return }
        if alternate != nil { unavailable = nil }
        let run = serial
        selected = index
        loading = true
        task = Task { [weak self] in
            let render = Task.detached(priority: .userInitiated) {
                let data = try await clip(nil).render(first, second)
                guard let alternate else { return try ClipComparison(data) }
                try Task.checkCancellation()
                do {
                    let other = try clip(alternate)
                    return try await ClipComparison(data, other.render(first, second))
                } catch {
                    try Task.checkCancellation()
                    return try ClipComparison(data)
                }
            }
            do {
                let audio = try await withTaskCancellationHandler { try await render.value } onCancel: { render.cancel() }
                guard let self, serial == run else { return }
                guard valid(), Self.file(from) == first, Self.file(to) == second else { stop(); return }
                if let alternate, !audio.hasAlternative {
                    unavailable = alternate
                    if selected == 1 { stop(); failed = true; return }
                }
                try play(audio, volume: volume)
                var ticks = 0
                while !audio.finished.load(ordering: .acquiring) {
                    try await Task.sleep(for: .milliseconds(50))
                    guard serial == run else { return }
                    guard valid(), output?.isRunning == true else { stop(); return }
                    ticks += 1
                    if ticks % 10 == 0, !first.isCurrent() || !second.isCurrent() { stop(); return }
                }
                try await Task.sleep(for: .milliseconds(80))
                if serial == run { stop() }
            } catch {
                guard let self, serial == run else { return }
                stop()
                failed = true
            }
        }
    }

    func choose(_ index: Int) {
        if index == selected { stop(); return }
        selected = index
        comparison?.selected.store(index, ordering: .releasing)
    }

    static func makeEngine(_ audio: ClipComparison) throws -> AVAudioEngine {
        guard let format = AVAudioFormat(standardFormatWithSampleRate: Double(TransitionClip.rate), channels: 2)
        else { throw TransitionClip.Failure.missing }
        let engine = AVAudioEngine()
        let source = AVAudioSourceNode(format: format) { _, _, n, list in
            let buffers = UnsafeMutableAudioBufferListPointer(list)
            guard buffers.count == 2, let left = buffers[0].mData, let right = buffers[1].mData else { return kAudio_ParamError }
            audio.read(left.assumingMemoryBound(to: Float.self), right.assumingMemoryBound(to: Float.self), count: Int(n))
            return noErr
        }
        engine.attach(source)
        engine.connect(source, to: engine.mainMixerNode, format: format)
        return engine
    }

    private func play(_ audio: ClipComparison, volume: Float) throws {
        let engine = try Self.makeEngine(audio)
        engine.mainMixerNode.outputVolume = volume
        audio.selected.store(selected, ordering: .releasing)
        comparison = audio
        output = engine
        try engine.start()
        loading = false
        playing = true
    }
}
