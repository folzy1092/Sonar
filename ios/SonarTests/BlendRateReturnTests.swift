import Foundation
import XCTest
@testable import Sonar

// Скорость после сведения (P0 2026-12-18, docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «C и D»): коэффициент перехода
// (1.05×, 0.97×, 0.93×) живёт только в переходе и возврате, `rate` плеера и `rateA` следующего плана — цель трека.
// Стенд повторяет проводку `PlaybackEngine` вокруг настоящих `BlendController` и `BlendRateReturn`:
// `promote` → `promoted`, `hold(false)` → `BlendRateReturn.holdEnd` (то самое решение, которое зовёт и `PlaybackEngine`:
// `transitionEnded` / запись цели / ничего), `hold(true)` → `transitionStarting`, пауза и перемотка → `settle`,
// новый трек / ручная скорость → `cancel`, `rateA` следующего плана — цель (`effectiveRate`), не скорость дека.
// Воспроизведение бага: до правки `hold(false)` делал `rate = player.defaultRate` — план B→C получал tempoA = 128
// вместо 121.9, дек C — 1.0185× вместо 0.97×, B доигрывал трек на 1.05×; `testChain…` и `testHoldEnd…` на этом падают
// (откат решения в `holdEnd` к скорости дека). Что `PlaybackEngine` вызывает именно `holdEnd`, видно в его `hold(_:)`.

private let step = 0.05

private struct RigTimeout: Error {}

@MainActor
private final class RateTimer: BlendTimer {
    private let onCancel: @MainActor () -> Void
    init(_ onCancel: @escaping @MainActor () -> Void) { self.onCancel = onCancel }
    func cancel() { onCancel() }
}

/// Дек для контроллера и для возврата сразу: время идёт при игре, запись скорости возвратом роняет звук на `writeStallSec`.
@MainActor
private final class Deck: BlendDeckControl, RateReturnDeck {
    enum Cmd: Equatable {
        /// Запись скорости сведением (`BlendDeckControl.rate`).
        case blend(Double)
        /// Запись скорости возвратом: `audible` — у играющего дека (в плеер), иначе только «по умолчанию».
        case back(Float, audible: Bool)
        /// Запись скорости самим плеером (человек, новый трек).
        case player(Float)
        case duck(Bool)
    }

    let name: String
    private let clock: @MainActor () -> Double
    private(set) var log: [(at: Double, cmd: Cmd)] = []
    private(set) var liveBlendWrites = 0
    private(set) var blendSeeks = 0
    private var speed = 1.0
    private var time = 0.0
    private var startWait = 0.0
    private var stallLeft = 0.0
    private var rendered = false
    private(set) var pcmAt = 0.0
    private(set) var ducked = false
    var ownTempoMediaDuration: Double?
    var startDelaySec = 0.25
    /// Перестройка рендера AVPlayer после записи скорости играющему деку.
    var writeStallSec = 0.2
    var callbackDuringWrite = false
    /// Тап молчит после записи (HLS / тап не вернулся) — PCM не придёт.
    var pcmLost = false
    var current = true
    var tap = true
    /// Плеер не выходит в `.playing` (буферизует) — для HLS признака «звук пошёл» нет.
    var neverSteady = false
    var preservesPitch = true
    private(set) var isPaused = true

    init(_ name: String, clock: @escaping @MainActor () -> Double) {
        self.name = name
        self.clock = clock
    }

    private func note(_ cmd: Cmd) { log.append((clock(), cmd)) }

    // BlendDeckControl
    var currentTime: Double {
        get { time }
        set { time = newValue }
    }
    var rate: Double {
        get { speed }
        set {
            if !isPaused { liveBlendWrites += 1 }
            speed = newValue
            note(.blend(newValue))
        }
    }
    func outputConfirmed() -> Bool { rendered && !isPaused }
    func play() {
        if isPaused { startWait = startDelaySec }
        isPaused = false
    }
    func pause() { isPaused = true; rendered = false }
    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double) {}
    func blendRamp(_ ramp: BlendRamp) {}
    func blendShift(_ ratio: Double) {}
    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        blendSeeks += 1
        time = sec
        done(0)
    }
    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        time = sec
        done(0)
    }

    // RateReturnDeck
    var playingRate: Float { Float(speed) }
    var isPlaying: Bool { !isPaused }
    var isCurrent: Bool { current }
    var hasTap: Bool { tap }
    var isSteady: Bool { !isPaused && !neverSteady && startWait <= 1e-9 && stallLeft <= 1e-9 }
    func setRate(_ rate: Float) {
        let audible = !isPaused
        speed = Double(rate)
        if audible { stallLeft = writeStallSec }
        if callbackDuringWrite { pcmAt = clock() }
        note(.back(rate, audible: audible))
    }
    func duck(_ down: Bool) {
        ducked = down
        note(.duck(down))
    }
    var lastPCMAt: Double { pcmAt }

    /// Плеер пишет скорость сам (`applyRate`, «Играть» на цели).
    func playerWrite(_ rate: Float) {
        speed = Double(rate)
        note(.player(rate))
    }

    func tick(_ dt: Double) {
        rendered = false
        guard !isPaused else { return }
        if startWait > 1e-9 { startWait -= dt; return }
        if stallLeft > 1e-9 { stallLeft -= dt; return }
        time += dt * speed
        rendered = true
        if !pcmLost { pcmAt = clock() }
    }

    var returnWrites: [Cmd] { log.map { $0.cmd }.filter { if case .back = $0 { return true } else { return false } } }
    var blendWrites: [Double] { log.compactMap { entry -> Double? in if case let .blend(r) = entry.cmd { return r } else { return nil } } }
    func cmds(after t: Double) -> [Cmd] { log.filter { $0.at > t + 1e-9 }.map { $0.cmd } }
}

