import Foundation
import XCTest
@testable import Sonar

// Контроллер сведения на iPhone (docs/BLEND.md §6, §13, §14) — порт `controller.test.ts`, менять — в обоих местах:
// преролл и тихий старт B, A текущий до промоута, промоут без `load()`, пауза, «Следующий», ошибка B, откат при
// поздней загрузке, фаза сходится, выключение не рвёт идущий переход, «Другой момент», «К переходу».

final class RollingCorrectionQuietTests: XCTestCase {
    @MainActor func testDelayedCorrectionNeedsQuietPlanActualAndDestinationAndNoInteriorPeak() {
        var c = BlendCurves(a: [:], b: [.gain: [
            .init(bar: 0, v: 0, shape: .lin), .init(bar: 2, v: 0.05, shape: .lin),
            .init(bar: 3, v: 0.3, shape: .lin), .init(bar: 4, v: 0.05, shape: .lin),
            .init(bar: 8, v: 1, shape: .lin)
        ]], promoteBar: 8, endBar: 8, echoDelaySec: 0, rest: BlendMix.restValues(nyquist: 24_000))
        func allowed(_ a: Double, _ b: Double, _ dest: Double) -> Bool {
            BlendController.rollingCorrectionQuiet(curves: c, aBar: a, bBar: b, destinationBar: dest,
                                                   aMsPerBar: 2000, bMsPerBar: 2000)
        }
        XCTAssertTrue(allowed(1, 1, 1)) // early completion
        XCTAssertFalse(allowed(3, 1, 1)) // delayed A program now audible
        XCTAssertFalse(allowed(1, 3, 1)) // actual B source is already audible
        XCTAssertFalse(allowed(1, 1, 3)) // new source position would be audible
        XCTAssertFalse(allowed(7.8, 1, 1)) // handoff fence
        XCTAssertFalse(allowed(.nan, 1, 1))
        c.b[.gain] = [.init(bar: 0, v: 0, shape: .lin), .init(bar: 1, v: 0.25, shape: .lin),
                      .init(bar: 1.1, v: 0, shape: .lin), .init(bar: 2, v: 0, shape: .lin)]
        XCTAssertFalse(allowed(1, 1, 1)) // endpoints alone would miss the peak
        c.b[.gain] = [.init(bar: 0.6, v: 0.08, shape: .lin), .init(bar: 1.4, v: 0.08, shape: .eq)]
        XCTAssertFalse(allowed(1, 1, 1)) // equal-power interior > 0.1, both endpoints quiet
    }
}

private let step = 0.05

private extension Double {
    /// −1 / 0 / 1 с порогом: «ровно база» не считается ни плюсом, ни минусом.
    func signum(eps: Double) -> Double {
        abs(self) <= eps ? 0 : (self > 0 ? 1 : -1)
    }
}

private struct Timeout: Error {}

@MainActor
private final class FakeTimer: BlendTimer {
    private let onCancel: @MainActor () -> Void

    init(_ onCancel: @escaping @MainActor () -> Void) {
        self.onCancel = onCancel
    }

    func cancel() {
        onCancel()
    }
}

/// Дек с ручками сведения: время файла идёт только при игре, кривые — по времени файла, рампы — всегда.
@MainActor
private final class FakeDeck: BlendDeckControl {
    /// Перемотка как у AVPlayer: время стоит столько секунд после записи (0 — мгновенная, как раньше).
    var seekFreezeSec = 0.0
    /// `blendSeek` / `blendCue` применяются через столько секунд по часам дека (0 — сразу, `done` в том же вызове).
    var seekLatencySec = 0.0
    var cueLatencySec = 0.0
    /// После `play()` время файла стоит столько секунд.
    var startDelaySec = 0.0
    /// Дек идёт чуть быстрее или медленнее заказанной скорости (дрейф, который держит регулятор).
    var speedError = 1.0
    /// `blendCue` сразу отвечает «не вышел» (в том же вызове).
    var cueFails = false
    /// The media clock may advance without a renderer reporting PCM.
    var suppressOutput = false
    private var renderedThisTick = false
    private(set) var nonemptyPrograms = 0
    private(set) var seeks = 0
    private var time = 0.0
    private var frozen = 0.0
    private var startWait = 0.0
    /// Часы дека, с (идут в `tick`, пока дек жив).
    private(set) var clock = 0.0
    private var pending: (due: Double, target: Double, latency: Double, dip: Bool, done: @MainActor @Sendable (Double?) -> Void)?
    var currentTime: Double {
        get { time }
        set {
            // новая перемотка отменяет идущую, как в AVPlayer
            cancelPending()
            time = newValue
            seeks += 1
            frozen = seekFreezeSec
        }
    }
    var rate = 1.0 {
        didSet { rateWrites += 1 }
    }
    /// Сколько раз скорость писали (в том числе тем же значением).
    private(set) var rateWrites = 0
    /// Цели перемоток через `blendSeek` (с провалом громкости), с.
    private(set) var seekTargets: [Double] = []
    /// Усиление дека в момент запроса каждой такой перемотки.
    private(set) var seekGains: [Double] = []
    /// Цели заранее поставленных `blendCue`, с.
    private(set) var cueTargets: [Double] = []
    private var lastCueCallback: (@MainActor @Sendable (Double?) -> Void)?

    /// Model a completion already queued by AVPlayer when the slot is retired.
    func deliverStaleCueSuccess() { lastCueCallback?(0) }
    /// Идёт провал громкости перед перемоткой (до её конца дек молчит).
    private(set) var dipped = false
    var preservesPitch = true
    private(set) var isPaused = true
    private(set) var shift = 1.0
    private(set) var ramps: [BlendRamp] = []
    private var automation = BlendDeckAutomation()

    var gain: Double { automation.current.gain }

    func outputConfirmed() -> Bool { renderedThisTick && !suppressOutput && !isPaused }

    func play() {
        if isPaused { startWait = startDelaySec }
        renderedThisTick = false
        isPaused = false
    }

    func pause() { isPaused = true; renderedThisTick = false }

    /// Сдвинуть время файла без перемотки (дрейф): не считается перемоткой.
    func nudge(_ sec: Double) { time += sec }
    /// Остановить время файла на `sec` (как буферизация).
    func stall(_ sec: Double) { frozen = sec }

    private(set) var neutralProgramWrites = 0
    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double) {
        if program != nil { nonemptyPrograms += 1 } else { neutralProgramWrites += 1 }
        automation.start(program)
        // как `BlendDeckDSP`: новая программа сразу со своего значения, B не хлопает на старте
        _ = automation.step(ms: currentTime * 1000, dt: 0)
    }

    func blendRamp(_ ramp: BlendRamp) {
        ramps.append(ramp)
        automation.enqueue(ramp)
    }

    func blendShift(_ ratio: Double) { shift = ratio }

    private(set) var rollingPermit: (@MainActor @Sendable () -> Bool)?
    func blendSeek(toSec sec: Double, ifStillQuiet: @escaping @MainActor @Sendable () -> Bool,
                   done: @escaping @MainActor @Sendable (Double?) -> Void) {
        rollingPermit = ifStillQuiet // Inspect the exact controller closure; emulate legacy seek as before.
        blendSeek(toSec: sec, done: done)
    }

    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        seekTargets.append(sec)
        seekGains.append(gain)
        if seekLatencySec <= 0 {
            currentTime = sec
            done(0)
            return
        }
        cancelPending()
        seeks += 1
        dipped = true
        pending = (clock + seekLatencySec, sec, seekLatencySec, true, done)
    }

    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        cueTargets.append(sec)
        lastCueCallback = done
        if cueFails {
            done(nil)
            return
        }
        if cueLatencySec <= 0 {
            time = sec
            done(0)
            return
        }
        cancelPending()
        pending = (clock + cueLatencySec, sec, cueLatencySec, false, done)
    }

    private func cancelPending() {
        guard let p = pending else { return }
        pending = nil
        dipped = false
        p.done(nil)
    }

    func tick(_ dt: Double) {
        clock += dt
        renderedThisTick = false
        if let p = pending, clock >= p.due - 1e-9 {
            pending = nil
            dipped = false
            time = p.target
            p.done(p.latency)
        } else if pending != nil {
            // перемотка идёт — время стоит
        } else if frozen > 0 {
            frozen = max(0, frozen - dt)
        } else if !isPaused {
            // Учитываем сыгранную часть первого тика при неполной задержке запуска.
            let playing = max(0, dt - startWait)
            startWait = max(0, startWait - dt)
            if playing > 1e-9 {
                time += playing * rate * speedError
                renderedThisTick = true
            }
        }
        _ = automation.step(ms: currentTime * 1000, dt: dt)
    }
}

/// Плеер и часы вокруг контроллера: A играет трек `a`, следующий — `b`.
@MainActor
private final class Rig: BlendHost {
    struct Setup {
        var type = BlendType.bass
        var timing = BlendTiming.auto
        var cutSec = 16.0
        var lengthSec = 10.0
        var tempoTarget: BlendFixedTempoTarget? = nil
        var loadDelaySec = 0.0
        var bpmA = 128.0
        var bpmB = 128.0
        /// Громкость B, LUFS (у A −10): разница даёт поправку громкости B.
        var loudB = -10.0
        /// Тональность B (у A — 0): другая даёт сдвиг тона, который снимается после перехода.
        var keyB = 0
        /// Как у AVPlayer на сетевом треке: перемотка и cue B идут 0,4 с (0 — мгновенно, как раньше); старт — `startDelaySec` ниже.
        var seekLatencySec = 0.0
        var cueLatencySec = 0.0
        /// По умолчанию — стартовая оценка контроллера (`BlendController.playLeadSec`, см. `testRigStartDelayMatchesLead`):
        /// B уходит ровно на сетку. Литерал, потому что `Setup` не на главном акторе.
        var startDelaySec = 0.25
        /// `blendCue` сразу отвечает nil.
        var cueFails = false
        /// B идёт чуть быстрее заказанного: 1,02 — на 2 % (дрейф для регулятора).
        var speedError = 1.0
    }

    let setup: Setup
    var analyses: [String: BlendAnalysis]
    let deckA = FakeDeck()
    private(set) var loaded: [FakeDeck] = []
    private(set) var held: [Bool] = []
    var refusePromotion = false
    private(set) var promotionAttempts = 0
    private(set) var loads = 0
    private(set) var loadCancellations = 0
    private(set) var lastLoadReply: (() -> Void)?
    /// Сколько раз контроллер позвал журнал перехода (по разу за тик).
    private(set) var traces = 0
    /// Строки журнала контроллера (перемотки, остановки).
    private(set) var notes: [String] = []
    private(set) var promoted: [(deck: FakeDeck, listenedMs: Double)] = []
    private(set) var released: [FakeDeck] = []
    var deferReleaseReset = false // host will reset only when the old native output has actually stopped
    private(set) var plainNext: [FakeDeck] = []
    /// События перехода (`blendEvent`): имя, поля и ID перехода на момент события.
    private(set) var events: [(name: String, extra: String, id: String)] = []
    /// Имена событий и отпускания деков (`release:A` / `release:B`) в том порядке, в каком они пришли.
    private(set) var timeline: [String] = []
    var enabled = true
    /// Сведение отключено дистанционно (`RemoteFlags`): `BlendHost.blendDisabledRemotely`.
    var remotelyOff = false
    var nextRef = "b"
    var manualScope: BlendManualScope?
    /// Правка настроек поверх `setup` (сменили настройку на ходу).
    var editSettings: ((inout BlendSettings) -> Void)?
    /// Вокал трека по тексту (`BlendHost.vocals`) и сколько раз его спросили.
    var vocalSnapshot: BlendVocalSnapshot?
    var vocalB: BlendVocalSnapshot?
    private(set) var vocalQueries: [(ref: String, durationMs: Double)] = []
    /// Сколько раз контроллер брал анализ A — столько раз собирал план.
    private(set) var analysisOfA = 0
    private(set) var ctl: BlendController!
    private var ticks = 0
    private var timers: [Int: (at: Double, run: @MainActor () -> Void)] = [:]
    private var timerSeq = 0
    private(set) var currentDeck: FakeDeck

