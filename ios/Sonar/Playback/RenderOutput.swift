import AVFoundation
import Synchronization

/// DSP живёт до окончательного снятия конкретной деки. На seek меняется
/// источник кадров, а не аудиограф или программа сведения.
final class RenderVoice: @unchecked Sendable {
    static let quantum = 4096
    let dsp = BlendDeckDSP()
    let playing = Atomic(false)
    let rate = Atomic<Double>(1)
    let preserve = Atomic(true)
    let gain = Atomic<Float>(1)
    private let envelope = Atomic<Int>(0)
    private var length = 0
    private var elapsed = 0
    private var gainAtCancel: Float = 1
    private var lastGain: Float = 1
    private var previousSample = SIMD2<Float>(repeating: 0)
    private var boundary = SIMD2<Float>(repeating: 0)
    private var boundaryFrames = 0
    private var streamIdentity: ObjectIdentifier?
    private var lastRatePath: RenderStream.RatePath?
    let faded = Atomic(false)
    func finishFadeIn() { envelope.store(Int.max, ordering: .releasing) }
    func fadeIn(frames: Int) { envelope.store(max(1, frames), ordering: .releasing) }
    func fadeOut(frames: Int) { envelope.store(-max(1, frames), ordering: .releasing) }

    /// Меняет цель только с управляющего потока. Повтор команды не пишет в
    /// атомик и не берёт блокировку монитора DSP, в том числе для 1 → 1.
    @MainActor
    func requestRate(_ target: Double) -> Bool {
        guard (0.25...4).contains(target), target != rate.load(ordering: .acquiring) else { return false }
        rate.store(target, ordering: .releasing)
        dsp.setSpeed(target)
        return true
    }

    private let context: TapContext
    private let scratch: AVAudioPCMBuffer

    init(leveler: Bool, params: AudioTapParams = AudioTap.params) {
        let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2)!
        scratch = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(Self.quantum))!
        scratch.frameLength = scratch.frameCapacity
        context = TapContext(params: params, leveler: leveler, blend: dsp)
        context.prepare(format: format.streamDescription.pointee, maxFrames: Self.quantum)
    }

    deinit { context.unprepare() }

    func add(_ stream: RenderStream, _ l: UnsafeMutablePointer<Float>, _ r: UnsafeMutablePointer<Float>, _ count: Int) {
        guard playing.load(ordering: .acquiring), !stream.failed.load(ordering: .acquiring) else { return }
        let planes = scratch.floatChannelData!
        let start = Int64(stream.position.load(ordering: .relaxed))
        let continued = stream.continueRate(lastRatePath)
        let n = stream.render(planes[0], planes[1], count: count, target: rate.load(ordering: .relaxed),
                              preserve: preserve.load(ordering: .relaxed))
        if n < count { stream.lastBlock.store(0, ordering: .releasing) }
        guard n > 0 else { return }
        lastRatePath = stream.ratePath
        let mediaLength = Int64(stream.position.load(ordering: .relaxed)) - start
        let range = CMTimeRange(start: CMTime(value: start, timescale: 48_000),
                                duration: CMTime(value: mediaLength, timescale: 48_000))
        guard context.process(scratch.mutableAudioBufferList, frames: n, range: range) else {
            stream.failed.store(true, ordering: .releasing)
            return
        }
        let volume = gain.load(ordering: .relaxed)
        let requested = envelope.load(ordering: .acquiring)
        if requested != length {
            gainAtCancel = lastGain
            elapsed = 0
            length = requested
        }
        if continued || streamIdentity != ObjectIdentifier(stream) {
            if streamIdentity != nil {
                boundary = previousSample
                boundaryFrames = 240
            }
            streamIdentity = ObjectIdentifier(stream)
        }
        for i in 0..<n {
            if length == Int.max {
                elapsed = min(480, elapsed + 1)
                lastGain = gainAtCancel + (1 - gainAtCancel) * Float(elapsed) / 480
            } else if length != 0 {
                if elapsed < abs(length) {
                    let phase = Float(elapsed) / Float(abs(length)) * (.pi / 2)
                    lastGain = length > 0 ? sin(phase) : cos(phase)
                    elapsed += 1
                } else { lastGain = length > 0 ? 1 : 0 }
            }
            // Сглаживаем смену источника до применения текущей громкости. Иначе
            // после mute начало нового потока воспроизводит старый отсчёт ещё 5 мс.
            var sample = SIMD2(planes[0][i], planes[1][i])
            if boundaryFrames > 0 {
                sample += (boundary - sample) * (Float(boundaryFrames) / 240)
                boundaryFrames -= 1
            }
            previousSample = sample
            sample *= volume * lastGain
            l[i] += sample.x
            r[i] += sample.y
        }
        if length < 0 && elapsed >= -length { faded.store(true, ordering: .releasing) }
        if n == count { stream.lastBlock.store(mach_absolute_time(), ordering: .releasing) }
    }
}

final class RenderBus: @unchecked Sendable {
    final class Input: Sendable {
        let voice: RenderVoice
        let stream: RenderStream
        init(_ voice: RenderVoice, _ stream: RenderStream) { self.voice = voice; self.stream = stream }
    }

    /// Публикация на главном акторе. Пока callback читает указатели, старые
    /// пары остаются в retired. Последний release всегда вне аудиопотока.
    private final class Slot: @unchecked Sendable {
        let pointer = Atomic<UnsafeRawPointer?>(nil)
        @MainActor var current: Input?
        @MainActor var retired: [Input] = []
        @MainActor func replace(_ input: Input?) {
            if let current { retired.append(current) }
            current = input
            pointer.store(input.map { UnsafeRawPointer(Unmanaged.passUnretained($0).toOpaque()) }, ordering: .sequentiallyConsistent)
        }
        func read() -> Input? {
            guard let p = pointer.load(ordering: .sequentiallyConsistent) else { return nil }
            return Unmanaged<Input>.fromOpaque(p).takeUnretainedValue()
        }
    }