/// Плеер вокруг контроллера и возврата: очередь `refs`, текущий — `refs[pos]`.
@MainActor
private final class Player: BlendHost {
    var analyses: [String: BlendAnalysis] = [:]
    var sounds: [String: BlendSound] = [:]
    var tempoTarget: BlendFixedTempoTarget?
    var keepOwnTempo = false
    var suppliedOwnTempoDuration: Double?
    var refs: [String]
    private(set) var pos = 0
    private(set) var deck: Deck!
    private(set) var decks: [Deck] = []
    private(set) var ctl: BlendController!
    private(set) var back: BlendRateReturn!
    private(set) var holds: [(at: Double, on: Bool)] = []
    private(set) var promotedAt: [Double] = []
    private(set) var notes: [String] = []
    /// Плановый `rateA` каждого перехода — что плеер передал контроллеру.
    private(set) var plannedRateA: [Double] = []
    private var ticks = 0
    private var timers: [Int: (at: Double, run: @MainActor () -> Void)] = [:]
    private var seq = 0
    private var blendHold = false
    private var promotedFlag = false
    private var userInHold = false
    /// Ручная скорость человека (`setRate`) у трека; nil — звук трека / 1×.
    private var manual: [String: Float] = [:]

    init(bpms: [Double], sounds: [String: BlendSound] = [:], tempoTarget: BlendFixedTempoTarget? = nil) {
        refs = bpms.indices.map { "t\($0)" }
        for (ref, bpm) in zip(refs, bpms) { analyses[ref] = BlendFixtures.track(ref, bpm: bpm) }
        self.sounds = sounds
        self.tempoTarget = tempoTarget
        ctl = BlendController(host: self)
        back = BlendRateReturn(
            now: { [unowned self] in self.now() },
            after: { [unowned self] sec, run in self.after(sec, run) },
            target: { [unowned self] in self.target })
        back.onNote = { [unowned self] in self.notes.append($0) }
        let first = Deck(refs[0], clock: { [unowned self] in self.now() })
        decks.append(first)
        deck = first
        first.playerWrite(target)
        first.play()
    }

    var ref: String { refs[pos] }

    /// Цель текущего трека — как `effectiveRate`: «В темпе трека», ручная скорость, свой звук, 1×.
    var target: Float {
        if let tempoTarget, let a = analyses[ref], let r = tempoTarget.rate(for: a) { return Float(r) }
        return manual[ref] ?? Float(sounds[ref]?.rate ?? 1)
    }

    /// Что видят кнопка скорости и экран блокировки (`heardRate`).
    var heard: Float { BlendRateReturn.heard(heldDeck: blendHold ? deck.playingRate : nil, temporary: back.temporary, effective: target) }

    // MARK: BlendHost

    func now() -> Double { Double(ticks) * step }
    func after(_ sec: Double, _ run: @escaping @MainActor () -> Void) -> BlendTimer {
        seq += 1
        let id = seq
        timers[id] = (now() + sec, run)
        return RateTimer { [weak self] in self?.timers[id] = nil }
    }
    func ownTempoTransitionReady() -> Bool { back.phase == .idle }
    func settings() -> BlendSettings {
        var s = BlendSettings.defaults
        s.type = .bass
        s.timing = .auto
        s.keepOwnTempo = keepOwnTempo
        return s
    }
    func analysis(_ ref: String) -> BlendAnalysis? { analyses[ref] }
    func sound(_ ref: String) -> BlendSound { sounds[ref] ?? .none }
    func load(_ ref: String, startSec: Double, done: @escaping @MainActor ((any BlendDeckControl)?) -> Void) -> (@MainActor () -> Void)? {
        let d = Deck(ref, clock: { [unowned self] in self.now() })
        d.currentTime = startSec
        d.ownTempoMediaDuration = suppliedOwnTempoDuration ?? analyses[ref].map { $0.durationMs / 1000 }
        decks.append(d)
        let timer = after(0) { done(d) }
        return { timer.cancel() }
    }
    func promote(_ deckB: any BlendDeckControl, listenedMs: Double, accepted: () -> Void) {
        let b = deckB as! Deck
        accepted()
        pos += 1
        deck = b
        // `advance` → `applyTrackSound`: новый трек, прежний возврат забыт, цель — B
        back.cancel()
        userInHold = false
        promotedFlag = true
        promotedAt.append(now())
        back.promoted(b, heard: Float(b.rate))
    }
    func release(_ released: any BlendDeckControl) {
        let d = released as! Deck
        d.pause()
        d.current = false
    }
    func hold(_ on: Bool) {
        guard on != blendHold else { return }
        blendHold = on
        holds.append((now(), on))
        if on {
            promotedFlag = false
            userInHold = false
            back.transitionStarting()
            return
        }
        let chosen = userInHold
        userInHold = false
        // то же решение, что в `PlaybackEngine.hold(_:)`
        switch BlendRateReturn.holdEnd(promoted: promotedFlag, userChose: chosen, deckRate: deck.playingRate, target: target) {
        case .returnToTarget:
            back.transitionEnded()
        case let .write(rate):
            back.cancel()
            deck.playerWrite(rate)
        case .keep:
            break
        }
        promotedFlag = false
    }
    func trace() {}
    func blendNote(_ text: String) {}

    // MARK: действия человека (как `PlaybackEngine`)

    func setRate(_ value: Float) {
        manual[ref] = value
        if blendHold {
            userInHold = true
            return
        }
        back.cancel()
        deck.playerWrite(value)
    }

    func pause() {
        if ctl.phase == .promoting { ctl.abort() } else { ctl.pause() }
        deck.pause()
        back.settle()
    }

    func resume() {
        if !blendHold, deck.isPaused { back.settle() }
        if !blendHold, !BlendRateReturn.same(deck.playingRate, target) { deck.playerWrite(target) }
        deck.play()
        ctl.resume()
    }