    init(_ setup: Setup = Setup()) {
        self.setup = setup
        analyses = [
            "a": BlendFixtures.track("a", bpm: setup.bpmA),
            "b": BlendFixtures.track("b", bpm: setup.bpmB, key: setup.keyB, loudness: setup.loudB),
        ]
        currentDeck = deckA
        deckA.play()
        ctl = BlendController(host: self)
    }

    var durMs: Double { analyses["a"]?.durationMs ?? 0 }
    var deckB: FakeDeck? { loaded.first }
    var bPlaying: Bool { deckB.map { !$0.isPaused } ?? false }

    // MARK: BlendHost

    func now() -> Double { Double(ticks) * step }

    func after(_ sec: Double, _ run: @escaping @MainActor () -> Void) -> BlendTimer {
        timerSeq += 1
        let id = timerSeq
        timers[id] = (now() + sec, run)
        return FakeTimer { [weak self] in self?.timers[id] = nil }
    }

    func settings() -> BlendSettings {
        var s = BlendSettings.defaults
        s.type = setup.type
        s.timing = setup.timing
        s.cutSec = setup.cutSec
        s.lengthSec = setup.lengthSec
        editSettings?(&s)
        return s
    }

    func analysisVersion(_ ref: String) -> Int? { analyses[ref]?.version }

    func upgrade(_ ref: String) {
        guard var a = analyses[ref] else { return }
        a.version = 2
        a.bars.kicks = a.bars.low.map { _ in 0x1111 }
        analyses[ref] = a
    }

    func analysis(_ ref: String) -> BlendAnalysis? {
        if ref == "a" { analysisOfA += 1 }
        return analyses[ref]
    }

    func vocals(_ ref: String, durationMs: Double) -> BlendVocalSnapshot? {
        vocalQueries.append((ref, durationMs))
        return ref == "b" ? vocalB : vocalSnapshot
    }
    var soundB = BlendSound.none
    func sound(_ ref: String) -> BlendSound { ref == "b" ? soundB : .none }

    func load(_ ref: String, startSec: Double, done: @escaping @MainActor ((any BlendDeckControl)?) -> Void) -> (@MainActor () -> Void)? {
        loads += 1
        let deck = FakeDeck()
        deck.seekLatencySec = setup.seekLatencySec
        deck.cueLatencySec = setup.cueLatencySec
        deck.startDelaySec = setup.startDelaySec
        deck.speedError = setup.speedError
        deck.cueFails = setup.cueFails
        deck.currentTime = startSec
        loaded.append(deck)
        lastLoadReply = { done(deck) }
        let timer = after(setup.loadDelaySec) { done(deck) }
        return { [weak self] in
            self?.loadCancellations += 1
            timer.cancel()
        }
    }

    func promote(_ deck: any BlendDeckControl, listenedMs: Double, accepted: () -> Void) {
        promotionAttempts += 1
        guard !refusePromotion else { return }
        accepted()
        promoted.append((deck as! FakeDeck, listenedMs))
    }

    func release(_ deck: any BlendDeckControl) {
        let d = deck as! FakeDeck
        if !deferReleaseReset { d.pause(); d.blendStart(nil, echoDelaySec: 0) }
        released.append(d)
        timeline.append(d === deckA ? "release:A" : "release:B")
    }

    func preparePlainNext(_ deck: any BlendDeckControl) {
        let d = deck as! FakeDeck
        d.pause()
        d.currentTime = 0
        plainNext.append(d)
    }

    func hold(_ on: Bool) { held.append(on) }

    func trace() { traces += 1 }

    func blendNote(_ text: String) { notes.append(text) }

    func blendDisabledRemotely() -> Bool { remotelyOff }

    func blendEvent(_ name: String, _ extra: String) {
        events.append((name, extra, ctl.traceId))
        timeline.append(name)
    }

    /// Поля события: `op=0 deck=B ms=120` → `["op": "0", "deck": "B", "ms": "120"]`.
    static func fields(_ extra: String) -> [String: String] {
        var out: [String: String] = [:]
        for part in extra.split(separator: " ") {
            let kv = part.split(separator: "=", maxSplits: 1)
            if kv.count == 2 { out[String(kv[0])] = String(kv[1]) }
        }
        return out
    }

    func stalls(deck: String) -> [(name: String, extra: String, id: String)] {
        events.filter { $0.name == "DECK_STALL" && Self.fields($0.extra)["deck"] == deck }
    }

    // MARK: ход времени

    @discardableResult
    func consider() -> Bool {
        ctl.consider(BlendConsider(
            a: "a", b: nextRef, deckA: deckA, posMs: deckA.currentTime * 1000, durMs: durMs,
            enabled: enabled, rateA: 1, linkedA: false, tempoTarget: setup.tempoTarget, manualScope: manualScope
        ))
    }

    /// Как плеер: шаг времени, тик текущего трека → `consider`, пока A текущий; потом таймеры контроллера.
    /// `player: false` — только часы и таймеры (как `vi.advanceTimersByTimeAsync` на ПК).
    func advance(_ sec: Double, player: Bool = true) {
        for _ in 0 ..< Int((sec / step).rounded()) {
            ticks += 1
            for deck in [deckA] + loaded { deck.tick(step) }
            if player && currentDeck === deckA { consider() }
            fireTimers()
            if let last = promoted.last { currentDeck = last.deck }
        }
    }

    func until(maxSec: Double = 60, _ done: () -> Bool) throws {
        var t = 0.0
        while !done() {
            if t > maxSec { throw Timeout() }
            advance(step)
            t += step
        }
    }

    /// B уже играет (`play()` был), но время файла ещё стоит (задержка старта): ждём первого роста. К этому тику
    /// контроллер уже промерил фазу и разрешил слежение за ней — дальше тест может сдвигать B.
    func untilRolling(_ deck: FakeDeck) throws {
        let pos = deck.currentTime
        try until(maxSec: 5) { deck.currentTime > pos + 0.001 }
    }

    /// Встать на середину A, дождаться плана и промотать A к самому прероллу.
    func toPreroll() throws {
        deckA.currentTime = 60
        advance(step)
        guard ctl.phase == .planned else { throw Timeout() }
        while ctl.phase == .planned {
            deckA.currentTime += 0.5
            advance(step)
        }
        guard ctl.phase == .prerolling else { throw Timeout() }
    }

    private func fireTimers() {
        let limit = now() + 1e-9
        while let due = timers.filter({ $0.value.at <= limit }).min(by: { ($0.value.at, $0.key) < ($1.value.at, $1.key) }) {
            timers[due.key] = nil
            due.value.run()
        }
    }
}

