import Foundation

@MainActor
final class RenderDeck: BlendDeckControl {
    let slot: Int
    let file: RenderStream.File
    let voice: RenderVoice
    let quality: String
    private(set) var stream: RenderStream
    private weak var output: RenderOutput?
    private var gate = BlendRenderGate()
    private var positioning: Task<Void, Never>?
    private var revision = 0
    private(set) var epoch = 0
    private(set) var seeking = false
    private(set) var isPaused = true
    var duration: Double { Double(stream.end) / 48_000 }
    var ended: Bool { !seeking && stream.position.load(ordering: .acquiring) >= Double(stream.end) }
    var actualRate: Float { Float(stream.actualRate.load(ordering: .acquiring)) }
    var currentTime: Double {
        get { stream.position.load(ordering: .acquiring) / 48_000 }
        set { position(newValue) { _ in } }
    }
    var rate: Double {
        get { voice.rate.load(ordering: .relaxed) }
        set {
            guard newValue.isFinite, (0.25...4).contains(newValue) else { return }
            voice.rate.store(newValue, ordering: .releasing)
            voice.dsp.setSpeed(newValue)
        }
    }
    var preservesPitch: Bool {
        get { voice.preserve.load(ordering: .relaxed) }
        set { voice.preserve.store(newValue, ordering: .releasing) }
    }
    var fresh: Bool {
        let block = stream.lastBlock.load(ordering: .acquiring)
        return block > 0 && !seeking && !isPaused && !stream.failed.load(ordering: .acquiring)
            && BlendClock.now() - BlendClock.seconds(ticks: block) < 0.25
    }

    init(output: RenderOutput, slot: Int, file: RenderStream.File, stream: RenderStream,
         quality: String, leveler: Bool) {
        self.output = output
        self.slot = slot
        self.file = file
        self.stream = stream
        self.quality = quality
        voice = RenderVoice(leveler: leveler)
    }

    func outputConfirmed() -> Bool {
        guard fresh, !ended, stream.buffered >= 12_000, output?.engine.isRunning == true, output?.slots[slot] === self else { gate.reset(); return false }
        let tick = stream.lastBlock.load(ordering: .acquiring)
        return gate.accept(block: tick, age: BlendClock.now() - BlendClock.seconds(ticks: tick))
    }

    func play() {
        guard output?.slots[slot] === self else { return }
        isPaused = false
        gate.reset()
        if !seeking { voice.playing.store(true, ordering: .releasing) }
    }

    func pause() {
        isPaused = true
        voice.playing.store(false, ordering: .releasing)
        gate.reset()
    }

    func invalidate() {
        pause()
        revision &+= 1
        positioning?.cancel()
        stream.cancelled.store(true, ordering: .releasing)
        output = nil
    }

    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double) {
        voice.dsp.start(program, echoDelaySec: echoDelaySec)
    }

    func blendRamp(_ ramp: BlendRamp) { voice.dsp.ramp(ramp) }
    func blendShift(_ ratio: Double) { voice.dsp.setShift(ratio) }

    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        guard isPaused, output?.slots[slot] === self else { done(nil); return }
        if !seeking, abs(currentTime - sec) < 0.001, stream.buffered > 0 { done(0); return }
        position(sec, done: done)
    }

    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        position(sec, rolling: true, done: done)
    }

    func position(_ seconds: Double, rolling: Bool = false, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        guard output?.slots[slot] === self else { done(nil); return }
        positioning?.cancel()
        revision &+= 1
        let ticket = revision
        let started = BlendClock.now()
        seeking = true
        if !rolling { voice.playing.store(false, ordering: .releasing) }
        gate.reset()
        positioning = Task { [weak self, file] in
            let next = try? await RenderStream.prepare(file, seconds: seconds)
            guard let self, self.revision == ticket, let output = self.output,
                  output.slots[self.slot] === self else { done(nil); return }
            self.seeking = false
            if let next {
                self.stream.cancelled.store(true, ordering: .releasing)
                self.epoch &+= 1
                self.stream = next
                output.install(self)
            }
            self.voice.playing.store(!self.isPaused, ordering: .releasing)
            done(next == nil ? nil : BlendClock.now() - started)
        }
    }
}