    func seek(_ sec: Double) {
        ctl.cancel()
        back.settle()
        deck.currentTime = sec
    }

    /// Новая очередь: другой трек с начала, на своей цели.
    func newQueue(bpm: Double) {
        ctl.abort()
        back.cancel()
        deck.pause()
        deck.current = false
        let ref = "q\(refs.count)"
        refs.append(ref)
        analyses[ref] = BlendFixtures.track(ref, bpm: bpm)
        pos = refs.count - 1
        let d = Deck(ref, clock: { [unowned self] in self.now() })
        decks.append(d)
        deck = d
        d.playerWrite(target)
        d.play()
    }

    // MARK: ход времени

    func consider() {
        let next = pos + 1 < refs.count ? refs[pos + 1] : nil
        if ctl.phase == .idle { plannedRateA.append(Double(target)) }
        ctl.consider(BlendConsider(
            a: ref, b: next, deckA: deck, posMs: deck.currentTime * 1000,
            durMs: analyses[ref]?.durationMs ?? 0, enabled: true,
            rateA: Double(target), linkedA: false, tempoTarget: tempoTarget
        ))
    }

    func advance(_ sec: Double, player: Bool = true) {
        for _ in 0 ..< Int((sec / step).rounded()) {
            ticks += 1
            for d in decks { d.tick(step) }
            if player { consider() }
            fire()
        }
    }

    func until(maxSec: Double = 90, _ done: () -> Bool) throws {
        var t = 0.0
        while !done() {
            if t > maxSec { throw RigTimeout() }
            advance(step)
            t += step
        }
    }

    /// Текущий трек — на середину, план, промотка к самому прероллу.
    func toPreroll() throws {
        // прошлый переход ещё доигрывает (`promoting`) — план следующего появится после его конца
        try until(maxSec: 30) { ctl.phase == .idle || ctl.phase == .planned }
        deck.currentTime = 60
        advance(step)
        guard ctl.phase == .planned else { throw RigTimeout() }
        while ctl.phase == .planned {
            deck.currentTime += 0.5
            advance(step)
        }
    }

    /// Целый переход до передачи дека.
    func toPromote() throws {
        let before = promotedAt.count
        try toPreroll()
        try until { promotedAt.count > before }
    }

    private func fire() {
        let limit = now() + 1e-9
        while let due = timers.filter({ $0.value.at <= limit }).min(by: { ($0.value.at, $0.key) < ($1.value.at, $1.key) }) {
            timers[due.key] = nil
            due.value.run()
        }
    }
}

/// Возврат без контроллера: один дек и часы.
@MainActor
private final class Bench {
    var ticks = 0
    var goal: Float = 1
    private var timers: [Int: (at: Double, run: @MainActor () -> Void)] = [:]
    private var seq = 0
    private(set) var changes = 0
    private(set) var notes: [String] = []
    private(set) var deck: Deck!
    private(set) var back: BlendRateReturn!

    init(heard: Float = 1.05, goal: Float = 1) {
        self.goal = goal
        deck = Deck("b", clock: { [unowned self] in self.now() })
        deck.playerWrite(heard)
        deck.play()
        back = BlendRateReturn(
            now: { [unowned self] in self.now() },
            after: { [unowned self] sec, run in
                self.seq += 1
                let id = self.seq
                self.timers[id] = (self.now() + sec, run)
                return RateTimer { [weak self] in self?.timers[id] = nil }
            },
            target: { [unowned self] in self.goal })
        back.onChange = { [unowned self] in self.changes += 1 }
        back.onNote = { [unowned self] in self.notes.append($0) }
        advance(0.5)
    }

    func now() -> Double { Double(ticks) * step }

    func advance(_ sec: Double) {
        for _ in 0 ..< Int((sec / step).rounded()) {
            ticks += 1
            deck.tick(step)
            let limit = now() + 1e-9
            while let due = timers.filter({ $0.value.at <= limit }).min(by: { ($0.value.at, $0.key) < ($1.value.at, $1.key) }) {
                timers[due.key] = nil
                due.value.run()
            }
        }
    }

    /// B передан на `heard`, переход отпустил деки.
    func ended() {
        back.promoted(deck, heard: deck.playingRate)
        back.transitionEnded()
    }
}

@MainActor
final class BlendRateReturnTests: XCTestCase {
    func testCallbackDuringRateCommandIsNotEvidenceOfPostWritePCM() {
        let s = Bench(heard: 1.05) // single, protected write
        s.deck.pcmLost = true
        s.deck.callbackDuringWrite = true
        var results: [BlendRateReturn.Measurement] = []
        s.back.onMeasurement = { results.append($0) }
        s.ended()
        s.advance(4)
        XCTAssertEqual(results.map(\.phase), ["timeout"])
        XCTAssertFalse(s.back.isDucked)
    }

    func testFreshFileRateReturnWritesTargetOnceWithoutMuting() {
        for (goal, coefficient): (Float, Float) in [(1, 1.083), (1, 0.962), (1, 1.035), (0.85, 1.077), (2, 1.077)] {
            let from = goal * coefficient
            let s = Bench(heard: from, goal: goal)
            s.deck.writeStallSec = 0.12
            var measurements: [BlendRateReturn.Measurement] = []
            s.back.onMeasurement = { measurements.append($0) }
            s.ended()
            s.advance(1.7)
            XCTAssertTrue(s.deck.returnWrites.isEmpty, "handoff window must stay untouched")
            s.advance(2)
            XCTAssertEqual(s.deck.returnWrites, [.back(goal, audible: true)])
            XCTAssertFalse(s.deck.cmds(after: 0.5).contains(.duck(true)))
            XCTAssertEqual(measurements.map(\.step), [1])
            XCTAssertEqual(measurements.first?.phase, "pcm_fresh")
            XCTAssertEqual(measurements.first?.requested, goal)
            XCTAssertEqual(s.back.heard, goal)
            XCTAssertEqual(s.back.phase, .idle)
        }
    }