    private let slots = [Slot(), Slot()]
    private let readers = Atomic<Int>(0)
    let frames = Atomic<Int>(0)
    let peakLeft = Atomic<Float>(0)
    let peakRight = Atomic<Float>(0)
    let enabled = Atomic(false)

    @MainActor func install(_ input: Input?, at slot: Int) {
        slots[slot].replace(input)
        collect()
    }

    @MainActor func collect() {
        if readers.load(ordering: .sequentiallyConsistent) == 0 {
            for slot in slots where !slot.retired.isEmpty { slot.retired.removeAll() }
        }
    }

    func render(_ list: UnsafeMutablePointer<AudioBufferList>, frames count: Int) -> OSStatus {
        let buffers = UnsafeMutableAudioBufferListPointer(list)
        guard buffers.count == 2, buffers[0].mNumberChannels == 1, buffers[1].mNumberChannels == 1,
              Int(buffers[0].mDataByteSize) >= count * 4, Int(buffers[1].mDataByteSize) >= count * 4,
              let l = buffers[0].mData?.assumingMemoryBound(to: Float.self),
              let r = buffers[1].mData?.assumingMemoryBound(to: Float.self) else { return kAudio_ParamError }
        l.update(repeating: 0, count: count)
        r.update(repeating: 0, count: count)
        guard enabled.load(ordering: .acquiring) else { return noErr }
        readers.wrappingAdd(1, ordering: .sequentiallyConsistent)
        mix(l, r, count)
        readers.wrappingSubtract(1, ordering: .sequentiallyConsistent)
        return noErr
    }

    @inline(never)
    private func mix(_ l: UnsafeMutablePointer<Float>, _ r: UnsafeMutablePointer<Float>, _ count: Int) {
        for slot in slots {
            guard let input = slot.read() else { continue }
            var offset = 0
            while offset < count {
                let n = min(count - offset, RenderVoice.quantum)
                input.voice.add(input.stream, l + offset, r + offset, n)
                offset += n
            }
        }
        var pl: Float = 0, pr: Float = 0
        for i in 0..<count {
            let (x, y) = StereoPeakLimiter.frame(l[i].isFinite ? l[i] : 0, r[i].isFinite ? r[i] : 0)
            l[i] = x
            r[i] = y
            pl = max(pl, abs(x))
            pr = max(pr, abs(y))
        }
        peakLeft.store(pl, ordering: .relaxed)
        peakRight.store(pr, ordering: .relaxed)
        frames.wrappingAdd(count, ordering: .releasing)
    }

    func source(format: AVAudioFormat) -> AVAudioSourceNode {
        AVAudioSourceNode(format: format) { [self] _, _, n, list in render(list, frames: Int(n)) }
    }
}

@MainActor
final class RenderOutput {
    enum Action { case pause, suspend, restart, keep }
    static func routeAction(removed: Bool, wasPrivate: Bool, speaker: Bool, interrupted: Bool,
                            allowed: Bool, playing: Bool, running: Bool) -> Action {
        // Даже во время звонка потеря наушников отменяет автозапуск после shouldResume.
        if removed || (wasPrivate && speaker) || !allowed { return .pause }
        if interrupted { return .suspend }
        return playing && !running ? .restart : .keep
    }

    let bus = RenderBus()
    let engine = AVAudioEngine()
    private(set) var slots: [RenderDeck?] = [nil, nil]
    /// Control-side observer; only actual occupied slots convey cache ownership.
    var onOwnedFilesChanged: (@MainActor ([RenderStream.File]) -> Void)? {
        didSet { notifyOwnedFiles() }
    }
    private func notifyOwnedFiles() { onOwnedFilesChanged?(slots.compactMap { $0?.file }) }

    init() {
        let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2)!
        let node = bus.source(format: format)
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
    }

    func install(_ deck: RenderDeck) {
        let slot = deck.slot
        let ownerChanged = slots[slot] !== deck
        // Replace atomically on the owner side. Don't transiently release a pin
        // when replacing the same ref in the same slot (seek keeps the owner).
        if let old = slots[slot], old !== deck { old.invalidate() }
        slots[slot] = deck
        bus.install(.init(deck.voice, deck.stream), at: slot)
        if ownerChanged { notifyOwnedFiles() }
    }

    func release(_ deck: RenderDeck) {
        guard slots[deck.slot] === deck else { return }
        deck.invalidate()
        slots[deck.slot] = nil
        bus.install(nil, at: deck.slot)
        notifyOwnedFiles()
    }

    /// The active B keeps its source and fades to unity in 480 frames. A is
    /// removed by exact slot identity before pause/resume can replay the old tail.
    func cancelPlainTail(_ tail: RenderDeck, keeping active: RenderDeck) {
        guard tail !== active, slots[active.slot] === active, slots[tail.slot] === tail else { return }
        active.voice.finishFadeIn()
        release(tail)
    }

    func start() throws {
        if !engine.isRunning { try engine.start() }
        bus.enabled.store(true, ordering: .releasing)
    }

    func pause() {
        bus.enabled.store(false, ordering: .releasing)
        engine.pause()
    }

    func stop() {
        bus.enabled.store(false, ordering: .releasing)
        engine.stop()
        for case let deck? in slots { release(deck) }
    }
}