@MainActor
final class BlendControllerTests: XCTestCase {
    func testManualMomentOnlyChangesFuturePlanAndKeepsItThroughPreviewSeek() throws {
        let rig = Rig()
        let scope = BlendManualScope(queue: 1, currentIndex: 0, nextIndex: 1, loadGeneration: 4, queueRevision: 7)
        rig.manualScope = scope
        rig.deckA.currentTime = 60
        XCTAssertTrue(rig.consider())
        let old = try XCTUnwrap(rig.ctl.next)
        let generation = rig.ctl.generation
        XCTAssertTrue(rig.ctl.canChooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        let writes = rig.deckA.rateWrites
        XCTAssertTrue(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        let selected = try XCTUnwrap(rig.ctl.next)
        XCTAssertNotEqual(old.plan, selected.plan)
        XCTAssertEqual(rig.loads, 0)
        XCTAssertEqual(rig.deckA.rateWrites, writes)
        XCTAssertTrue(rig.deckA.ramps.isEmpty)
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        let ms = try XCTUnwrap(rig.ctl.rememberPreview(selected, generation: generation, deckA: rig.deckA, scope: scope))
        // Same sequence as the ordinary user seek: reset, native seek, then
        // consideration regenerates the pool for this exact deck and position.
        rig.ctl.cancel()
        rig.deckA.currentTime = ms / 1000
        XCTAssertTrue(rig.consider())
        XCTAssertEqual(rig.ctl.next?.plan, selected.plan)
        XCTAssertFalse(rig.ctl.chooseMoment(selected, generation: generation, deckA: rig.deckA, scope: scope))
    }

    func testManualMomentRejectsSameRefNewOccurrencePausedSettingsAndPreroll() throws {
        let rig = Rig()
        let scope = BlendManualScope(queue: 1, currentIndex: 0, nextIndex: 1, loadGeneration: 4, queueRevision: 7)
        let other = BlendManualScope(queue: 1, currentIndex: 0, nextIndex: 2, loadGeneration: 4, queueRevision: 8)
        rig.manualScope = scope
        rig.deckA.currentTime = 60
        XCTAssertTrue(rig.consider())
        let old = try XCTUnwrap(rig.ctl.next)
        let generation = rig.ctl.generation
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: other))
        var changedRate = scope
        changedRate.rate = 1.1
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: changedRate))
        var changedLinked = scope
        changedLinked.linked = true
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: changedLinked))
        let analysis = rig.analyses["a"]
        rig.upgrade("a")
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.analyses["a"] = analysis
        rig.vocalSnapshot = BlendVocalSnapshot(revision: 1, timing: .init(confidence: 0.88, spans: []))
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.vocalSnapshot = nil
        rig.deckA.rate = 1.1
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.deckA.rate = 1
        rig.soundB.pitch = 2
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.soundB = .none
        rig.deckA.pause()
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.deckA.play()
        rig.editSettings = { $0.type = .echo }
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.editSettings = nil
        let ms = try XCTUnwrap(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.deckA.currentTime = ms / 1000 + 0.351
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        rig.deckA.currentTime = 60
        rig.manualScope = other // same b ref, different occurrence
        XCTAssertTrue(rig.consider())
        XCTAssertFalse(rig.ctl.chooseMoment(old, generation: generation, deckA: rig.deckA, scope: scope))
        XCTAssertNil(rig.ctl.previewAtMs(old, generation: generation, deckA: rig.deckA, scope: scope))
        try rig.toPreroll()
        let loading = try XCTUnwrap(rig.ctl.next)
        XCTAssertFalse(rig.ctl.chooseMoment(loading, generation: rig.ctl.generation, deckA: rig.deckA, scope: other))
        XCTAssertNil(rig.ctl.previewAtMs(loading, generation: rig.ctl.generation, deckA: rig.deckA, scope: other))
    }

    func testPauseSurvivesCutLimitRetryAndFallback() {
        let rig = Rig(.init(type: .auto, timing: .auto))
        rig.analyses["a"]?.sections = [.init(bar: 55, role: .pause, confidence: 0.8),
                                       .init(bar: 63, role: .outro, confidence: 0.8)]
        rig.deckA.currentTime = 60
        rig.consider()
        XCTAssertNil(rig.ctl.next)
        XCTAssertTrue(rig.ctl.needsSingleDeckFallback("a", "b", on: rig.deckA))
        XCTAssertFalse(rig.ctl.needsSingleDeckFallback("a", "c", on: rig.deckA))
        rig.enabled = false
        XCTAssertFalse(rig.consider())
        XCTAssertFalse(rig.ctl.needsSingleDeckFallback("a", "b", on: rig.deckA))
    }

    func testFixedTempoKeepsOneTargetAcrossCandidatesAndHandoff() throws {
        let target = try XCTUnwrap(BlendFixedTempoTarget(BlendFixtures.track("a", bpm: 150), effectiveRate: 1))
        for bpm in [145.0, 156, 149.7, 152, 144, 158, 143, 148, 155, 151] {
            let factor = try XCTUnwrap(target.rate(for: BlendFixtures.track("next", bpm: bpm)))
            XCTAssertEqual(bpm * factor, 150, accuracy: 1e-8)
        }
        XCTAssertNil(target.rate(for: BlendFixtures.track("half", bpm: 75)))
        let half = Rig(.init(tempoTarget: target, bpmA: 150, bpmB: 75))
        XCTAssertFalse(half.consider())
        let valid = Rig(.init(tempoTarget: target, bpmA: 150, bpmB: 145))
        try valid.toPreroll()
        try valid.until { !valid.promoted.isEmpty }
        let deck = try XCTUnwrap(valid.promoted.first?.deck)
        XCTAssertTrue(deck.preservesPitch)
        XCTAssertEqual(deck.rate, 150.0 / 145, accuracy: 1e-8)
        XCTAssertEqual(valid.deckA.rate, 1, accuracy: 1e-8)
    }


    /// Плана нет (A уже у конца): пара не пересчитывается на каждом тике, но и не помечается навсегда —
    /// новая настройка или отмена (перемотка) дают план снова (как ПК `noPlan`).
    func testNoPlanIsKeyedBySettingsAndClearedByCancel() throws {
        let rig = Rig(.init(type: .smooth, timing: .auto, lengthSec: 6))
        rig.deckA.currentTime = rig.durMs / 1000 - 1
        rig.consider()
        XCTAssertNil(rig.ctl.next)
        XCTAssertTrue(rig.ctl.failedFor("a", "b"))
        let planned = rig.analysisOfA
        rig.deckA.currentTime = 60
        XCTAssertFalse(rig.consider())
        XCTAssertEqual(rig.analysisOfA, planned, "тот же ключ — без пересчёта")
        rig.editSettings = { $0.lengthSec = 8 }
        XCTAssertTrue(rig.consider())
        XCTAssertNotNil(rig.ctl.next)
        XCTAssertFalse(rig.ctl.failedFor("a", "b"))

        let again = Rig(.init(type: .smooth, timing: .auto, lengthSec: 6))
        again.deckA.currentTime = again.durMs / 1000 - 1
        again.consider()
        XCTAssertTrue(again.ctl.failedFor("a", "b"))
        again.deckA.currentTime = 60
        again.ctl.cancel()
        XCTAssertTrue(again.consider())
        XCTAssertNotNil(again.ctl.next)
    }

    /// Текст пришёл позже плана: ещё не начатый план собирается заново с вокалом; «Срез по лимиту» текст не спрашивает.
    func testLateLyricsReplanNotStartedPlan() throws {
        let rig = Rig(.init(type: .smooth, timing: .auto, lengthSec: 6))
        rig.deckA.currentTime = 60
        XCTAssertTrue(rig.consider())
        XCTAssertTrue(rig.consider())
        let planned = rig.analysisOfA
        XCTAssertEqual(rig.vocalQueries.map(\.ref), ["a", "b", "a", "b"])
        XCTAssertEqual(rig.vocalQueries.first?.durationMs, rig.durMs)
        rig.vocalSnapshot = BlendVocalSnapshot(revision: 1, timing: .init(confidence: 0.88, spans: [
            .init(startMs: 100_000, endMs: 104_000, role: .main),
        ]))
        XCTAssertTrue(rig.consider())
        XCTAssertEqual(rig.analysisOfA, planned + 1, "новая версия текста — новый план")
        XCTAssertTrue(rig.consider())
        XCTAssertEqual(rig.analysisOfA, planned + 1, "та же версия — план остаётся")
        XCTAssertNotNil(rig.ctl.next)

        let cut = Rig(.init(type: .smooth, timing: .cutLimit, lengthSec: 6))
        cut.deckA.currentTime = 60
        cut.consider()
        XCTAssertTrue(cut.vocalQueries.isEmpty)
    }

    func testNotTakenWithoutAnalysisShortTrackNoNextOrDisabled() {
        let s = Rig()
        let base = BlendConsider(
            a: "a", b: "b", deckA: s.deckA, posMs: 0, durMs: 200_000, enabled: true, rateA: 1, linkedA: false
        )
        var noAnalysis = base
        noAnalysis.a = "x"
        var short = base
        short.durMs = 30_000
        var off = base
        off.enabled = false
        var noNext = base
        noNext.b = nil
        for c in [noAnalysis, short, off, noNext] {
            XCTAssertFalse(s.ctl.consider(c))
        }
        XCTAssertEqual(s.ctl.phase, .idle)
    }

    func testFilter100To71AtUnityKeepsBRunningAfterRetirement() throws {
        try checkFilterHandoff(extraLatency: 0)
        try checkFilterHandoff(extraLatency: 0.096)
    }

    private func checkFilterHandoff(extraLatency: Double) throws {
        let rig = Rig(.init(type: .filter, timing: .cutLimit, lengthSec: 9.6, bpmA: 100, bpmB: 71,
                            startDelaySec: BlendController.playLeadSec + extraLatency))
        try rig.toPreroll()
        let plan = try XCTUnwrap(rig.ctl.current).plan
        XCTAssertEqual(plan.kind, .filter)
        XCTAssertEqual(plan.bars, 4)
        XCTAssertFalse(plan.sync)
        try rig.until { !rig.promoted.isEmpty }
        let b = try XCTUnwrap(rig.deckB)
        XCTAssertTrue(rig.promoted.first?.deck === b)
        let atHandoff = b.currentTime
        XCTAssertEqual(atHandoff, 9.6 - extraLatency, accuracy: 0.001)
        let seeks = b.seeks
        var ticks = 0
        for ms in [421, 1174, 2427, 23135] {
            // Стенд идёт по 50 мс. Берём первый тик на отметке или после неё.
            let end = Int(ceil(Double(ms) / (1000 * step)))
            rig.advance(Double(end - ticks) * step)
            ticks = end
            XCTAssertFalse(b.isPaused)
            XCTAssertEqual(b.rate, 1)
            XCTAssertEqual(b.seeks, seeks)
            XCTAssertTrue(rig.currentDeck === b)
            XCTAssertEqual(b.currentTime - atHandoff, Double(ticks) * step, accuracy: 0.001)
            print("TRIAL01 Filter 100/71 ms=\(ms) handoff=\(atHandoff) time=\(b.currentTime) rate=\(b.rate)")
        }
        XCTAssertEqual(rig.released.filter { $0 === rig.deckA }.count, 1)
        XCTAssertTrue(rig.deckA.isPaused)
        XCTAssertFalse(b.isPaused)
        XCTAssertEqual(b.rate, 1)
        XCTAssertEqual(b.gain, 1, accuracy: 1e-6)
        XCTAssertEqual(b.currentTime - atHandoff, 23.15, accuracy: 0.1)
    }

    func testFullRunSilentBPromoteWithoutLoadThenRest() throws {
        let s = Rig()
        try s.toPreroll()
        XCTAssertEqual(s.held, [true])
        XCTAssertEqual(s.loads, 1)
        let plan = try XCTUnwrap(s.ctl.current).plan
        XCTAssertEqual(plan.kind, .bass)
        var maxEarlyGain = 0.0
        try s.until {
            if s.bPlaying, s.deckA.currentTime * 1000 < plan.outMs, let b = s.deckB {
                maxEarlyGain = max(maxEarlyGain, b.gain)
            }
            return !s.promoted.isEmpty
        }
        // до начала перехода B уже играет (синк сходится), но не слышен
        XCTAssertLessThan(maxEarlyGain, 0.05)
        XCTAssertEqual(s.loads, 1)
        XCTAssertEqual(s.promoted.count, 1)
        let first = try XCTUnwrap(s.promoted.first)
        XCTAssertTrue(first.deck === s.deckB)
        XCTAssertGreaterThan(first.listenedMs, 1000)
        // доведённый переход просят оценить
        XCTAssertEqual(s.ctl.done?.from, "a")
        XCTAssertEqual(s.ctl.done?.to, "b")
        XCTAssertEqual(s.ctl.done?.kind, plan.kind)
        XCTAssertGreaterThanOrEqual(s.deckA.currentTime * 1000, plan.endAMs - 60)
        s.advance(1)
        XCTAssertTrue(s.released.contains { $0 === s.deckA })
        XCTAssertTrue(s.deckA.isPaused)
        s.advance(1)
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertEqual(s.held, [true, false])
        XCTAssertTrue(s.bPlaying)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(b.rate, 1)
        XCTAssertEqual(b.shift, 1)
        s.advance(3)
        XCTAssertEqual(b.gain, 1, accuracy: 1e-6)
    }

    /// Дрейф 30 мс — внутри мёртвой зоны ±40 мс: скорость не трогаем, фаза остаётся как есть.
    func testDriftInsideDeadZoneIsLeftAlone() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(0.5)
        let b = try XCTUnwrap(s.deckB)
        b.nudge(0.03)
        s.advance(step)
        XCTAssertGreaterThan(s.ctl.phaseErrMs, 20)
        let written = b.rateWrites
        s.advance(1)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertLessThanOrEqual(abs(s.ctl.phaseErrMs), BlendController.deadZoneMs)
        XCTAssertGreaterThan(s.ctl.phaseErrMs, 20)
        // темп перехода ровный (одинаковые bpm) — скорость B вообще не писали
        XCTAssertEqual(b.rateWrites, written)
    }

    func testStartupTransientDoesNotAdjustTempoBeforeDeckBSettles() throws {
        let p = Rig(.init(type: .bass, bpmA: 150, bpmB: 140))
        try p.toPreroll()
        try p.until { p.bPlaying }
        let b = try XCTUnwrap(p.deckB)
        try p.untilRolling(b)
        let count = b.rateWrites
        let events = p.events.filter { $0.name == "TRANSITION_RATE_WRITE" }
        XCTAssertEqual(Rig.fields(try XCTUnwrap(events.last).extra)["deck"], "B")
        b.nudge(-0.070)
        p.advance(0.20)
        XCTAssertGreaterThan(abs(p.ctl.phaseErrMs), 40)
        XCTAssertEqual(b.rateWrites, count)
        XCTAssertEqual(p.events.filter { $0.name == "TRANSITION_RATE_WRITE" }.count, events.count)
        XCTAssertEqual(b.rate, 150.0 / 140, accuracy: 0.001)
    }

    /// Дрейф 60 мс при слышимом B: скорость не трогаем совсем, перемотки тоже нет. Любая смена `AVPlayer.rate`
    /// на играющем деке — дыра в звуке (журнал сборки 1352), а чуть не в бит лучше провала.
    func testDriftOfAudibleBIsNotChased() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(1.5)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertGreaterThanOrEqual(b.gain, BlendController.audibleGain)
        b.nudge(0.06)
        s.advance(step)
        let written = b.rateWrites
        s.advance(1.5)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertEqual(b.rateWrites, written)
        XCTAssertGreaterThan(abs(s.ctl.phaseErrMs), BlendController.deadZoneMs)
        XCTAssertTrue(b.seekTargets.isEmpty)
    }

    /// План «Плавный»: B входит тихо (усиление через 0,8 с после старта ≈ 0,056), поэтому в первые ~0,6 с он ещё
    /// «тихий» и его можно перематывать. У «Баса» усиление через 0,8 с — 0,114: там перемоток нет вообще.
    /// Перемотка у фейка идёт 0,4 с (как оценка контроллера): цель с упреждением, и после неё B в фазе.
    func testBigPhaseErrorSeeksInsteadOfChasingByRate() throws {
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.4))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        try s.untilRolling(b)
        b.currentTime += 0.5
        s.advance(0.5)
        XCTAssertEqual(b.seekTargets.count, 1)
        XCTAssertLessThan(abs(s.ctl.phaseErrMs), 50)
    }

    func testRollingCorrectionPermitRevokedByPauseCancellationAndLateCompletion() throws {
        for cancel in [false, true] {
            let s = Rig(.init(type: .smooth, seekLatencySec: 2))
            try s.toPreroll()
            try s.until { s.bPlaying }
            let b = try XCTUnwrap(s.deckB)
            try s.untilRolling(b)
            b.currentTime += 0.5
            s.advance(step)
            XCTAssertEqual(b.seekTargets.count, 1)
            let permit = try XCTUnwrap(b.rollingPermit)
            if cancel {
                s.ctl.cancel()
                XCTAssertFalse(permit())
            } else {
                // The exact async permission cannot survive a pause/resume, even if the
                // same live pair survives; a new correction must receive a new permit.
                s.ctl.pause()
                XCTAssertFalse(permit())
                s.ctl.resume()
                XCTAssertFalse(permit())
                s.advance(1.1)
                XCTAssertFalse(permit())
            }
        }
    }

    /// Перемотка B — через `blendSeek` (провал громкости 10 мс внутри дека), цель — сетка на такте, где она будет к
    /// концу провала и перемотки (0,01 + 0,4 с): x = 0,10 с (запрос) → цель 0,51 с. Перемотка кончается на x = 0,50 с,
    /// и B опережает сетку ровно на эти 10 мс.
    func testPhaseSeekGoesThroughDipWithTenMsLead() throws {
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.4))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(b.seekTargets.isEmpty)
        try s.untilRolling(b)
        b.currentTime += 0.5
        s.advance(step)
        XCTAssertEqual(b.seekTargets.count, 1)
        XCTAssertEqual(try XCTUnwrap(b.seekTargets.first), 0.51, accuracy: 0.002)
        s.advance(0.4)
        XCTAssertEqual(b.seekTargets.count, 1)
        // фаза B после перемотки: ушла вперёд на `dipSec` = 10 мс (оценка задержки 0,4 с совпала с настоящей)
        XCTAssertEqual(s.ctl.phaseErrMs, BlendController.dipSec * 1000, accuracy: 2)
        XCTAssertEqual(s.ctl.seekLatencyEstSec, 0.4, accuracy: 1e-6)
    }

    /// Настоящая задержка перемотки (0,2 с) короче оценки (0,4 с): после первой перемотки оценка сдвигается к
    /// замеру — 0,4·0,7 + 0,2·0,3 = 0,34 с.
    func testSeekLatencyEstimateFollowsMeasuredLatency() throws {
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.2))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        try s.untilRolling(b)
        b.currentTime += 0.5
        s.advance(0.5)
        XCTAssertEqual(b.seekTargets.count, 1)
        XCTAssertEqual(s.ctl.seekLatencyEstSec, 0.34, accuracy: 0.001)
        XCTAssertTrue(s.notes.contains { $0.hasPrefix("перемотка B: запрос → готово 200 мс") })
    }

    /// У «Баса» B слышен уже через 0,8 с после старта: на уход фазы в 500 мс перемоткой не отвечаем.
    func testBassBIsNotSeekedEvenOnBigPhaseError() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        try s.untilRolling(b)
        b.nudge(0.5)
        s.advance(1)
        XCTAssertTrue(b.seekTargets.isEmpty)
        XCTAssertGreaterThan(s.ctl.phaseErrMs, 300)
    }

    /// Скорость дека не трогаем при разнице меньше 0,3 %: `AVPlayer.rate` на каждом тике дёргает звук.
    func testRateIsSetOnlyWhenOffByMoreThanThirdOfPercent() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(1)
        let b = try XCTUnwrap(s.deckB)
        let base = b.rate
        b.rate = base * 1.002
        let written = b.rateWrites
        s.advance(step)
        XCTAssertEqual(b.rateWrites, written)
        XCTAssertEqual(b.rate, base * 1.002)
        b.rate = base * 1.006
        s.advance(step)
        XCTAssertEqual(b.rate, base, accuracy: base * 1e-6)
    }

    /// Журнал перехода зовётся с тика контроллера, даже когда A стоит на паузе и его тик в плеере молчит.
    func testTickCallsTraceEvenWhenAPaused() throws {
        let s = Rig()
        try s.toPreroll()
        s.deckA.pause()
        let before = s.traces
        s.advance(1, player: false)
        XCTAssertGreaterThanOrEqual(s.traces - before, 15)
    }

    /// Медленная перемотка (AVPlayer, 0,4 с) не уходит в петлю «перемотка отменяет перемотку»: за весь переход —
    /// не больше `maxSeeks`, и между ними B играет. План «Плавный» — у него B тихий в первые ~0,6 с.
    func testSlowSeekDoesNotLoopAndCapsSeeks() throws {
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.4))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        try s.untilRolling(b)
        b.currentTime += 0.5 // дрейф на полсекунды
        let start = b.seeks
        try s.until(maxSec: 60) { !s.promoted.isEmpty }
        XCTAssertGreaterThan(b.seeks - start, 0, "большой уход — перемотка была")
        XCTAssertLessThanOrEqual(b.seeks - start, BlendController.maxSeeks)
    }

    func testLargePhaseErrorAfterSeekDoesNotChaseRendererSpeed() throws {
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.05))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        try s.untilRolling(b)
        b.nudge(0.5)
        s.advance(0.15)
        XCTAssertEqual(b.seekTargets.count, 1)
        let writes = b.rateWrites
        // The seek is in cooldown. Keep a large phase error, not a series of futile 0.5% rate increments.
        for _ in 0..<18 {
            b.nudge(-0.15)
            s.advance(step)
        }
        XCTAssertEqual(b.rateWrites, writes)
    }

    func testPauseStopsBAndResumePlaysB() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.deckA.pause()
        s.ctl.pause()
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(b.isPaused)
        let at = b.currentTime
        s.advance(2)
        XCTAssertEqual(b.currentTime, at)
        XCTAssertTrue(s.promoted.isEmpty)
        s.deckA.play()
        s.ctl.resume()
        s.advance(step)
        XCTAssertFalse(b.isPaused)
    }

    func testCancelBeforePromoteFadesBAndRestoresA() throws {
        let s = Rig(.init(bpmB: 124))
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(3)
        // A не трогаем, B стоит на темпе A
        XCTAssertEqual(s.deckA.rate, 1)
        XCTAssertNotEqual(try XCTUnwrap(s.deckB).rate, 1)
        s.ctl.cancel()
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertEqual(s.held.last, false)
        XCTAssertEqual(s.deckA.rate, 1)
        s.advance(0.3, player: false)
        XCTAssertEqual(s.deckA.gain, 1, accuracy: 1e-9)
        s.advance(0.1, player: false)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(s.released.contains { $0 === b })
        XCTAssertTrue(s.promoted.isEmpty)
        // сорванный переход оценить не просят
        XCTAssertNil(s.ctl.done)
    }

    func testNextBeforeBStartsIsPlainSkip() throws {
        let s = Rig()
        try s.toPreroll()
        XCTAssertFalse(s.ctl.finishNow())
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertTrue(s.promoted.isEmpty)
    }

    func testNextWhileBPlaysPromotesAndFadesA() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        try s.untilRolling(try XCTUnwrap(s.deckB))
        XCTAssertTrue(s.ctl.finishNow())
        XCTAssertEqual(s.promoted.count, 1)
        XCTAssertEqual(s.deckA.ramps.last, .gain(0, seconds: BlendController.cancelSec))
        // A гаснет за 300 мс; на 300-й мс его отпускают и кладут цепочку в покой (дек уже на паузе)
        s.advance(0.25, player: false)
        XCTAssertLessThan(s.deckA.gain, 0.2)
        s.advance(0.25, player: false)
        XCTAssertTrue(s.released.contains { $0 === s.deckA })
        XCTAssertTrue(s.deckA.isPaused)
    }

    func testDirectHLSDoesNotAdvertiseAnOverlappingTransition() throws {
        let s = Rig(.init(loadDelaySec: 12))
        try s.toPreroll()
        s.ctl.invalidateHandoff("нет_PCM_HLS")
        XCTAssertEqual(s.ctl.plainTransitionHint("a", "b"), "Следующий трек идёт потоком HLS и начнётся без наложения")
        XCTAssertNil(s.ctl.plainTransitionHint("a", "c"))
        XCTAssertTrue(s.ctl.needsSingleDeckFallback("a", "b", on: s.deckA))
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertTrue(s.promoted.isEmpty)
    }

    // Build 3224: B reported PCM after the musical entry, when A's
    // scheduled curve was about to mute. A must never get that curve.
    func testLateFreshOutputDoesNotJumpIntoFade() throws {
        let s = Rig(.init(type: .filter, timing: .cutLimit, lengthSec: 9.6,
                          bpmA: 100, bpmB: 71, startDelaySec: 0.80))
        try s.toPreroll()
        try s.until { !s.plainNext.isEmpty }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
        XCTAssertEqual(s.deckA.gain, 1, accuracy: 1e-9)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.plainNext.first === b)
        XCTAssertTrue(s.events.contains { $0.name == "TRANSITION_OUTPUT_GATE" && Rig.fields($0.extra)["decision"] == "plain" })
        XCTAssertTrue(s.events.contains { $0.name == "TRANSITION_FAILED" && Rig.fields($0.extra)["reason"] == "поздний_вывод_B" })
    }

    func testClockMovesWithoutOutputKeepsAAndFallsBackOnce() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        b.suppressOutput = true
        let cue = b.currentTime
        b.nudge(0.5) // A seek or player clock is not rendered sound.
        s.advance(0.3)
        XCTAssertGreaterThan(b.currentTime, cue + 0.49)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertTrue(s.promoted.isEmpty)

        try s.until(maxSec: 2) { !s.plainNext.isEmpty }
        XCTAssertEqual(s.ctl.phase, .fallback)
        XCTAssertEqual(s.ctl.plainTransitionHint("a", "b"), "Следующий трек не удалось подготовить для сведения. Переход без наложения.")
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.plainNext.first === b)
        XCTAssertTrue(b.isPaused)
        XCTAssertEqual(b.currentTime, 0)
        XCTAssertTrue(s.released.isEmpty)
        b.suppressOutput = false // A later old callback cannot promote it.
        s.advance(2)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertFalse(s.deckA.isPaused)
    }

    /// Build 1958: the resolver did not supply B for ~20 s while A passed the planned start.
    func testMissingDeckExpiresAtMusicalStartAndLateReplyCannotChangeQueue() throws {
        let s = Rig(.init(loadDelaySec: 20))
        try s.toPreroll()
        let oldGeneration = s.ctl.generation
        s.advance(BlendController.prerollSec + 0.1)
        XCTAssertEqual(s.ctl.phase, .fallback)
        XCTAssertNotEqual(s.ctl.generation, oldGeneration)
        XCTAssertTrue(s.ctl.needsSingleDeckFallback("a", "b", on: s.deckA))
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertFalse(s.deckA.isPaused)
        let progress = s.events.filter { $0.name == "TRANSITION_CROSSFADE_PROGRESS" }
        XCTAssertFalse(progress.isEmpty)
        XCTAssertTrue(progress.allSatisfy {
            let fields = Rig.fields($0.extra)
            return fields["bStage"] == "loading" && fields["aProgram"] == "rest"
                && fields["plannedGainA"] != nil && fields["gainA"] == nil
        })
        XCTAssertFalse(s.timeline.contains("TRANSITION_CROSSFADE_STARTED"))
        XCTAssertEqual(s.timeline.filter { $0 == "TRANSITION_FAILED" }.count, 1)
        XCTAssertFalse(s.ctl.finishNow(naturalEnd: true)) // the host's normal queue owns the end
        s.advance(21)
        XCTAssertEqual(s.held, [true, false])
        XCTAssertEqual(s.loads, 1)
        XCTAssertEqual(s.loadCancellations, 1)
        s.lastLoadReply?() // an already-enqueued reply arrives after cancellation
        XCTAssertEqual(s.released.count, 1)
        XCTAssertTrue(s.released.first === s.deckB)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertFalse(s.released.contains { $0 === s.deckA })
        XCTAssertEqual(s.timeline.filter { $0 == "TRANSITION_FAILED" }.count, 1)
    }

    func testMissingDeckDuringStallHasBoundedWaitExcludingUserPause() throws {
        let s = Rig(.init(loadDelaySec: 90))
        try s.toPreroll()
        s.deckA.stall(90)
        s.advance(7)
        s.ctl.pause()
        s.deckA.pause()
        s.advance(30)
        XCTAssertEqual(s.ctl.phase, .prerolling)
        XCTAssertEqual(s.loadCancellations, 0)
        s.deckA.play()
        s.ctl.resume()
        s.advance(7)
        XCTAssertEqual(s.ctl.phase, .prerolling)
        try s.until(maxSec: 2.5) { s.ctl.phase == .fallback }
        XCTAssertEqual(s.loadCancellations, 1)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
        XCTAssertEqual(s.held, [true, false])
    }

    func testManualNextDuringResolverLeavesNewGenerationAlone() throws {
        let s = Rig(.init(loadDelaySec: 30))
        try s.toPreroll()
        let oldReply = try XCTUnwrap(s.lastLoadReply)
        XCTAssertFalse(s.ctl.finishNow()) // manual Next should go through normal load, not promote B
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertEqual(s.loadCancellations, 1)
        XCTAssertFalse(s.ctl.needsSingleDeckFallback("a", "b", on: s.deckA))
        try s.toPreroll()
        let replacementGeneration = s.ctl.generation
        oldReply()
        XCTAssertEqual(s.ctl.phase, .prerolling)
        XCTAssertEqual(s.ctl.generation, replacementGeneration)
        XCTAssertEqual(s.loads, 2)
        XCTAssertEqual(s.loadCancellations, 1)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertTrue(s.released.first === s.loaded.first)
        XCTAssertFalse(s.released.contains { $0 === s.loaded.last })
    }

    /// A fast clock without post-play output must not advertise an active mix.
    func testStartingDeckWithoutOutputIsNotRunning() throws {
        let s = Rig(.init(startDelaySec: 0))
        try s.toPreroll()
        let b = try XCTUnwrap(s.deckB)
        b.suppressOutput = true
        try s.until { s.bPlaying }
        s.advance(0.65)
        XCTAssertFalse(s.ctl.isActive)
        XCTAssertEqual(s.ctl.phase, .prerolling)
        XCTAssertFalse(s.timeline.contains("TRANSITION_CROSSFADE_STARTED"))
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
    }

    func testFreshOutputArmsAOnceAfterAClockOnlyStart() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        b.suppressOutput = true
        b.nudge(0.01)
        s.advance(0.3)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
        b.suppressOutput = false
        try s.until(maxSec: 0.3) { s.deckA.nonemptyPrograms == 1 }
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.deckA.nonemptyPrograms, 1)
        XCTAssertEqual(s.promoted.count, 1)
        XCTAssertTrue(s.plainNext.isEmpty)
    }

    /// B rendered during startup, then its media clock ran on without new PCM.
    func testSustainedOutputLossAfterFadeStartsRestoresAWithoutPromotingB() throws {
        let s = Rig()
        try s.toPreroll()
        let b = try XCTUnwrap(s.deckB)
        try s.until { s.deckA.nonemptyPrograms == 1 && s.deckA.gain < 0.98 }
        let stoppedAt = b.currentTime
        b.suppressOutput = true
        s.advance(0.20)
        XCTAssertGreaterThan(b.currentTime, stoppedAt)
        XCTAssertTrue(s.plainNext.isEmpty)
        try s.until(maxSec: 0.6) { !s.plainNext.isEmpty }
        s.advance(BlendController.cancelSec + 0.2)
        XCTAssertEqual(s.deckA.gain, 1, accuracy: 1e-6)
        XCTAssertFalse(s.deckA.isPaused)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.plainNext.first === b)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertFalse(s.released.contains { $0 === s.deckA })
        XCTAssertTrue(s.events.contains { $0.name == "TRANSITION_FAILED" && Rig.fields($0.extra)["reason"] == "потерян_вывод_B" })
    }

    /// Brief unrelated gaps are not added up; a healthy transition still completes once.
    func testSeparateShortOutputLossesDoNotCancelCrossfade() throws {
        let s = Rig()
        try s.toPreroll()
        let b = try XCTUnwrap(s.deckB)
        try s.until { s.deckA.nonemptyPrograms == 1 }
        for _ in 0..<3 {
            b.suppressOutput = true
            s.advance(0.20)
            b.suppressOutput = false
            s.advance(0.10)
        }
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.promoted.count, 1)
        XCTAssertTrue(s.plainNext.isEmpty)
        XCTAssertFalse(s.events.contains { $0.name == "TRANSITION_FAILED" })
    }

    func testNaturalEndDoesNotWaitForUnconfirmedOutputOrReleaseAAgain() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertFalse(s.ctl.finishNow(naturalEnd: true))
        XCTAssertFalse(s.ctl.finishNow(naturalEnd: true))
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.plainNext.first === b)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertTrue(s.released.isEmpty)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
    }

    func testRouteChangeDuringAudibleOverlapKeepsAAndRejectsLateB() throws {
        let s = Rig()
        try s.toPreroll()
        let b = try XCTUnwrap(s.deckB)
        try s.until { s.deckA.nonemptyPrograms == 1 && s.deckA.gain < 0.98 && b.gain > 0 }
        XCTAssertEqual(s.currentDeck.currentTime, s.deckA.currentTime)
        XCTAssertTrue(s.promoted.isEmpty)
        let original = s.deckA.currentTime
        s.ctl.invalidateHandoff("смена_выхода")
        s.ctl.invalidateHandoff("смена_выхода")
        b.deliverStaleCueSuccess()
        s.advance(BlendController.cancelSec + 0.2)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.plainNext.first === b)
        XCTAssertTrue(b.isPaused)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertFalse(s.deckA.isPaused)
        XCTAssertGreaterThan(s.deckA.currentTime, original)
        XCTAssertEqual(s.deckA.gain, 1, accuracy: 1e-6)
        XCTAssertFalse(s.released.contains { $0 === s.deckA })
        XCTAssertEqual(s.held, [true, false])
        let failed = s.events.filter { $0.name == "TRANSITION_FAILED" }
        XCTAssertEqual(failed.count, 1)
        XCTAssertEqual(failed.first.flatMap { Rig.fields($0.extra)["reason"] }, "смена_выхода")
    }

    func testRouteChangeInvalidatesUnconfirmedDeckBeforeDelayedPCM() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.ctl.invalidateHandoff("смена_выхода")
        s.advance(2)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertEqual(s.deckA.nonemptyPrograms, 0)
    }

    func testRenderGateRejectsPrerollOldBlocksAndStalledCallbacks() {
        var gate = BlendRenderGate()
        XCTAssertFalse(gate.accept(block: 100, age: 0.01))
        XCTAssertFalse(gate.accept(block: 100, age: 0.03))
        XCTAssertFalse(gate.accept(block: 101, age: 0.26))
        XCTAssertTrue(gate.accept(block: 102, age: 0.01))
        gate.reset()
        XCTAssertFalse(gate.accept(block: 102, age: 0.01))
        XCTAssertTrue(gate.accept(block: 103, age: 0.02))
    }

    func testInterruptedTailReleasesOnlyAOnce() throws {
        for reason in ["смена_выхода", "прерывание_аудио", "восстановление"] {
            let s = Rig(.init(type: .echo))
            try s.toPreroll()
            try s.until { !s.promoted.isEmpty }
            s.ctl.invalidateHandoff(reason)
            s.ctl.invalidateHandoff(reason)
            XCTAssertEqual(s.ctl.phase, .idle)
            XCTAssertEqual(s.released.filter { $0 === s.deckA }.count, 1)
            XCTAssertEqual(s.released.count, 1)
            XCTAssertEqual(s.promoted.count, 1)
            XCTAssertEqual(s.held, [true, false])
        }
    }

    func testNextAfterPromoteAbortRestsBothChains() throws {
        let s = Rig(.init(type: .echo))
        try s.toPreroll()
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.ctl.phase, .promoting)
        XCTAssertFalse(s.ctl.finishNow())
        s.ctl.abort()
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertTrue(s.released.contains { $0 === s.deckA })
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertEqual(b.gain, 1)
        XCTAssertEqual(b.shift, 1)
        XCTAssertEqual(s.held, [true, false])
        // прервали после передачи дека: PROMOTE_COMPLETED, потом TRANSITION_COMPLETED aborted=1 (не FAILED)
        let names = s.timeline
        XCTAssertEqual(names.last, "TRANSITION_COMPLETED", "\(names)")
        let promoteDone = try XCTUnwrap(names.firstIndex(of: "PROMOTE_COMPLETED"))
        XCTAssertLessThan(promoteDone, try XCTUnwrap(names.firstIndex(of: "TRANSITION_COMPLETED")))
        XCTAssertEqual(Rig.fields(try XCTUnwrap(s.events.last).extra)["aborted"], "1")
        XCTAssertFalse(names.contains("TRANSITION_FAILED"))
        XCTAssertEqual(names.filter { $0 == "TRANSITION_COMPLETED" }.count, 1)
    }

    func testHostAloneOwnsRetiringDSPReset() throws {
        for abort in [false, true] {
            let s = Rig(.init(type: .echo))
            s.deferReleaseReset = true
            try s.toPreroll()
            try s.until { !s.promoted.isEmpty }
            let before = s.deckA.neutralProgramWrites
            if abort { s.ctl.abort() } else { try s.until { s.released.contains { $0 === s.deckA } } }
            XCTAssertTrue(s.released.contains { $0 === s.deckA })
            // Before the host has actually paused the outgoing player, resetting its DSP would
            // restore unity gain. The former controller did so immediately on both exit paths.
            XCTAssertEqual(s.deckA.neutralProgramWrites, before)
            s.deckA.pause()
            s.deckA.blendStart(nil, echoDelaySec: 0)
            XCTAssertEqual(s.deckA.neutralProgramWrites, before + 1)
        }
    }

    /// abort() до передачи дека — `TRANSITION_FAILED reason=прервано`, без `TRANSITION_COMPLETED`.
    func testAbortBeforePromoteEmitsFailedInterrupted() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.ctl.abort()
        s.advance(1, player: false)
        let failed = s.events.filter { $0.name == "TRANSITION_FAILED" }
        XCTAssertEqual(failed.count, 1, "\(s.timeline)")
        XCTAssertEqual(Rig.fields(failed[0].extra)["reason"], "прервано")
        XCTAssertFalse(s.timeline.contains("TRANSITION_COMPLETED"))
    }

    func testDelayedReleaseOfOldBDoesNotTouchNewPreroll() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let old = try XCTUnwrap(s.deckB)
        s.ctl.cancel()
        s.ctl.abort()
        XCTAssertFalse(s.released.contains { $0 === old })
        s.deckA.currentTime = 60
        s.advance(step)
        while s.ctl.phase == .planned {
            s.deckA.currentTime += 0.5
            s.advance(step)
        }
        XCTAssertEqual(s.released.count, 1)
        XCTAssertTrue(s.released.first === old)
        s.advance(1)
        XCTAssertEqual(s.released.count, 1)
        XCTAssertTrue(s.released.first === old)
    }

    func testBErrorBeforePromoteKeepsAAndSkipsPair() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(s.ctl.onDeckError(b))
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertFalse(s.deckA.isPaused)
        XCTAssertFalse(s.consider())
    }

    func testLateLoadReservesPlainHandoff() throws {
        let s = Rig(.init(loadDelaySec: 12))
        try s.toPreroll()
        try s.until { s.ctl.phase == .fallback }
        XCTAssertTrue(s.promoted.isEmpty)
        XCTAssertEqual(s.held, [true, false])
        XCTAssertTrue(s.released.isEmpty)
        XCTAssertEqual(s.loadCancellations, 1)
        XCTAssertFalse(s.consider())
    }

    func testDisablingDuringTransitionLetsItFinish() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.ctl.phase == .running }
        s.enabled = false
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.promoted.count, 1)
    }

    /// Дистанционное отключение (docs/RELIABILITY_7.md п. 6): начатый переход доигрывает, музыка не обрывается.
    func testRemoteOffLetsStartedTransitionPlayOutAndStopsTheNextOne() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.ctl.phase == .running }
        s.enabled = false
        s.remotelyOff = true
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.promoted.count, 1)
        XCTAssertFalse(s.released.contains { $0 === s.deckB })
        // следующий переход (другая пара) уже не начинается
        let loads = s.loads
        s.nextRef = "c"
        s.advance(1)
        XCTAssertFalse(s.consider())
        XCTAssertEqual(s.loads, loads)
    }

    /// B уже звучит, а фаза ещё прероллинг: отключение не обрывает его, переход доигрывает.
    func testRemoteOffDoesNotCutAnAudibleBDuringPreroll() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.enabled = false
        s.remotelyOff = true
        XCTAssertTrue(s.consider())
        XCTAssertNotEqual(s.ctl.phase, .idle)
        XCTAssertFalse(s.released.contains { $0 === s.deckB })
        try s.until { !s.promoted.isEmpty }
        XCTAssertEqual(s.promoted.count, 1)
    }

    /// Ещё не звучащий B при отключении снимается тихо, а новый переход не планируется.
    func testRemoteOffBeforeBStartsDropsPlanAndDoesNotPlanAgain() throws {
        let s = Rig(.init(loadDelaySec: 5))
        try s.toPreroll()
        s.enabled = false
        s.remotelyOff = true
        s.advance(step)
        XCTAssertEqual(s.ctl.phase, .idle)
        s.advance(2)
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertFalse(s.consider())
    }

    func testCancelWhileShiftSettlesKeepsBGainAndPitch() throws {
        let s = Rig(.init(loudB: -6, keyB: 2))
        try s.toPreroll()
        try s.until { s.held.count == 2 }
        // рампы B после перехода: 1 с к своей громкости и 2 с к полной (запас на шаг)
        s.advance(3.1)
        XCTAssertEqual(s.ctl.phase, .promoting)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(b.gain, 1, accuracy: 1e-6)
        s.ctl.cancel()
        s.advance(0.3, player: false)
        XCTAssertEqual(b.gain, 1, accuracy: 1e-6)
        XCTAssertEqual(s.held, [true, false])
    }

    func testBRemovedFromQueueDuringTransitionFadesOut() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.nextRef = "c"
        s.advance(step)
        XCTAssertEqual(s.ctl.phase, .idle)
        s.advance(1)
        XCTAssertTrue(s.promoted.isEmpty)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(s.released.contains { $0 === b })
    }

    func testBErrorMarksPairForCrossfadeCard() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        XCTAssertFalse(s.ctl.failedFor("a", "b"))
        s.ctl.onDeckError(try XCTUnwrap(s.deckB))
        XCTAssertTrue(s.ctl.failedFor("a", "b"))
        XCTAssertFalse(s.ctl.failedFor("a", "c"))
    }

    func testDisablingBeforeBStartsDropsPlanQuietly() throws {
        let s = Rig(.init(loadDelaySec: 5))
        try s.toPreroll()
        s.enabled = false
        s.advance(step)
        XCTAssertEqual(s.ctl.phase, .idle)
        XCTAssertEqual(s.held, [true, false])
    }

    // MARK: лесенка: cue, перемотка только тихого B, регулятор с мёртвой зоной (docs/BLEND_FIX_1211.md §8)

    /// Стартовая задержка фейкового дека по умолчанию = стартовая оценка контроллера: B уходит ровно на сетку.
    func testRigStartDelayMatchesLead() {
        XCTAssertEqual(Rig.Setup().startDelaySec, BlendController.playLeadSec)
    }

    /// B поставлен заранее (cue 0,4 с): на старте нет ни одной перемотки, фаза сразу в пределах 50 мс. Расчёт: сетка
    /// тиков даёт старт за 0,25 с до такта 0 при задержке 0,25 — ошибка 0; допуск 50 мс = пол-тика (25) + запас.
    func testCuedBStartsWithoutSeekAndInPhase() throws {
        let s = Rig(.init(seekLatencySec: 0.4, cueLatencySec: 0.4))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(b.cueTargets.count, 1)
        XCTAssertTrue(b.seekTargets.isEmpty)
        // единственная запись времени — установка на загрузке (`Rig.load`); старт её не повторил
        XCTAssertEqual(b.seeks, 1)
        // первый тик, на котором время B пошло: фазу контроллер уже промерил на этом же тике
        try s.untilRolling(b)
        XCTAssertLessThan(abs(s.ctl.phaseErrMs), 50)
        XCTAssertTrue(b.seekTargets.isEmpty)
        // задержку старта контроллер замерил (0,25 с + смещение тика) и запомнил для следующих переходов
        XCTAssertGreaterThan(s.ctl.startLatencySec, 0.2)
        XCTAssertLessThan(s.ctl.startLatencySec, 0.3)
        XCTAssertTrue(s.notes.contains { $0.hasPrefix("перемотка B (заранее): запрос → готово 400 мс") })
    }

    func testCueTimeoutFallsBackOnceWithoutPlayingOrDippingA() throws {
        let s = Rig(.init(seekLatencySec: 0.4, cueLatencySec: 5))
        try s.toPreroll()
        try s.until { s.ctl.phase == .fallback }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(b.cueTargets.count, 1)
        XCTAssertTrue(b.seekTargets.isEmpty)
        XCTAssertTrue(b.isPaused)
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertTrue(s.deckA.ramps.isEmpty)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertFalse(s.ctl.finishNow(naturalEnd: true))
        b.deliverStaleCueSuccess()
        s.advance(6, player: false)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertFalse(s.events.contains { $0.name == "TRANSITION_SECOND_DECK_STARTED" || $0.name == "TRANSITION_CUE_RESULT" })
        XCTAssertTrue(s.ctl.needsSingleDeckFallback("a", "b", on: s.deckA))
        XCTAssertFalse(s.ctl.needsSingleDeckFallback("a", "another", on: s.deckA))
        XCTAssertTrue(s.promoted.isEmpty)
    }

    func testRetiredPreloadCannotCommitOrClearANewerRequest() {
        var lease = PlaybackPreloadLease()
        let retired = lease.begin(position: 1, ref: "b")
        XCTAssertTrue(lease.owns(retired))
        lease.invalidate()
        XCTAssertFalse(lease.owns(retired))

        let next = lease.begin(position: 1, ref: "replacement")
        XCTAssertFalse(lease.owns(retired))
        lease.finish(retired)
        XCTAssertTrue(lease.owns(next))
        lease.finish(next)
        XCTAssertFalse(lease.isActive)
    }

    func testCueFailureDoesNotSurviveManualReloadOfTheSamePair() throws {
        let s = Rig(.init(cueFails: true))
        try s.toPreroll()
        try s.until { s.ctl.phase == .fallback }
        XCTAssertTrue(s.ctl.needsSingleDeckFallback("a", "b", on: s.deckA))

        let reloadedA = FakeDeck()
        reloadedA.currentTime = 60
        reloadedA.play()
        XCTAssertFalse(s.ctl.needsSingleDeckFallback("a", "b", on: reloadedA))
        XCTAssertTrue(s.ctl.consider(BlendConsider(a: "a", b: "b", deckA: reloadedA,
                                                   posMs: 60_000, durMs: s.durMs, enabled: true,
                                                   rateA: 1, linkedA: false)))
        XCTAssertEqual(s.ctl.phase, .planned)
        XCTAssertFalse(s.ctl.failedFor("a", "b"))
    }

    func testCueJustAfterEarlyEstimateStillStartsNormally() throws {
        let s = Rig(.init(cueLatencySec: 1.8))
        try s.toPreroll()
        try s.until { !(s.deckB?.cueTargets.isEmpty ?? true) }
        s.advance(1.70)
        XCTAssertFalse(s.bPlaying)
        XCTAssertEqual(s.deckA.gain, 1)
        try s.until { s.bPlaying }
        let cue = try XCTUnwrap(s.timeline.firstIndex(of: "TRANSITION_CUE_RESULT"))
        let play = try XCTUnwrap(s.timeline.firstIndex(of: "TRANSITION_SECOND_DECK_STARTED"))
        XCTAssertLessThan(cue, play)
        XCTAssertTrue(s.plainNext.isEmpty)
    }

    /// The load-time position cannot substitute for completed preroll.
    func testFailedCueStaysSilentWhileAContinuesEvenWhenBIsInPlace() throws {
        let s = Rig(.init(cueFails: true))
        try s.toPreroll()
        try s.until { s.ctl.phase == .fallback }
        let b = try XCTUnwrap(s.deckB)
        XCTAssertEqual(b.cueTargets.count, 1)
        XCTAssertTrue(b.seekTargets.isEmpty)
        XCTAssertTrue(b.isPaused)
        XCTAssertEqual(s.deckA.gain, 1)
        XCTAssertTrue(s.deckA.ramps.isEmpty)
        XCTAssertEqual(s.plainNext.count, 1)
        XCTAssertFalse(s.events.contains { $0.name == "TRANSITION_SECOND_DECK_STARTED" })
    }

    /// Слышимого B не перематываем: даже при уходе фазы на 300 мс дыры в громкости B нет, перемотки были только тихие.
    func testAudibleBIsNeverSeekedAndNeverDips() throws {
        // «Плавный»: первый толчок (такт 0,3 с) — в тихой части, одна перемотка; остальные — уже на слышимом B
        let s = Rig(.init(type: .smooth, seekLatencySec: 0.4, cueLatencySec: 0.4))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        var tickNo = 0
        var dipLoudSec = 0.0
        var longestDipLoudSec = 0.0
        while s.promoted.isEmpty {
            // каждые 1,2 с B уезжает на 300 мс (то вперёд, то назад)
            if tickNo >= 10 && (tickNo - 10) % 24 == 0 { b.nudge((tickNo - 10) % 48 == 0 ? 0.3 : -0.3) }
            s.advance(step)
            tickNo += 1
            if b.dipped && b.gain > BlendController.audibleGain {
                dipLoudSec += step
                longestDipLoudSec = max(longestDipLoudSec, dipLoudSec)
            } else {
                dipLoudSec = 0
            }
            if tickNo > 2000 { throw Timeout() }
        }
        XCTAssertTrue(b.seekGains.allSatisfy { $0 < BlendController.audibleGain }, "\(b.seekGains)")
        XCTAssertLessThanOrEqual(longestDipLoudSec, 0.06)
        XCTAssertEqual(b.seekTargets.count, 1)
    }

    /// Пока B слышен, скорость B не пишется ни разу (дрейф 2 % регулятор не гонит): ни ступенек, ни перемоток.
    func testRateOfAudibleBIsNeverWritten() throws {
        let s = Rig(.init(speedError: 1.02))
        try s.toPreroll()
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        var lastWrites = b.rateWrites
        var tickNo = 0
        var audibleTicks = 0
        while s.promoted.isEmpty {
            s.advance(step)
            tickNo += 1
            if tickNo > 2000 { throw Timeout() }
            if !s.promoted.isEmpty { break }
            if b.gain >= BlendController.audibleGain {
                audibleTicks += 1
                XCTAssertEqual(b.rateWrites, lastWrites, "скорость слышимого B менялась на тике \(tickNo)")
            }
            lastWrites = b.rateWrites
        }
        XCTAssertGreaterThan(audibleTicks, 20)
        XCTAssertTrue(b.seekTargets.isEmpty)
    }

    /// Темп перехода ровный: A на скорости не трогается вовсе, B с первого же тика стоит на темпе A и держит его.
    func testTempoIsHeldNotGlided() throws {
        let s = Rig(.init(bpmB: 124))
        try s.toPreroll()
        let plan = try XCTUnwrap(s.ctl.current).plan
        XCTAssertTrue(plan.sync)
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        let matched = b.rate
        let aWrites = s.deckA.rateWrites
        var tickNo = 0
        while s.promoted.isEmpty {
            s.advance(step)
            tickNo += 1
            if tickNo > 2000 { throw Timeout() }
            if !s.promoted.isEmpty { break }
            XCTAssertEqual(b.rate, matched, accuracy: 1e-9)
        }
        XCTAssertEqual(s.deckA.rateWrites, aWrites, "A менял скорость во время перехода")
        XCTAssertEqual(matched, plan.tempoA * plan.beatRatio / 124, accuracy: 1e-6)
    }

    /// Остановка дека пишется в журнал одной строкой на эпизод.
    func testStallOfBIsNotedOncePerEpisode() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(1)
        let b = try XCTUnwrap(s.deckB)
        XCTAssertTrue(s.events.filter { $0.name == "DECK_STALL" }.isEmpty)
        // два тика стоит (0,1 с): ошибка фазы −100 мс — меньше порога перемотки, остановка ловится по окну в 150 мс
        b.stall(0.06)
        s.advance(1.5)
        let lines = s.stalls(deck: "B")
        XCTAssertEqual(lines.count, 1, "\(s.events)")
        let ms = try XCTUnwrap(lines.first.flatMap { Int(Rig.fields($0.extra)["ms"] ?? "") })
        XCTAssertGreaterThanOrEqual(ms, 100)
        XCTAssertLessThanOrEqual(ms, 450)
        // строка несёт ID перехода и скорость дека
        XCTAssertEqual(lines.first?.id, s.ctl.traceId)
        XCTAssertNotNil(Rig.fields(lines[0].extra)["rate"])
        XCTAssertTrue(b.seekTargets.isEmpty)
        XCTAssertTrue(s.stalls(deck: "A").isEmpty)
        try s.until { s.ctl.done != nil }
        XCTAssertEqual(s.ctl.done?.stat.bClockStall, true, "переход дошёл до B, но часы B вставали")
    }

    func testBClockStallIsFalseOnlyWhenObservedAndUnknownBeforeSamples() throws {
        let running = Rig()
        try running.toPreroll()
        try running.until { running.ctl.done != nil }
        XCTAssertEqual(running.ctl.done?.stat.bClockStall, false)

        let short = Rig()
        try short.toPreroll()
        try short.until { short.bPlaying }
        try short.untilRolling(try XCTUnwrap(short.deckB))
        XCTAssertTrue(short.ctl.finishNow())
        XCTAssertNotNil(short.ctl.done)
        XCTAssertNil(short.ctl.done?.stat.bClockStall, "перешли до измеримого окна — ничего не утверждаем")
    }

    /// Остановка, которая не успела кончиться к отмене перехода, всё равно попадает в журнал.
    func testOpenStallIsFlushedOnCancel() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.advance(1)
        let b = try XCTUnwrap(s.deckB)
        b.stall(0.3)
        s.advance(0.2)
        XCTAssertTrue(s.stalls(deck: "B").isEmpty)
        s.ctl.cancel()
        XCTAssertEqual(s.stalls(deck: "B").count, 1, "\(s.events)")
    }

    // MARK: 1.0.1 — обрыв звука в момент передачи дека и журнал переходов (docs/BLEND_DIAG.md)

    /// Синк с разным BPM: с момента, как B стал слышимым, и до конца перехода (промоут, `wrapUp`, settle) скорость B не
    /// пишется ни разу. Раньше `wrapUp` писал `soundB.rate` — запись `AVPlayer.rate` на единственном слышимом деке
    /// обрывала звук на ~100 мс; при одинаковом BPM ступеньки не было.
    func testRateOfBIsNeverWrittenAfterItBecomesAudibleThroughPromoteAndWrapUp() throws {
        let s = Rig(.init(bpmB: 124))
        try s.toPreroll()
        let plan = try XCTUnwrap(s.ctl.current).plan
        XCTAssertTrue(plan.sync)
        try s.until { s.bPlaying }
        let b = try XCTUnwrap(s.deckB)
        let matched = b.rate
        XCTAssertNotEqual(matched, 1, "при разных BPM B стоит на темпе A")
        var audibleWrites: Int?
        var promotedSeen = false
        var tickNo = 0
        while !(promotedSeen && s.ctl.phase == .idle) {
            s.advance(step)
            tickNo += 1
            if tickNo > 4000 { throw Timeout() }
            if !s.promoted.isEmpty { promotedSeen = true }
            if audibleWrites == nil, b.gain >= BlendController.audibleGain { audibleWrites = b.rateWrites }
            if let writes = audibleWrites {
                XCTAssertEqual(b.rateWrites, writes, "скорость слышимого B менялась на тике \(tickNo), фаза \(s.ctl.phase)")
            }
        }
        XCTAssertNotNil(audibleWrites)
        XCTAssertEqual(s.held, [true, false])
        XCTAssertEqual(b.rate, matched, accuracy: 1e-9)
        XCTAssertEqual(b.rate, plan.tempoA * plan.beatRatio / 124, accuracy: 1e-6)
    }

    /// То же при отмене после промоута и при «Следующий» с играющим B: `cancel` / `finishNow` скорость B не пишут.
    func testCancelAndFinishNowAfterPromoteDoNotWriteRateOfB() throws {
        for finish in [false, true] {
            let s = Rig(.init(type: .echo, bpmB: 124))
            try s.toPreroll()
            let b: FakeDeck
            if finish {
                // у «Эха» передача дека близко к старту B: finishNow — сразу после старта, пока дек не передан
                try s.until { s.bPlaying }
                b = try XCTUnwrap(s.deckB)
                try s.untilRolling(b)
                XCTAssertTrue(s.promoted.isEmpty)
                let writes = b.rateWrites
                XCTAssertTrue(s.ctl.finishNow())
                s.advance(2, player: false)
                XCTAssertEqual(b.rateWrites, writes, "finishNow")
            } else {
                try s.until { !s.promoted.isEmpty }
                b = try XCTUnwrap(s.deckB)
                let writes = b.rateWrites
                s.ctl.cancel()
                s.advance(2, player: false)
                XCTAssertEqual(b.rateWrites, writes, "cancel")
            }
            XCTAssertEqual(s.ctl.phase, .idle)
        }
    }

    func testEarlyEndAndFailureOfAudiblePeerHaveSingleOwner() throws {
        for (name, ok) in try BlendTailChecks.run() { XCTAssertTrue(ok, name) }
    }

    /// «Эхо»: `promoteBar < endBar`, хвост эха A ещё звучит — A не отпускается через 300 мс после промоута, его
    /// отпускает `wrapUp` (после рампы громкости).
    func testEchoKeepsDeckAUntilWrapUp() throws {
        let s = Rig(.init(type: .echo))
        try s.toPreroll()
        let plan = try XCTUnwrap(s.ctl.current).plan
        let curves = BlendMix.curvesFor(plan, nyquist: BlendDeckAutomation.nyquist)
        XCTAssertLessThan(curves.promoteBar, curves.endBar)
        try s.until { !s.promoted.isEmpty }
        var ticks = 0
        while s.held.count == 1 {
            XCTAssertFalse(s.released.contains { $0 === s.deckA }, "A отпущен до wrapUp, тик \(ticks)")
            s.advance(step)
            ticks += 1
            if ticks > 2000 { throw Timeout() }
        }
        // дольше 300 мс: прежний таймер промоута A уже отпустил бы
        XCTAssertGreaterThan(ticks, 6)
        s.advance(BlendController.aRestSec + 0.2)
        XCTAssertTrue(s.released.contains { $0 === s.deckA })
        XCTAssertEqual(s.ctl.phase, .idle)
    }

    /// Reproduce the native host's rejected item/slot claim even while B has fresh PCM.
    func testHostRefusalDoesNotReleaseCurrentAOrComplete() throws {
        for kind in [BlendType.filter, .smooth, .bass] {
            let s = Rig(.init(type: kind))
            s.refusePromotion = true
            try s.toPreroll()
            try s.until { s.promotionAttempts == 1 }
            s.advance(1, player: false)  // includes the retired-slot cleanup deadline
            XCTAssertTrue(s.promoted.isEmpty)
            XCTAssertFalse(s.released.contains { $0 === s.deckA }, "must retain A for \(kind)")
            XCTAssertFalse(s.timeline.contains("PROMOTE_PRIMARY_DECK_SWITCHED"))
            XCTAssertFalse(s.timeline.contains("TRANSITION_COMPLETED"))
            XCTAssertTrue(s.timeline.contains("TRANSITION_FAILED"))
            let failed = try XCTUnwrap(s.events.last { $0.name == "TRANSITION_FAILED" })
            XCTAssertTrue(failed.extra.contains("reason=сменилась_дека"), failed.extra)

        }
    }

    /// Порядок событий передачи дека и один ID на весь переход; `TRANSITION_STARTED` — первым.
    func testTransitionEventsOrderAndSingleId() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.ctl.phase == .idle }
        s.advance(2)
        let names = s.timeline
        XCTAssertEqual(names.first, "TRANSITION_STARTED")
        let order = [
            "TRANSITION_STARTED", "TRANSITION_PREROLL_STARTED", "TRANSITION_PREROLL_COMPLETED",
            "TRANSITION_SECOND_DECK_STARTED", "TRANSITION_CROSSFADE_STARTED", "TRANSITION_PROMOTING_STARTED",
            "PROMOTE_STARTED", "PROMOTE_NEW_DECK_ACTIVATED", "PROMOTE_PRIMARY_DECK_SWITCHED", "release:A",
            "PROMOTE_COMPLETED", "TRANSITION_COMPLETED",
        ]
        let found = try order.map { name in try XCTUnwrap(names.firstIndex(of: name), name) }
        XCTAssertEqual(found, found.sorted(), "\(names)")
        XCTAssertEqual(names.filter { $0 == "TRANSITION_COMPLETED" }.count, 1)
        XCTAssertTrue(names.contains("TRANSITION_CROSSFADE_PROGRESS"))
        XCTAssertFalse(names.contains("TRANSITION_FAILED"))
        let ids = Set(s.events.map(\.id))
        XCTAssertEqual(ids.count, 1, "\(ids)")
        let id = try XCTUnwrap(ids.first)
        XCTAssertTrue(id.hasPrefix("t") && id.contains("-"), id)
        // каждое событие несёт длительность операции первым полем
        XCTAssertTrue(s.events.allSatisfy { $0.extra.hasPrefix("op=") })
        let ok = try XCTUnwrap(s.events.first { $0.name == "TRANSITION_PREROLL_COMPLETED" })
        XCTAssertEqual(Rig.fields(ok.extra)["ok"], "1")
    }

    /// Второй переход подряд — свой ID.
    func testEachTransitionGetsOwnId() throws {
        let s = Rig()
        try s.toPreroll()
        let first = s.ctl.traceId
        XCTAssertFalse(first.isEmpty)
        s.ctl.cancel()
        s.deckA.currentTime = 60
        s.advance(step)
        while s.ctl.phase == .planned {
            s.deckA.currentTime += 0.5
            s.advance(step)
        }
        XCTAssertNotEqual(s.ctl.traceId, first)
    }

    /// Отмена до промоута — `TRANSITION_FAILED reason=отмена`, без `TRANSITION_COMPLETED` и без событий передачи.
    func testCancelBeforePromoteEmitsTransitionFailed() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.ctl.cancel()
        s.advance(1, player: false)
        let failed = s.events.filter { $0.name == "TRANSITION_FAILED" }
        XCTAssertEqual(failed.count, 1, "\(s.timeline)")
        XCTAssertEqual(Rig.fields(failed[0].extra)["reason"], "отмена")
        XCTAssertEqual(failed[0].id, s.events[0].id)
        XCTAssertEqual(s.events.last?.name, "TRANSITION_FAILED")
        XCTAssertFalse(s.timeline.contains("TRANSITION_COMPLETED"))
        XCTAssertFalse(s.timeline.contains { $0.hasPrefix("PROMOTE") })
    }

    /// B загрузился поздно: `PREROLL_COMPLETED ok=0` и `TRANSITION_FAILED`.
    func testLateLoadEmitsPrerollFailureAndFailed() throws {
        let s = Rig(.init(loadDelaySec: 12))
        try s.toPreroll()
        try s.until { s.ctl.phase == .fallback }
        let ok = try XCTUnwrap(s.events.first { $0.name == "TRANSITION_PREROLL_COMPLETED" })
        XCTAssertEqual(Rig.fields(ok.extra)["ok"], "0")
        XCTAssertEqual(Rig.fields(ok.extra)["reason"], "таймаут_загрузки_B")
        let failed = try XCTUnwrap(s.events.first { $0.name == "TRANSITION_FAILED" })
        XCTAssertEqual(Rig.fields(failed.extra)["reason"], "таймаут_загрузки_B")
    }

    /// Строки журнала: формат снимка дека, разбор `op=`, строка события (docs/BLEND_DIAG.md).
    func testTraceFormatting() {
        let deck = BlendDeckSnapshot(
            title: "Song", artist: "Artist", ref: "sc:123", bpm: 128, pos: 61.2, dur: 184, rate: 1.067, vol: 0.84,
            state: "playing", playing: true
        )
        XCTAssertEqual(
            BlendTrace.describe(deck),
            "\"Song\" — Artist [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing"
        )
        // нет данных — так и пишем
        let bare = BlendTrace.describe(BlendDeckSnapshot(ref: "ym:7", state: "paused"))
        XCTAssertTrue(bare.contains("title=нет") && bare.contains("bpm=нет") && bare.contains("pos=нет"), bare)
        XCTAssertTrue(bare.contains("[Yandex Music ym:7]"), bare)
        XCTAssertEqual(BlendTrace.describe(BlendDeckSnapshot()), "state=none")
        var hls = deck
        hls.via = .yt
        hls.render = "нет(HLS)"
        let text = BlendTrace.describe(hls)
        XCTAssertTrue(text.contains("[SoundCloud sc:123 via YouTube Music]") && text.hasSuffix("render=нет(HLS)"), text)
        XCTAssertEqual(BlendTrace.source(of: "local:x"), "Файл local:x")
        XCTAssertEqual(BlendTrace.source(of: "weird"), "weird")

        let split = BlendTrace.splitOp("op=113 deck=B ms=113")
        XCTAssertEqual(split.op, 113)
        XCTAssertEqual(split.rest, "deck=B ms=113")
        XCTAssertEqual(BlendTrace.splitOp("op=0").rest, "")
        XCTAssertEqual(BlendTrace.splitOp("deck=A").op, 0)
        XCTAssertEqual(BlendTrace.splitOp("deck=A").rest, "deck=A")

        XCTAssertEqual(
            BlendTrace.line("PROMOTE_COMPLETED", id: "t1-00ab", sinceMs: 5200, opMs: 3, activeBefore: "A", activeAfter: "B",
                            decks: 1, a: "state=released", b: "state=playing", extra: "x=1"),
            "BLEND PROMOTE_COMPLETED id=t1-00ab +5200 op=3 active=A→B decks=1 | A: state=released | B: state=playing | x=1"
        )
        let a = BlendTrace.newId(), b = BlendTrace.newId()
        XCTAssertNotEqual(a, b)
        XCTAssertTrue(a.hasPrefix("t") && a.split(separator: "-").last?.count == 4, a)
    }

    /// Монитор рендера: дырка засчитывается, только если дек всё это время играл; пауза, старые дырки и первый отчёт
    /// нового дека — нет; перестройка графа — только посреди игры.
    func testRenderWatchCountsOnlyGapsOfPlayingDeck() {
        let watch = BlendRenderWatch()
        let dsp = NSObject()
        let id = ObjectIdentifier(dsp)
        func report(_ gaps: [BlendRenderGap] = [], prepares: Int = 0, unprepares: Int = 0) -> BlendRenderReport {
            BlendRenderReport(gaps: gaps, prepares: prepares, unprepares: unprepares)
        }
        // первый отчёт — точка отсчёта: накопленное до него не пишем
        XCTAssertTrue(watch.process(report([BlendRenderGap(endSec: 9.9, ms: 500)]), id: id, deck: "B", playing: true, now: 10).isEmpty)
        // дырка 120 мс при играющем деке
        let gap = watch.process(report([BlendRenderGap(endSec: 10.9, ms: 120)]), id: id, deck: "B", playing: true, now: 11)
        XCTAssertEqual(gap, [BlendRenderWatch.Note(name: "AUDIO_GAP", extra: "deck=B ms=120 source=tap")])
        // пауза: дек стоял, потом заиграл — длинная «дырка» между блоками не в счёт
        XCTAssertTrue(watch.process(report(), id: id, deck: "B", playing: false, now: 12).isEmpty)
        let paused = watch.process(report([BlendRenderGap(endSec: 12.95, ms: 900)]), id: id, deck: "B", playing: true, now: 13)
        XCTAssertTrue(paused.isEmpty, "\(paused)")
        // дырка, которую никто не забирал много секунд, — старая
        XCTAssertTrue(watch.process(report([BlendRenderGap(endSec: 1, ms: 300)]), id: id, deck: "B", playing: true, now: 14).isEmpty)
        // граф перестроили посреди игры
        let reset = watch.process(report(prepares: 1, unprepares: 1), id: id, deck: "B", playing: true, now: 15)
        XCTAssertEqual(reset.map(\.name), ["AUDIO_GRAPH_RESET"])
        // а на паузе — это обычный старт дека
        XCTAssertTrue(watch.process(report(prepares: 2, unprepares: 2), id: id, deck: "B", playing: false, now: 16).isEmpty)
        XCTAssertTrue(watch.process(report(prepares: 2, unprepares: 2), id: id, deck: "B", playing: true, now: 17).isEmpty)
    }

    /// `reason=` и прочие значения — без пробелов (разбор `key=value`).
    func testTraceReasonsHaveNoSpaces() throws {
        let s = Rig()
        try s.toPreroll()
        try s.until { s.bPlaying }
        s.ctl.cancel()
        let reasons = s.events.compactMap { Rig.fields($0.extra)["reason"] }
        XCTAssertFalse(reasons.isEmpty)
        XCTAssertTrue(reasons.allSatisfy { !$0.contains(" ") }, "\(reasons)")
        XCTAssertEqual(BlendTrace.name(of: .local), "Файл")
    }

    /// Хвост монитора: после `TRANSITION_COMPLETED` отчёт забирается ещё 2 с, и дыра в момент передачи дека попадает
    /// в журнал; новый переход хвост закрывает.
    func testRenderTailKeepsDrainingAfterCompletion() {
        var tail = BlendRenderTail()
        XCTAssertFalse(tail.isOpen(now: 100))
        tail.start(now: 100)
        XCTAssertTrue(tail.isOpen(now: 100.1))
        XCTAssertTrue(tail.isOpen(now: 101.9))
        XCTAssertFalse(tail.isOpen(now: 102.1))
        tail.start(now: 200)
        tail.stop()
        XCTAssertFalse(tail.isOpen(now: 200.1))

        // дыра, пришедшая после конца перехода, но внутри хвоста, засчитывается
        let watch = BlendRenderWatch()
        let id = ObjectIdentifier(NSObject())
        _ = watch.process(BlendRenderReport(), id: id, deck: "B", playing: true, now: 100)
        let late = watch.process(
            BlendRenderReport(gaps: [BlendRenderGap(endSec: 100.9, ms: 150)]), id: id, deck: "B", playing: true, now: 101
        )
        XCTAssertEqual(late, [BlendRenderWatch.Note(name: "AUDIO_GAP", extra: "deck=B ms=150 source=tap")])
    }

    /// Монитор в DSP: дырка между блоками попадает в отчёт один раз, а на замедленном деке (блоки идут реже)
    /// такая же пауза — не дырка. Кольцо после забора пустое.
    func testDspNoteBlockExpectsSlowedBlocks() throws {
        let dsp = BlendDeckDSP()
        dsp.prepare(sampleRate: 44100, channels: 2, maxFrames: 4096)
        let frames = 4096 // ≈ 93 мс
        // скорость 1×: пауза 0,3 с между блоками — дырка (≈ 0,3 − 0,093 с)
        dsp.noteBlock(frames: frames)
        Thread.sleep(forTimeInterval: 0.3)
        dsp.noteBlock(frames: frames)
        let first = dsp.takeRenderReport()
        XCTAssertEqual(first.gaps.count, 1)
        XCTAssertEqual(try XCTUnwrap(first.gaps.first).ms, 207, accuracy: 120)
        XCTAssertTrue(dsp.takeRenderReport().gaps.isEmpty, "кольцо очищено")
        // скорость 0,25×: блок такой длины приходит раз в ≈ 0,37 с, 0,3 с — в норме
        dsp.setSpeed(0.25)
        dsp.noteBlock(frames: frames)
        Thread.sleep(forTimeInterval: 0.3)
        dsp.noteBlock(frames: frames)
        XCTAssertTrue(dsp.takeRenderReport().gaps.isEmpty)
    }

    func testSemitoneRatio() {
        XCTAssertEqual(BlendController.ratio(semitones: 12), 2, accuracy: 1e-12)
        XCTAssertEqual(BlendController.ratio(semitones: 0), 1)
    }

    /// Окно «тихого B» не меньше 0,8 с и растёт с оценкой задержки перемотки (медленная сеть).
    func testQuietLookaheadGrowsWithSeekLatency() {
        XCTAssertEqual(BlendController.seekLookahead(latencyEst: 0.05), BlendController.seekLookaheadSec)
        XCTAssertEqual(BlendController.seekLookahead(latencyEst: 0.3), BlendController.seekLookaheadSec)
        XCTAssertEqual(BlendController.seekLookahead(latencyEst: 1.5), BlendController.dipSec + 3, accuracy: 1e-9)
        XCTAssertGreaterThan(BlendController.seekLookahead(latencyEst: 0.6), BlendController.seekLookaheadSec)
    }
}