    func testLosingPCMBeforeFirstStepKeepsProtectedHandoffDelay() {
        let s = Bench(heard: 1.077)
        s.ended()
        s.deck.pcmLost = true
        s.advance(1.7)
        XCTAssertTrue(s.deck.returnWrites.isEmpty)
        s.advance(1.4)
        XCTAssertEqual(s.deck.returnWrites, [.back(1, audible: true)])
        XCTAssertFalse(s.back.isDucked)
    }

    func testMissingPCMOrHLSNeverOptsIntoUnmutedSteps() {
        for hls in [false, true] {
            let s = Bench(heard: 1.077)
            s.deck.tap = !hls
            s.deck.pcmLost = !hls
            s.advance(0.3)
            var samples: [BlendRateReturn.Measurement] = []
            s.back.onMeasurement = { samples.append($0) }
            s.ended()
            s.advance(1.5)
            XCTAssertTrue(s.deck.returnWrites.isEmpty)
            s.advance(2)
            XCTAssertEqual(s.deck.returnWrites, [.back(1, audible: true)])
            XCTAssertEqual(samples.count, 1)
            XCTAssertEqual(samples.first?.phase, hls ? "hls_transport" : "timeout")
            XCTAssertEqual(samples.first?.protectedMute, true)
            XCTAssertFalse(s.back.isDucked)
        }
    }

    func testSlowDirectWriteNeverRetriesAndFutureReturnIsProtected() {
        let s = Bench(heard: 1.077)
        s.deck.writeStallSec = 0.35
        var samples: [BlendRateReturn.Measurement] = []
        s.back.onMeasurement = { samples.append($0) }
        s.ended()
        s.advance(3)
        XCTAssertEqual(samples.map(\.protectedMute), [false])
        XCTAssertEqual(s.deck.returnWrites, [.back(1, audible: true)])
        s.deck.playerWrite(1.077)
        s.ended()
        s.advance(4)
        XCTAssertEqual(samples.map(\.protectedMute), [false, true])
        XCTAssertEqual(s.deck.returnWrites.count, 2)
        XCTAssertEqual(s.deck.playingRate, 1)
    }

    func testPendingRateReturnCannotOverwriteManualSpeedNewSlotOrPause() {
        for interruption in 0 ..< 4 {
            let s = Bench(heard: 1.077)
            s.deck.writeStallSec = 0.04
            s.ended()
            s.advance(0.6)
            XCTAssertTrue(s.deck.returnWrites.isEmpty)
            switch interruption {
            case 0:
                s.back.cancel()
                s.deck.playerWrite(0.85)
            case 1:
                s.deck.current = false
            case 2:
                s.deck.pause()
                s.back.settle()
            default:
                s.back.transitionStarting()
            }
            s.advance(3)
            XCTAssertFalse(s.back.isDucked)
            XCTAssertEqual(s.back.phase, .idle)
            if interruption < 2 { XCTAssertTrue(s.deck.returnWrites.isEmpty) }
            if interruption == 0 { XCTAssertEqual(s.deck.playingRate, 0.85) }
            if interruption == 2 { XCTAssertTrue(s.deck.isPaused) }
            if interruption >= 2 { XCTAssertEqual(s.deck.returnWrites.count, 1); XCTAssertEqual(s.deck.playingRate, 1) }
        }
        // A direct write is already complete logically, but the callback monitor still owns the timer.
        let s = Bench(heard: 1.083)
        s.deck.writeStallSec = 0.5
        s.ended()
        s.advance(2.1)
        s.back.cancel()
        s.deck.playerWrite(0.85)
        s.advance(3)
        XCTAssertEqual(s.deck.returnWrites.count, 1)
        XCTAssertEqual(s.deck.playingRate, 0.85)
    }

    /// A→B→C→D: коэффициенты 1.05, 0.97, 0.93. Каждый следующий план — от цели (1×), а не от скорости, на которой
    /// дек остался после сведения; каждый B через `delaySec` после конца перехода одним шагом под провалом
    /// громкости возвращается к 1×, в момент передачи дека скорость не пишется.
    func testChainCoefficientsDoNotCarryOver() throws {
        let bpmA = 128.0
        let bpmB = bpmA / 1.05
        let bpmC = bpmB / 0.97
        let bpmD = bpmC / 0.93
        let p = Player(bpms: [bpmA, bpmB, bpmC, bpmD])
        for (k, coeff) in [1.05, 0.97, 0.93].enumerated() {
            try p.toPromote()
            let deckB = p.deck!
            XCTAssertEqual(p.ctl.done?.to, p.refs[k + 1])
            // до правки: B→C сводился от tempoA = 128 (унаследованные 1.05×) — 1.0185× вместо 0.97×
            XCTAssertEqual(deckB.blendWrites.last ?? 0, coeff, accuracy: 0.005, "B на темпе A, а не на унаследованном")
            XCTAssertEqual(p.plannedRateA.last ?? 0, 1, accuracy: 1e-9, "rateA плана — цель")
            // кнопка и экран блокировки — то, что звучит
            XCTAssertEqual(Double(p.heard), coeff, accuracy: 0.005)
            XCTAssertEqual(p.target, 1)
            // переход держит деки до конца кривых — до него скорость не трогаем
            try p.until(maxSec: 30) { p.holds.last?.on == false }
            let ended = try XCTUnwrap(p.holds.last?.at)
            XCTAssertTrue(deckB.returnWrites.isEmpty, "в момент передачи дека — без записи скорости")
            XCTAssertEqual(Double(p.heard), coeff, accuracy: 0.005)
            p.advance(BlendRateReturn.delaySec - 0.2)
            XCTAssertTrue(deckB.returnWrites.isEmpty, "в момент передачи и сразу после — без записи скорости")
            p.advance(1.0)
            let after = deckB.cmds(after: ended).filter { if case .blend = $0 { return false } else { return true } }
            XCTAssertEqual(deckB.returnWrites, [.back(1, audible: true)])
            XCTAssertTrue(after == [.back(1, audible: true)] || after == [.duck(true), .back(1, audible: true), .duck(false)])
            XCTAssertEqual(deckB.playingRate, 1)
            XCTAssertFalse(deckB.ducked)
            XCTAssertNil(p.back.temporary)
            XCTAssertEqual(p.heard, 1)
            XCTAssertEqual(p.back.phase, .idle)
        }
        XCTAssertEqual(p.notes.count, 3)
    }

