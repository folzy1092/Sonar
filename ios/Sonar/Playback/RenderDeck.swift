import Foundation

@MainActor
final class RenderDeck: BlendDeckControl {
    let slot: Int
    let file: RenderStream.File
    let voice: RenderVoice
    let quality: String
    private(set) var stream: RenderStream
    private weak var output: RenderOutput?
    private let isAuthorizationCurrent: @MainActor () -> Bool
    private var gate = BlendRenderGate()
    private var positioning: (rolling: Bool, task: Task<Void, Never>)?
    private var revision = 0
    private var rateRevision = 0
    private(set) var epoch = 0
    var seeking: Bool { positioning != nil }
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
            if newValue != voice.rate.load(ordering: .acquiring) { rateRevision &+= 1 }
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
         quality: String, leveler: Bool, isAuthorizationCurrent: (@MainActor () -> Bool)? = nil) {
        self.output = output
        self.slot = slot
        self.file = file
        self.stream = stream
        self.quality = quality
        self.isAuthorizationCurrent = isAuthorizationCurrent ?? { file.isCurrent() }
        voice = RenderVoice(leveler: leveler)
    }

    /// Never ask the file system from the realtime mixer callback.
    @discardableResult
    func validateAuthorization() -> Bool {
        guard isAuthorizationCurrent() else {
            pause()
            stream.failed.store(true, ordering: .releasing)
            stream.cancelled.store(true, ordering: .releasing)
            return false
        }
        return true
    }

    func outputConfirmed() -> Bool {
        guard validateAuthorization(), fresh, !ended, stream.buffered >= 12_000, output?.engine.isRunning == true, output?.slots[slot] === self else { gate.reset(); return false }
        let tick = stream.lastBlock.load(ordering: .acquiring)
        return gate.accept(block: tick, age: BlendClock.now() - BlendClock.seconds(ticks: tick))
    }

    func play() {
        guard output?.slots[slot] === self, validateAuthorization(),
              !stream.failed.load(ordering: .acquiring), !stream.cancelled.load(ordering: .acquiring) else { return }
        isPaused = false
        gate.reset()
        if !seeking { voice.playing.store(true, ordering: .releasing) }
    }

    func pause() {
        isPaused = true
        voice.playing.store(false, ordering: .releasing)
        gate.reset()
        // Пауза отзывает только коррекцию фазы. Продолжение сразу вернёт исходный
        // поток, даже если старый декодер ещё не ответил. Явная перемотка остаётся.
        if positioning?.rolling == true { cancelPositioning() }
    }

    private func cancelPositioning() {
        revision &+= 1
        positioning?.task.cancel()
        positioning = nil
    }

    func invalidate() {
        pause()
        cancelPositioning()
        stream.cancelled.store(true, ordering: .releasing)
        output = nil
    }

    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double) {
        voice.dsp.start(program, echoDelaySec: echoDelaySec)
    }

    func blendRamp(_ ramp: BlendRamp) { voice.dsp.ramp(ramp) }
    func blendShift(_ ratio: Double) { voice.dsp.setShift(ratio) }

    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        guard isPaused, output?.slots[slot] === self, validateAuthorization() else { done(nil); return }
        if !seeking, abs(currentTime - sec) < 0.001, stream.buffered > 0,
           !stream.failed.load(ordering: .acquiring) { done(0); return }
        position(sec, done: done)
    }

    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        // The controller must supply a live quiet-window permit for a rolling correction.
        done(nil)
    }

    func blendSeek(toSec sec: Double, ifStillQuiet: @escaping @MainActor @Sendable () -> Bool,
                   done: @escaping @MainActor @Sendable (Double?) -> Void) {
        position(sec, rolling: true, rollingPermit: ifStillQuiet, done: done)
    }

    private func canCommitRollingCorrection(_ permit: (@MainActor @Sendable () -> Bool)?) -> Bool {
        guard !isPaused, output?.engine.isRunning == true, let permit, permit() else { return false }
        let actual = stream.actualRate.load(ordering: .acquiring)
        let target = voice.rate.load(ordering: .acquiring)
        return Self.settledRollingRate(actual: actual, target: target)
    }

    static func settledRollingRate(actual: Double, target: Double) -> Bool {
        actual.isFinite && target.isFinite && (0.25...4).contains(actual) && actual == target
    }

    func position(_ seconds: Double, rolling: Bool = false,
                  rollingPermit: (@MainActor @Sendable () -> Bool)? = nil,
                  done: @escaping @MainActor @Sendable (Double?) -> Void) {
        guard output?.slots[slot] === self, validateAuthorization() else { done(nil); return }
        guard !rolling || (!seeking && !isPaused) else { done(nil); return }
        cancelPositioning()
        let ticket = revision
        let requestedRateRevision = rateRevision
        let started = BlendClock.now()
        if !rolling { voice.playing.store(false, ordering: .releasing) }
        gate.reset()
        let task = Task { [weak self, file] in
            guard !Task.isCancelled else { done(nil); return }
            let next = try? await RenderStream.prepare(file, seconds: seconds)
            guard !Task.isCancelled, let self, self.revision == ticket, let output = self.output,
                  output.slots[self.slot] === self else {
                next?.cancelled.store(true, ordering: .releasing); done(nil); return
            }
            self.positioning = nil
            guard self.validateAuthorization() else {
                next?.cancelled.store(true, ordering: .releasing); done(nil); return
            }
            // An accepted rolling seek constructs a fresh RenderStream (initial rate is
            // immediate at origin). Never reset an in-flight rate ramp or replace audible B.
            // Rejection preserves the old stream, cursor and trajectory; ordinary user seek
            // and paused cue remain explicitly separate.
            if rolling, (self.rateRevision != requestedRateRevision || !self.canCommitRollingCorrection(rollingPermit)) {
                next?.cancelled.store(true, ordering: .releasing)
                done(nil)
                return
            }
            let installed: Bool
            if let next, !next.failed.load(ordering: .acquiring), !next.cancelled.load(ordering: .acquiring) {
                if !rolling, self.stream.position.load(ordering: .acquiring) > Double(self.stream.origin) {
                    next.inheritRate(beforeInstall: self.stream.actualRate.load(ordering: .acquiring))
                }
                self.stream.cancelled.store(true, ordering: .releasing)
                self.epoch &+= 1
                self.stream = next
                output.install(self)
                installed = true
            } else {
                next?.cancelled.store(true, ordering: .releasing)
                installed = false
            }
            self.voice.playing.store(!self.isPaused, ordering: .releasing)
            done(installed ? BlendClock.now() - started : nil)
        }
        positioning = (rolling, task)
    }
}