@MainActor
enum BlendTailChecks {
    static func run() throws -> [(String, Bool)] {
        var checks: [(String, Bool)] = []
        let auto = Rig.Setup(type: .auto, timing: .auto, bpmA: 100, bpmB: 71)
        let maps = Rig(.init(type: .auto, timing: .auto))
        maps.deckA.currentTime = 60
        maps.consider()
        maps.upgrade("a")
        maps.consider()
        maps.upgrade("b")
        maps.consider()
        maps.consider()
        checks.append(("каждая новая карта меняет план ровно один раз до преролла",
                       maps.analysisOfA == 3 && maps.ctl.next != nil))
        let frozen = Rig(.init(type: .auto, timing: .auto))
        try frozen.toPreroll()
        let saved = frozen.ctl.current?.plan
        frozen.upgrade("a")
        frozen.upgrade("b")
        frozen.consider()
        checks.append(("обе новые карты не заменяют уже готовящийся переход",
                       saved != nil && frozen.ctl.current?.plan == saved && frozen.loads == 1 &&
                       frozen.analysisOfA == 1 && frozen.released.isEmpty))
        let firstWord = BlendVocalSnapshot(revision: 1, timing: .init(confidence: 0.9, spans: [
            .init(startMs: 100, endMs: 2600, role: .main),
        ]))
        let before = Rig(auto)
        before.deckA.currentTime = 60
        before.consider()
        before.vocalB = firstWord
        before.consider()
        before.consider()
        checks.append(("100→71, поздний текст B учитывается один раз", before.analysisOfA == 2 &&
            (before.ctl.next?.plan.inMs ?? .infinity) <= 100 && before.vocalQueries.last?.durationMs == before.analyses["b"]?.durationMs))
        before.vocalB = nil
        before.consider()
        checks.append(("снятие разметки B меняет план", before.analysisOfA == 3))

        let missing = Rig(auto)
        missing.deckA.currentTime = missing.durMs / 1000 - 1
        missing.consider()
        missing.deckA.currentTime = 60
        missing.consider()
        let skipped = missing.analysisOfA == 1 && missing.ctl.next == nil
        missing.vocalB = firstWord
        missing.consider()
        checks.append(("поздний B снимает прежний отказ", skipped && missing.analysisOfA == 2 && missing.ctl.next != nil))

        let locked = Rig(auto)
        try locked.toPreroll()
        let original = locked.ctl.current?.plan
        let queries = locked.vocalQueries.count
        locked.vocalB = firstWord
        locked.vocalSnapshot = firstWord
        locked.editSettings = { $0.ratings = [.filter: -1] }
        locked.consider()
        checks.append(("после преролла голос и оценка не меняют дек", original != nil && locked.ctl.current?.plan == original &&
            locked.ctl.phase == .prerolling && locked.loads == 1 && locked.released.isEmpty &&
            locked.analysisOfA == 1 && locked.vocalQueries.count == queries))
        locked.enabled = false
        locked.consider()
        checks.append(("явное выключение отменяет преролл", locked.ctl.current == nil && locked.released.count == 1))
        for kind in [BlendType.echo, .filter] {
            for event in ["end", "error", "refused"] {
                let s = Rig(.init(type: kind))
                try s.toPreroll()
                guard let b = s.deckB else { throw Timeout() }
                try s.until { s.deckA.nonemptyPrograms == 1 && b.outputConfirmed() }
                let name = "\(kind), \(event)"
                checks.append((name + " — до передачи обе деки на месте", s.released.isEmpty && s.promoted.isEmpty))
                switch event {
                case "error":
                    let handled = s.ctl.onDeckError(b)
                    s.advance(1, player: false)
                    checks.append((name + " — остаётся A", handled && s.released.count == 1 &&
                        s.released.first === b && b.isPaused && s.promoted.isEmpty && !s.deckA.isPaused &&
                        abs(s.deckA.gain - 1) < 1e-6))
                case "refused":
                    s.refusePromotion = true
                    let first = s.ctl.finishNow(naturalEnd: true)
                    let second = s.ctl.finishNow(naturalEnd: true)
                    s.advance(1, player: false)
                    checks.append((name + " — один запасной переход", !first && !second && s.promoted.isEmpty &&
                        s.released.isEmpty && s.plainNext.count == 1 && s.plainNext.first === b && b.isPaused))
                default:
                    let first = s.ctl.finishNow(naturalEnd: true)
                    let second = s.ctl.finishNow(naturalEnd: true)
                    s.advance(1, player: false)
                    checks.append((name + " — остаётся B", first && !second && s.promoted.count == 1 &&
                        s.promoted.first?.deck === b && !b.isPaused && s.released.count == 1 &&
                        s.released.first === s.deckA && s.deckA.isPaused))
                }
            }
        }
        return checks
    }
}