    func testOwnTempoMitigationAvoidsLiveRateReturnAcrossThreeTransitions() throws {
        let p = Player(bpms: [128, 128 / 0.935, 128 / 1.083, 128 / 0.962])
        p.keepOwnTempo = true
        // This deterministic host models a source without tap; real HLS/audio
        // graph and physical headphone behavior require separate device tests.
        p.deck.tap = false
        for index in 1...3 {
            try p.toPromote()
            let b = try XCTUnwrap(p.deck)
            XCTAssertEqual(p.ref, p.refs[index])
            XCTAssertEqual(b.rate, 1)
            XCTAssertEqual(p.target, 1)
            XCTAssertEqual(p.heard, 1)
            XCTAssertNil(p.back.temporary)
            try p.until(maxSec: 30) { p.holds.last?.on == false }
            p.advance(BlendRateReturn.delaySec + 1)
            XCTAssertTrue(b.returnWrites.isEmpty)
            XCTAssertEqual(b.liveBlendWrites, 0)
            XCTAssertEqual(b.blendSeeks, 0)
            XCTAssertFalse(b.log.contains { $0.cmd == .duck(true) })
            XCTAssertEqual(p.back.phase, .idle)
        }
    }

    func testOwnTempoRespectsTrackSoundAndFixedTempoTargets() throws {
        let own = Player(bpms: [128, 128 / 0.935],
                         sounds: ["t1": BlendSound(rate: 1.1, pitch: 0, linked: true)])
        own.keepOwnTempo = true
        try own.toPromote()
        let b = try XCTUnwrap(own.deck)
        XCTAssertEqual(b.rate, 1.1, accuracy: 1e-6)
        XCTAssertFalse(b.preservesPitch)
        try own.until(maxSec: 30) { own.holds.last?.on == false }
        own.advance(BlendRateReturn.delaySec + 1)
        XCTAssertEqual(b.blendWrites.count, 1, "paused target setup only")
        XCTAssertEqual(b.liveBlendWrites, 0)
        XCTAssertTrue(b.returnWrites.isEmpty)
        let target = try XCTUnwrap(BlendFixedTempoTarget(BlendFixtures.track("t0", bpm: 128), effectiveRate: 1))
        let fixed = Player(bpms: [128, 128 / 1.05], tempoTarget: target)
        fixed.keepOwnTempo = true
        try fixed.toPromote()
        let d = try XCTUnwrap(fixed.deck)
        XCTAssertEqual(d.rate, 1.05, accuracy: 1e-6)
        try fixed.until(maxSec: 30) { fixed.holds.last?.on == false }
        fixed.advance(BlendRateReturn.delaySec + 1)
        XCTAssertEqual(d.liveBlendWrites, 0)
        XCTAssertTrue(d.returnWrites.isEmpty)
        XCTAssertTrue(d.preservesPitch)
    }

    func testOwnTempoToggleDoesNotRetunePrerollAlreadyInFlight() throws {
        let p = Player(bpms: [128, 128 / 0.935])
        p.keepOwnTempo = true
        try p.toPreroll()
        p.keepOwnTempo = false
        try p.until { !p.promotedAt.isEmpty }
        let b = try XCTUnwrap(p.deck)
        XCTAssertEqual(b.rate, 1)
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertTrue(b.returnWrites.isEmpty)
        XCTAssertEqual(b.liveBlendWrites, 0)
    }

    func testOwnTempoWaitsForPreviousLegacyReturnRatherThanForcingIt() throws {
        let p = Player(bpms: [128, 128 / 0.935, 128 / 1.083])
        // Existing transition is deliberately legacy. Enable only after B owns output.
        try p.toPromote()
        let oldB = try XCTUnwrap(p.deck)
        XCTAssertNotNil(p.back.temporary)
        p.keepOwnTempo = true
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.deck.currentTime = 60
        p.advance(0.1)
        XCTAssertTrue(oldB.returnWrites.isEmpty, "next diagnostic plan must not force old return early")
        XCTAssertEqual(p.back.phase, .waiting)
        XCTAssertFalse(p.ctl.isActive)
        XCTAssertNotEqual(p.ctl.phase, .prerolling)
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertEqual(oldB.returnWrites.count, 1, "the previous legacy transition owns its original return")
        XCTAssertEqual(p.back.phase, .idle)
        try p.toPromote()
        let newB = try XCTUnwrap(p.deck)
        XCTAssertEqual(newB.rate, 1)
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertTrue(newB.returnWrites.isEmpty)
    }

    func testOwnTempoRejectsVerifiedShorterNativeBWithoutStartingIt() throws {
        let p = Player(bpms: [128, 128 / 0.935])
        p.keepOwnTempo = true
        p.suppliedOwnTempoDuration = 0.1 // analysis says full song; actual prepared asset is too short
        let a = try XCTUnwrap(p.deck)
        try p.toPreroll()
        try p.until { p.ctl.phase == .fallback || p.ctl.failedFor("t0", "t1") }
        XCTAssertEqual(p.ref, "t0")
        XCTAssertEqual(p.deck === a, true)
        XCTAssertTrue(p.promotedAt.isEmpty)
        let rejectedB = try XCTUnwrap(p.decks.last)
        XCTAssertFalse(rejectedB === a)
        XCTAssertTrue(rejectedB.isPaused)
        XCTAssertEqual(rejectedB.liveBlendWrites, 0)
    }

    /// Своя скорость B 1.1 и связанный тон: B сводится на 1.05 (темп A), возвращается к 1.1; тон едет со скоростью.
    func testOwnSoundTargetAndLinkedPitch() throws {
        let p = Player(bpms: [128, 128 / 1.05], sounds: ["t1": BlendSound(rate: 1.1, pitch: 0, linked: true)])
        try p.toPromote()
        let deckB = p.deck!
        XCTAssertEqual(deckB.rate, 1.05, accuracy: 0.005)
        XCTAssertFalse(deckB.preservesPitch)
        XCTAssertEqual(Double(p.heard), 1.05, accuracy: 0.005)
        XCTAssertEqual(PlaybackEngine.displayRate(p.heard), 1.05)
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertEqual(deckB.returnWrites, [.back(1.1, audible: true)])
        XCTAssertEqual(deckB.playingRate, 1.1)
        XCTAssertFalse(deckB.preservesPitch, "возврат связь тона не трогает")
        XCTAssertEqual(PlaybackEngine.displaySemitones(rate: p.heard, pitch: 0, linked: true),
                       TrackSound.linkedSemitones(1.1), accuracy: 1e-4)
    }

    /// «В темпе трека»: B играет на своей зафиксированной скорости — это и есть цель, возврата нет.
    func testFixedTempoKeepsLockedRateWithoutReturn() throws {
        let target = try XCTUnwrap(BlendFixedTempoTarget(BlendFixtures.track("t0", bpm: 128), effectiveRate: 1))
        let p = Player(bpms: [128, 128 / 1.05], tempoTarget: target)
        try p.toPromote()
        let deckB = p.deck!
        XCTAssertEqual(deckB.rate, 1.05, accuracy: 1e-5)
        XCTAssertEqual(Double(p.target), 1.05, accuracy: 1e-5)
        XCTAssertNil(p.back.temporary)
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertTrue(deckB.returnWrites.isEmpty)
        XCTAssertFalse(deckB.log.contains { $0.cmd == .duck(true) })
        XCTAssertEqual(deckB.rate, 1.05, accuracy: 1e-5)
    }

    /// Ручная скорость во время перехода (A ещё текущий): относится к A; B после перехода — на своей цели, не 1.05.
    func testManualRateDuringTransitionDoesNotLeakToB() throws {
        let p = Player(bpms: [128, 128 / 1.05])
        try p.toPreroll()
        // на преролле смена `rateA` пересобрала бы план — меняем, когда B уже звучит
        try p.until { p.ctl.phase == .running }
        let actualBeforeChoice = p.deck.playingRate
        p.setRate(1.25)
        XCTAssertEqual(p.target, 1.25)
        XCTAssertEqual(p.heard, actualBeforeChoice)
        XCTAssertNotEqual(p.heard, p.target)
        try p.until { !p.promotedAt.isEmpty }
        let deckB = p.deck!
        XCTAssertEqual(p.target, 1)
        try p.until(maxSec: 30) { p.holds.last?.on == false }
        p.advance(BlendRateReturn.delaySec + 1)
        XCTAssertEqual(deckB.playingRate, 1)
        XCTAssertNil(p.back.temporary)
    }

    /// Ручная скорость во время возврата: возврат забыт (и провал снят), звучит выбор человека.
    func testManualRateDuringReturnCancelsIt() {
        for wait in [1.0, BlendRateReturn.delaySec + 0.05] {
            let s = Bench()
            s.deck.neverSteady = true
            s.ended()
            s.advance(wait)
            s.back.cancel()
            s.deck.playerWrite(1.25)
            s.advance(3)
            XCTAssertEqual(s.deck.playingRate, 1.25)
            XCTAssertFalse(s.deck.ducked)
            XCTAssertFalse(s.deck.returnWrites.contains(.back(1, audible: true)))
            XCTAssertEqual(s.back.phase, .idle)
        }
    }

    /// Пауза во время ожидания и во время провала: скорость к цели тихо, дек не запускается, провал снят.
    func testPauseDuringReturnSettlesSilentlyAndStaysPaused() {
        for wait in [1.0, BlendRateReturn.delaySec + 0.05] {
            let s = Bench()
            s.deck.neverSteady = true
            s.ended()
            s.advance(wait)
            s.deck.pause()
            s.back.settle()
            s.advance(3)
            XCTAssertTrue(s.deck.isPaused, "пауза не снимается")
            XCTAssertEqual(s.deck.returnWrites, [.back(1, audible: false)])
            XCTAssertFalse(s.deck.ducked)
            XCTAssertEqual(s.deck.playingRate, 1)
            XCTAssertNil(s.back.temporary)
        }
    }

    /// Пауза и «Играть» в стенде плеера: после продолжения — цель, без второй записи возврата.
    func testPauseResumeDuringReturnInPlayer() throws {
        let p = Player(bpms: [128, 128 / 1.05])
        try p.toPromote()
        let deckB = p.deck!
        p.advance(0.5)
        p.pause()
        p.advance(3, player: false)
        XCTAssertTrue(deckB.isPaused)
        p.resume()
        p.advance(3)
        XCTAssertEqual(deckB.returnWrites, [.back(1, audible: false)])
        XCTAssertEqual(deckB.playingRate, 1)
        XCTAssertFalse(deckB.isPaused)
    }

    /// Перемотка во время возврата: одна запись в той же перестройке, без отдельного провала.
    func testSeekDuringReturnWritesOnceWithoutDuck() throws {
        let p = Player(bpms: [128, 128 / 1.05])
        try p.toPromote()
        let deckB = p.deck!
        p.advance(1)
        let pos = deckB.currentTime
        p.seek(pos + 30)
        p.advance(3)
        XCTAssertEqual(deckB.returnWrites, [.back(1, audible: true)])
        XCTAssertFalse(deckB.log.contains { $0.cmd == .duck(true) })
        XCTAssertGreaterThan(deckB.currentTime, pos + 30)
    }

    /// Отмена перехода до передачи дека: A остаётся на своей скорости, цель B (свой звук 1.1) к нему не применяется.
    func testCancelBeforePromoteKeepsA() throws {
        let p = Player(bpms: [128, 128 / 1.05], sounds: ["t1": BlendSound(rate: 1.1, pitch: 0, linked: false)])
        let deckA = p.deck!
        try p.toPreroll()
        try p.until { p.decks.count > 1 && p.decks[1].isPlaying }
        p.seek(deckA.currentTime)
        p.advance(3, player: false)
        XCTAssertTrue(p.promotedAt.isEmpty)
        XCTAssertTrue(p.deck === deckA)
        XCTAssertEqual(deckA.playingRate, 1)
        XCTAssertTrue(deckA.returnWrites.isEmpty)
        XCTAssertNil(p.back.temporary)
        XCTAssertEqual(p.heard, 1)
    }

    /// Новая очередь во время ожидания: старый дек не получает записей, новый трек — на своей цели.
    func testNewQueueCancelsPendingReturn() throws {
        let p = Player(bpms: [128, 128 / 1.05])
        try p.toPromote()
        let deckB = p.deck!
        p.advance(0.5)
        p.newQueue(bpm: 100)
        p.advance(3, player: false)
        XCTAssertTrue(deckB.returnWrites.isEmpty)
        XCTAssertFalse(deckB.ducked)
        XCTAssertEqual(p.deck.playingRate, 1)
        XCTAssertNil(p.back.temporary)
    }

    /// Следующий переход начинается раньше возврата (`hold(true)`): шаг сразу, с провалом; план следующего — от цели.
    func testNextTransitionBeforeReturnFinishesItFirst() {
        let s = Bench()
        s.ended()
        s.advance(0.5)
        let started = s.now()
        s.back.transitionStarting()
        XCTAssertEqual(s.back.phase, .writing)
        s.advance(1)
        XCTAssertEqual(s.deck.cmds(after: started - step / 2), [.back(1, audible: true)])
        XCTAssertEqual(s.back.phase, .idle)
        XCTAssertNil(s.back.temporary)
        // прошлый таймер ожидания (`delaySec`) не стреляет второй раз
        s.advance(BlendRateReturn.delaySec)
        XCTAssertEqual(s.deck.returnWrites.count, 1)
    }

    /// HLS (тапа нет): тот же провал громкости, одна запись; громкость возвращается, когда плеер играет и после записи
    /// прошло `hlsSettleSec` — раньше скорость писалась в звучащий дек без провала (обрыв 100–500 мс).
    func testHLSDeckDucksAroundWriteAndReleasesAfterSettle() throws {
        let s = Bench()
        s.deck.tap = false
        s.ended()
        s.advance(BlendRateReturn.delaySec + 1.5)
        XCTAssertEqual(s.deck.cmds(after: 0.5), [.duck(true), .back(1, audible: true), .duck(false)])
        let wrote = try XCTUnwrap(s.deck.log.first { if case .back = $0.cmd { return true } else { return false } }?.at)
        let released = try XCTUnwrap(s.deck.log.last { $0.cmd == .duck(false) }?.at)
        XCTAssertGreaterThanOrEqual(released - wrote, BlendRateReturn.hlsSettleSec - 1e-9, "до 0,3 с после записи громкость не возвращается")
        XCTAssertLessThan(released - wrote, BlendRateReturn.hlsMaxDuckSec)
        XCTAssertFalse(s.deck.ducked)
        XCTAssertEqual(s.back.phase, .idle)
        XCTAssertFalse(s.notes.last?.contains("не дождались") == true)
    }

    /// HLS: плеер не выходит в `.playing` — провал снимается по потолку `hlsMaxDuckSec`, в журнале «звук не дождались».
    func testHLSDuckReleasedOnTimeoutWhenNeverSteady() throws {
        let s = Bench()
        s.deck.tap = false
        s.ended()
        s.deck.neverSteady = true
        s.advance(BlendRateReturn.delaySec + BlendRateReturn.duckLeadSec + BlendRateReturn.hlsMaxDuckSec + 0.3)
        let wrote = try XCTUnwrap(s.deck.log.first { if case .back = $0.cmd { return true } else { return false } }?.at)
        let released = try XCTUnwrap(s.deck.log.last { $0.cmd == .duck(false) }?.at)
        XCTAssertGreaterThanOrEqual(released - wrote, BlendRateReturn.hlsMaxDuckSec - 1e-9)
        XCTAssertFalse(s.deck.ducked)
        XCTAssertEqual(s.back.phase, .idle)
        XCTAssertTrue(s.notes.last?.contains("timeout") == true)
    }

    /// Файл: блок PCM, пришедший не после записи скорости, громкость не возвращает — ждём блок новее базы (перестройка
    /// рендера 0,5 с: пока тап молчит, провал держится).
    func testTapDuckHeldUntilPCMNewerThanWrite() throws {
        let s = Bench()
        s.deck.neverSteady = true // exercise the conservative path
        s.deck.writeStallSec = 0.5
        s.ended()
        s.advance(BlendRateReturn.delaySec + BlendRateReturn.duckLeadSec + 0.2)
        XCTAssertTrue(s.deck.ducked, "после записи тап молчит — провал держится")
        s.advance(1)
        XCTAssertFalse(s.deck.ducked)
        let wrote = try XCTUnwrap(s.deck.log.first { if case .back = $0.cmd { return true } else { return false } }?.at)
        let released = try XCTUnwrap(s.deck.log.last { $0.cmd == .duck(false) }?.at)
        XCTAssertGreaterThanOrEqual(released - wrote, 0.5 - 1e-9)
        XCTAssertFalse(s.notes.last?.contains("не дождались") == true)
    }

    /// Тап не отдал PCM: провал всё равно снимается через `maxDuckSec`, в журнале — «не дождались».
    func testDuckReleasedOnTimeoutWithoutPCM() {
        let s = Bench()
        s.deck.pcmLost = true
        s.ended()
        s.advance(BlendRateReturn.delaySec)
        s.advance(BlendRateReturn.duckLeadSec + BlendRateReturn.maxDuckSec + 0.1)
        XCTAssertFalse(s.deck.ducked)
        XCTAssertEqual(s.back.phase, .idle)
        XCTAssertTrue(s.notes.last?.contains("не дождались") == true)
    }

    /// Слышимая скорость (кнопка, экран блокировки, часы текста) в каждый момент: передача → ожидание → провал →
    /// запись → после.
    func testHeardRateEachMoment() {
        let s = Bench()
        s.deck.neverSteady = true
        s.back.promoted(s.deck, heard: 1.05)
        XCTAssertEqual(s.back.heard, 1.05)
        XCTAssertEqual(s.back.phase, .held)
        s.back.transitionEnded()
        s.advance(1)
        XCTAssertEqual(s.back.heard, 1.05)
        s.advance(BlendRateReturn.delaySec - 1)
        XCTAssertEqual(s.back.phase, .ducking)
        XCTAssertEqual(s.back.heard, 1.05, "пока скорость не записана, звучит прежняя")
        s.advance(0.1)
        XCTAssertEqual(s.back.heard, 1)
        s.advance(1)
        XCTAssertEqual(s.back.heard, 1)
        XCTAssertEqual(s.changes, 2)
    }

    /// Разница в пределах 0,3 % — не возврат: ни временной скорости, ни команд.
    func testTinyDifferenceIsNotTemporary() {
        let s = Bench(heard: 1.002)
        s.ended()
        s.advance(BlendRateReturn.delaySec + 1)
        XCTAssertNil(s.back.temporary)
        XCTAssertTrue(s.deck.returnWrites.isEmpty)
        XCTAssertEqual(s.changes, 0)
    }

    /// Решение на `hold(false)`: коэффициент сведения (скорость дека) целью не бывает. Откат к `player.defaultRate`
    /// (`.write(1.05)`) ломает первую строку.
    func testHoldEndNeverAdoptsDeckRateAsTarget() {
        // B текущий на 1.05×, человек скорость не менял: возврат к цели, а не запись скорости дека
        XCTAssertEqual(BlendRateReturn.holdEnd(promoted: true, userChose: false, deckRate: 1.05, target: 1), .returnToTarget)
        // человек менял скорость в переходе — пишется его выбор (цель), не 1.05
        XCTAssertEqual(BlendRateReturn.holdEnd(promoted: true, userChose: true, deckRate: 1.05, target: 1.25), .write(1.25))
        // переход сорван, A играл дальше и ушёл от цели — A получает цель
        XCTAssertEqual(BlendRateReturn.holdEnd(promoted: false, userChose: false, deckRate: 1.05, target: 1), .write(1))
        // дек уже на цели (в пределах 0,3 %) — ничего
        XCTAssertEqual(BlendRateReturn.holdEnd(promoted: false, userChose: false, deckRate: 1.002, target: 1), .keep)
        // что бы ни было, `.write` несёт цель
        for promoted in [false, true] {
            for chose in [false, true] {
                for deckRate: Float in [0.93, 1, 1.05] {
                    if case let .write(r) = BlendRateReturn.holdEnd(promoted: promoted, userChose: chose, deckRate: deckRate, target: 1.1) {
                        XCTAssertEqual(r, 1.1)
                    }
                }
            }
        }
    }

    /// Кнопка/часы показывают слышимое, даже когда в редакторе уже выбран следующий коэффициент.
    /// При фиксированном темпе после возврата показывается эффективная скорость режима, а не настройка 1×.
    func testAudibleRateSeparatesHeldDeckPendingReturnAndEffectiveTarget() {
        XCTAssertEqual(BlendRateReturn.heard(heldDeck: 0.93, temporary: nil, effective: 1.25), 0.93)
        XCTAssertEqual(BlendRateReturn.heard(heldDeck: 1.05, temporary: 0.97, effective: 1.25), 1.05)
        XCTAssertEqual(BlendRateReturn.heard(heldDeck: nil, temporary: 0.97, effective: 1.25), 0.97)
        XCTAssertEqual(BlendRateReturn.heard(heldDeck: nil, temporary: nil, effective: 1.09), 1.09)
    }

    /// Человек менял скорость, пока B уже текущий, а переход ещё держит деки: на конце — его выбор, возврата нет.
    func testCancelWhileHeldThenEndDoesNothing() {
        let s = Bench()
        s.deck.neverSteady = true
        s.back.promoted(s.deck, heard: 1.05)
        s.back.cancel()
        s.back.transitionEnded()
        s.advance(BlendRateReturn.delaySec + 1)
        XCTAssertTrue(s.deck.returnWrites.isEmpty)
        XCTAssertEqual(s.back.phase, .idle)
    }
}
