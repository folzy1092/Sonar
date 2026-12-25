import AVFoundation
import Foundation

// Возврат скорости после сведения (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «C и D», P0). Сведение ставит дек B на темп A
// (`BlendController.heldTempo`): 1.05×, 0.97×, 0.93× — это временный коэффициент перехода, а не скорость трека.
// Раньше плеер после перехода принимал его как `rate` (`hold(false)`): B доигрывал трек на нём, кнопка показывала
// 1.05×, а следующий план брал его как `rateA` — и коэффициенты копились по цепочке A→B→C.
//
// Теперь: цель (`target`) — скорость, которую выбрал человек для трека или сессии, свой звук трека, «В темпе трека»;
// без настроек — 1×. Коэффициент сведения живёт здесь (`temporary`) только от передачи дека до возврата и никуда не
// пишется (ни в `rate` плеера, ни в звук трека, ни в синк, ни в `rateA` следующего плана).
//
// Один возврат к цели спустя delaySec: устойчивый файл без искусственного приглушения, HLS и нестабильный
// транспорт — с прежней защитой. Две записи 1.083→1.041→1.000 означали две перестройки на живом деке.
// Однократный шаг может быть слышен при большой разнице темпа, но не повторяется. PCM не измеряет звук в динамике.
// Менять в обоих местах (контракт «временный коэффициент не пишется в настройки, возврат к цели»): зеркала —
// windows/src/player/blend-rate-return.test.ts (ПК), android/app/src/main/java/com/folzy/sonar/playback/BlendRateReturn.kt
// (Android), docs/BLEND.md §6.3.

/// Fixed numeric vocabulary for exported diagnostics (not acoustic evidence).
struct RateCommandContext: Sendable {
    enum Algorithm: Int, Sendable { case unknown = 0, varispeed = 1, timeDomain = 2, other = 3 }
    enum State: Int, Sendable { case unknown = 0, paused = 1, waiting = 2, playing = 3 }
    let algorithm: Algorithm
    let state: State
    let actualRate: Float?
    let defaultRate: Float?
    static let unknown = RateCommandContext(algorithm: .unknown, state: .unknown, actualRate: nil, defaultRate: nil)
}

/// Слышимый дек глазами возврата скорости: только команды скорости и провала громкости.
@MainActor
protocol RateReturnDeck: AnyObject {
    /// Скорость, на которой дек сейчас идёт (играет — у плеера, на паузе — та, с которой он поедет).
    var playingRate: Float { get }
    var isPlaying: Bool { get }
    /// Элемент дека всё ещё текущий у своего плеера (не отпущен, не заменён новым треком).
    var isCurrent: Bool { get }
    /// У дека есть тап (файл): о звуке на новой скорости говорят блоки PCM. У HLS тапа нет — смотрим на статус плеера.
    var hasTap: Bool { get }
    /// Плеер реально играет (`timeControlStatus == .playing`), а не буферизует или ждёт.
    var isSteady: Bool { get }
    /// Скорость дека: всегда скорость «по умолчанию», у играющего — ещё и одна запись в плеер.
    func setRate(_ rate: Float)
    func softenReturn(from: Float, to: Float)
    func cancelSmoothing()
    /// Провал громкости: true — в тишину (файл: в тапе за 10 мс; HLS: `player.volume` в ноль), false — обратно
    /// (у HLS плавно).
    func duck(_ down: Bool)
    /// Когда (часы `now`) тап последний раз отдал полный блок PCM (даже тишину); 0 — не отдавал.
    var lastPCMAt: Double { get }
    /// Callback cadence at the source tap, not an acoustic gap.
    var rateCallbackNote: String? { get }
    /// Non-acoustic diagnostic: native state immediately before/after command.
    var rateCommandContext: RateCommandContext { get }
}

extension RateReturnDeck {
    func softenReturn(from: Float, to: Float) {}
    func cancelSmoothing() {}
    var rateCallbackNote: String? { nil }
    var rateCommandContext: RateCommandContext { .unknown }
}

@MainActor
final class BlendRateReturn {
    /// Через сколько секунд после конца перехода (`hold(false)`) идёт шаг к цели: A уже затих и отпущен
    /// (`BlendController.aRestSec`), момент передачи дека не трогаем.
    static let delaySec = 2.0
    private static let healthyPCMAge = 0.15
    /// Сколько ждать после начала провала до записи скорости: провал (10 мс) должен успеть дойти до выхода.
    static let duckLeadSec = 0.06
    /// Как часто смотреть, пошёл ли свежий PCM после записи.
    static let pollSec = 0.02
    /// Дольше этого провал не держим, даже если тап молчит.
    static let maxDuckSec = 0.6
    /// HLS: звук считается пошедшим не раньше чем через столько после записи (плеер перестраивает рендер 160–490 мс).
    static let hlsSettleSec = 0.3
    /// HLS: потолок провала (перестройка и сама пауза у потока длиннее, чем у файла).
    static let hlsMaxDuckSec = 1.2

    enum Phase: Equatable {
        /// Возврата нет: дек идёт на цели.
        case idle
        /// B текущий на скорости сведения, переход ещё держит деки.
        case held
        /// Переход кончился; ждем безопасного момента очередной записи.
        case waiting
        /// Громкость уходит, сейчас будет запись.
        case ducking
        /// Скорость записана: ждем подтверждение PCM / транспорта или ограничение времени.
        case writing
    }

    private(set) var phase = Phase.idle
    /// Скорость, на которой слышимый дек идёт не по цели (коэффициент сведения); nil — дек на цели.
    private(set) var temporary: Float?
    /// Слышимая скорость поменялась (кнопка скорости, экран блокировки).
    var onChange: (@MainActor () -> Void)?
    /// Свежий PCM / состояние транспорта после записи скорости, не акустический замер.
    var onNote: (@MainActor (String) -> Void)?
    struct Measurement {
        let phase: String, waitedMs: Int, from: Float, requested: Float, actual: Float, step: Int
        let protectedMute: Bool, writeMs: Int
        /// Command latency, not time until hardware emitted sound.
        let writeCallUs: Int
        let contextBefore, contextAfter: RateCommandContext
    }
    var onMeasurement: (@MainActor (Measurement) -> Void)?

    private let now: @MainActor () -> Double
    private let after: @MainActor (Double, @escaping @MainActor () -> Void) -> BlendTimer
    private let target: @MainActor () -> Float
    private var deck: (any RateReturnDeck)?
    private var timer: BlendTimer?
    /// Поколение: любая новая команда (пауза, перемотка, ручная скорость, новый трек, новый переход) его меняет,
    /// и отложенные шаги прошлого возврата ничего не делают.
    private(set) var generation = 0
    private var ducked = false
    /// Провал громкости сейчас включён (от `duck(true)` до `finish`).
    var isDucked: Bool { ducked }
    /// Признак свежего PCM после записи: блок новее записанного в момент записи скорости и не старше 0,25 с.
    private var gate = BlendRenderGate()
    private var wroteAt = 0.0
    private var writeCompletedAt = 0.0
    private var from: Float = 1
    private var requested: Float = 1
    private var returnStartedAt = 0.0
    private var rateContextBefore = RateCommandContext.unknown
    private var rateContextAfter = RateCommandContext.unknown
    // A previous slow rebuild indicates that the healthy-file fast path is not reliable this session.
    private var directWasSlow = false

    /// `target` — цель на момент записи (скорость трека / сессии, «В темпе трека», комната): берётся заново на каждом шаге.
    init(now: @escaping @MainActor () -> Double,
         after: @escaping @MainActor (Double, @escaping @MainActor () -> Void) -> BlendTimer,
         target: @escaping @MainActor () -> Float) {
        self.now = now
        self.after = after
        self.target = target
    }

    /// Скорость, которая реально звучит: для кнопки скорости, текста и экрана блокировки.
    var heard: Float { temporary ?? target() }

    /// Разница меньше 0,3 % — та же скорость (`BlendController.rateEpsRel`): писать в плеер незачем.
    nonisolated static let epsRel = 3e-3

    nonisolated static func same(_ a: Float, _ b: Float) -> Bool {
        abs(Double(a) - Double(b)) <= Double(b) * epsRel
    }

    /// Что делать со скоростью, когда переход отпустил деки (`hold(false)`) — решение плеера, вынесенное сюда, чтобы
    /// его проверял тест, а не копия.
    enum HoldEnd: Equatable {
        /// B стал текущим и идёт на коэффициенте сведения, человек скорость не менял: `transitionEnded()`, один мягкий шаг к цели.
        case returnToTarget
        /// Скорость пишет сам плеер, дек получает цель: человек менял её во время перехода, либо переход сорван и скорость
        /// дека ушла от цели больше чем на 0,3 %. Скорость дека (коэффициент сведения) целью не бывает — только `target`.
        case write(Float)
        /// Дек уже на цели.
        case keep
    }

    /// - Parameters:
    ///   - promoted: B уже стал текущим (`promote`) до конца перехода.
    ///   - userChose: человек сам менял скорость, пока шёл переход.
    ///   - deckRate: скорость слышимого дека сейчас (`player.defaultRate`).
    ///   - target: цель текущего трека (`effectiveRate`): ручная скорость, звук трека, «В темпе трека», иначе 1×.
    nonisolated static func holdEnd(promoted: Bool, userChose: Bool, deckRate: Float, target: Float) -> HoldEnd {
        if promoted && !userChose { return .returnToTarget }
        if userChose || !same(deckRate, target) { return .write(target) }
        return .keep
    }

    /// Наблюдение не управляет деком. Во время hold — фактическая скорость слышимого дека (на паузе
    /// та, с которой он продолжит), после промоута — коэффициент до возврата, затем действующая цель.
    nonisolated static func heard(heldDeck: Float?, temporary: Float?, effective: Float) -> Float {
        heldDeck ?? temporary ?? effective
    }

    // MARK: - события плеера

    /// B стал текущим (`promote`) и играет на `heard`: пока переход держит деки, только запомнить.
    func promoted(_ deck: any RateReturnDeck, heard: Float) {
        finish()
        guard !Self.same(heard, target()) else { return }
        self.deck = deck
        temporary = heard
        phase = .held
        onChange?()
    }

    /// Переход отпустил деки: начать ограниченный возврат либо обычный защищенный шаг.
    func transitionEnded() {
        guard phase == .held else { return }
        phase = .waiting
        returnStartedAt = now()
        schedule(Self.delaySec) { [weak self] in self?.step() }
    }

    /// Начинается следующий переход (`hold(true)`): прошлый возврат не ждёт — шаг сейчас, пока B ещё тихо грузится.
    /// План уже посчитан от цели (`rateA`), A должен идти на ней.
    func transitionStarting() {
        deck?.cancelSmoothing()
        guard phase == .held || phase == .waiting else { return }
        generation += 1
        cancelTimer()
        if phase == .held { returnStartedAt = now() }
        step()
    }

    /// Пауза или перемотка: сразу к цели одной записью — на паузе она тихая (только скорость «по умолчанию», плеер не
    /// запускается), при перемотке тонет в её же перестройке. Без провала громкости.
    func settle() {
        deck?.cancelSmoothing()
        if let deck, temporary != nil, deck.isCurrent {
            let goal = target()
            if goal.isFinite, goal > 0, !Self.same(deck.playingRate, goal) { deck.setRate(goal) }
        }
        finish()
    }

    /// Новый трек, новая очередь, ручная скорость: скорость ставит сам плеер, возврат забыть.
    func cancel() {
        deck?.cancelSmoothing()
        finish()
    }

    // MARK: - шаги

    private func freshFile(_ deck: any RateReturnDeck) -> Bool {
        let pcm = deck.lastPCMAt
        return deck.isCurrent && deck.isPlaying && deck.isSteady && deck.hasTap &&
            pcm > 0 && (0 ... Self.healthyPCMAge).contains(now() - pcm)
    }

    private func step() {
        guard let deck, deck.isCurrent else { return finish() }
        let goal = target()
        guard goal.isFinite, goal > 0 else { return finish() }
        if Self.same(deck.playingRate, goal) { return finish() }
        if !deck.isPlaying {
            write(goal)
            return finish()
        }
        // Evaluate freshness at the write, never during the preceding handoff. A healthy local
        // file gets one target write; do not intentionally mute a valid output or split it into steps.
        if !directWasSlow, freshFile(deck) {
            beginMeasuredWrite(goal)
            return
        }
        deck.duck(true)
        ducked = true
        phase = .ducking
        schedule(Self.duckLeadSec) { [weak self] in
            guard let self else { return }
            guard self.deck?.isCurrent == true else { return self.finish() }
            let goal = self.target()
            guard goal.isFinite, goal > 0, let deck = self.deck, !Self.same(deck.playingRate, goal) else { return self.finish() }
            self.beginMeasuredWrite(goal)
        }
    }

    private func beginMeasuredWrite(_ value: Float) {
        guard let deck, deck.isCurrent else { return finish() }
        from = deck.playingRate
        let owner = generation
        write(value)
        guard generation == owner else { return }
        if !ducked, deck.isCurrent, deck.isPlaying {
            deck.softenReturn(from: from, to: value)
        }
        phase = .writing
        schedule(Self.pollSec) { [weak self] in self?.poll() }
    }

    private func write(_ value: Float) {
        guard let deck, deck.isCurrent else { return }
        gate.reset()
        if deck.hasTap { _ = gate.accept(block: Self.ticks(deck.lastPCMAt), age: 0) }
        requested = value
        rateContextBefore = deck.rateCommandContext
        wroteAt = now()
        deck.setRate(value)
        writeCompletedAt = now()
        rateContextAfter = deck.rateCommandContext
        if temporary != nil {
            temporary = nil
            onChange?()
        }
    }

    private func poll() {
        guard let deck, deck.isCurrent else { return finish() }
        let waited = now() - wroteAt
        let fresh = confirmed(deck, waited: waited)
        let limit = deck.hasTap ? Self.maxDuckSec : Self.hlsMaxDuckSec
        guard fresh || waited >= limit - 1e-9 || !deck.isPlaying else {
            schedule(Self.pollSec) { [weak self] in self?.poll() }
            return
        }
        let slow = !fresh || waited > Self.healthyPCMAge
        if deck.hasTap, deck.isPlaying, slow { directWasSlow = true }
        let currentGeneration = generation
        let ms = Int((waited * 1000).rounded())
        let source = !deck.isPlaying ? "stopped" : fresh ? (deck.hasTap ? "pcm_fresh" : "hls_transport") : "timeout"
        let measured = Measurement(phase: source, waitedMs: ms, from: from, requested: requested,
                                   actual: deck.playingRate, step: 1, protectedMute: ducked,
                                   writeMs: Int((max(0, wroteAt - returnStartedAt) * 1000).rounded()),
                                   writeCallUs: Int((max(0, writeCompletedAt - wroteAt) * 1_000_000).rounded()),
                                   contextBefore: rateContextBefore, contextAfter: rateContextAfter)
        onMeasurement?(measured)
        let line = String(format: "%.3f→%.3f", Double(from), Double(requested))
        let missing = !fresh ? (deck.hasTap ? " (PCM не дождались)" : " (подтверждения не дождались)") : ""
        let window = deck.hasTap ? deck.rateCallbackNote ?? "tapSpanMs=unknown" : "tap=absent"
        onNote?("скорость после сведения: \(line) · \(source) через \(ms) мс · шаг=1 mute=\(ducked ? 1 : 0)\(missing) · \(window)")
        guard generation == currentGeneration else { return }
        finish()
    }

    /// Звук пошёл на новой скорости: у файла — блок PCM новее базы записи и не старше 0,25 с (`BlendRenderGate`),
    /// у HLS — плеер играет (не буферизует) и после записи прошло `hlsSettleSec`.
    private func confirmed(_ deck: any RateReturnDeck, waited: Double) -> Bool {
        if deck.hasTap {
            let pcm = deck.lastPCMAt
            // AudioTap timestamps callback entry, not publication. A callback in flight
            // during setRate() cannot confirm output after the command returned.
            guard pcm > writeCompletedAt else { return false }
            return gate.accept(block: Self.ticks(pcm), age: now() - pcm)
        }
        return deck.isSteady && waited >= Self.hlsSettleSec - 1e-9
    }

    /// Секунды часов `now` как «блок» шлюза: микросекунды, монотонно.
    private nonisolated static func ticks(_ sec: Double) -> UInt64 {
        UInt64(max(0, sec * 1e6).rounded())
    }

    private func finish() {
        generation += 1
        cancelTimer()
        if ducked {
            deck?.duck(false)
            ducked = false
        }
        deck = nil
        phase = .idle
        if temporary != nil {
            temporary = nil
            onChange?()
        }
    }

    private func schedule(_ sec: Double, _ run: @escaping @MainActor () -> Void) {
        cancelTimer()
        let token = generation
        timer = after(sec) { [weak self] in
            guard let self, self.generation == token else { return }
            self.timer = nil
            run()
        }
    }

    private func cancelTimer() {
        timer?.cancel()
        timer = nil
    }
}

/// Слышимый дек плеера для возврата: элемент B после передачи дека, его плеер и цепочка тапа (у HLS — нет).
@MainActor
final class PlayerRateDeck: RateReturnDeck {
    /// Громкость HLS возвращается за столько шагов по `hlsRampStepSec` (≈ 60 мс), а не щелчком.
    static let hlsRampSteps = 6
    static let hlsRampStepSec = 0.01

    private let player: AVQueuePlayer
    private weak var item: AVPlayerItem?
    private let dsp: BlendDeckDSP?
    /// HLS: громкость плеера до провала и задача плавного возврата.
    private var savedVolume: Float?
    private var ramp: Task<Void, Never>?

    init(player: AVQueuePlayer, item: AVPlayerItem, dsp: BlendDeckDSP?) {
        self.player = player
        self.item = item
        self.dsp = dsp
    }

    var playingRate: Float { player.rate != 0 ? player.rate : player.defaultRate }
    var isPlaying: Bool { player.rate != 0 }
    var isCurrent: Bool { item != nil && player.currentItem === item }
    var hasTap: Bool { dsp != nil }
    var isSteady: Bool { player.timeControlStatus == .playing }

    func cancelSmoothing() { dsp?.returnEdge(0) }

    func softenReturn(from: Float, to: Float) {
        guard isCurrent, item?.audioTimePitchAlgorithm == .varispeed,
              abs(player.rate - to) < 1e-5, to > 0 else { return }
        dsp?.returnEdge(Double(from) / Double(to) - 1)
    }
    func setRate(_ rate: Float) {
        guard isCurrent else { return }
        dsp?.markRateRequest()
        if abs(player.defaultRate - rate) > 1e-5 { player.defaultRate = rate }
        dsp?.setSpeed(Double(rate))
        guard player.rate != 0, abs(player.rate - rate) > 1e-5 else { return }
        if player.timeControlStatus == .playing {
            // одна запись в играющий плеер; `playImmediately` — без переоценки буфера (`automaticallyWaitsToMinimizeStalling`)
            player.playImmediately(atRate: rate)
        } else {
            // плеер буферизует (ждёт данных): `playImmediately` форсировал бы старт без буфера — обычная запись скорости
            player.rate = rate
        }
    }

    /// Файл: провал в тапе (10 мс). HLS: `player.volume` — в ноль сразу, обратно плавно (как `BlendPlayerDeck.setDip`).
    func duck(_ down: Bool) {
        if let dsp {
            dsp.setDip(down)
            return
        }
        ramp?.cancel()
        ramp = nil
        guard isCurrent else { savedVolume = nil; return }
        if down {
            if savedVolume == nil { savedVolume = player.volume }
            player.volume = 0
            return
        }
        guard let target = savedVolume else { return }
        savedVolume = nil
        let from = player.volume
        ramp = Task {
            for k in 1 ... Self.hlsRampSteps {
                try? await Task.sleep(nanoseconds: UInt64(Self.hlsRampStepSec * 1_000_000_000))
                guard !Task.isCancelled, self.isCurrent else { return }
                self.player.volume = from + (target - from) * Float(k) / Float(Self.hlsRampSteps)
            }
        }
    }

    var rateCallbackNote: String? { dsp?.pcmObservation.rateCallbackNote }
    var rateCommandContext: RateCommandContext {
        let algorithm = item?.audioTimePitchAlgorithm
        let kind: RateCommandContext.Algorithm = algorithm == nil ? .unknown
            : algorithm == .varispeed ? .varispeed : algorithm == .timeDomain ? .timeDomain : .other
        let state: RateCommandContext.State
        switch player.timeControlStatus {
        case .paused: state = .paused
        case .waitingToPlayAtSpecifiedRate: state = .waiting
        case .playing: state = .playing
        @unknown default: state = .unknown
        }
        return RateCommandContext(algorithm: kind, state: state, actualRate: player.rate, defaultRate: player.defaultRate)
    }

    var lastPCMAt: Double {
        guard let block = dsp?.latestPCMBlock, block > 0 else { return 0 }
        return BlendClock.seconds(ticks: block)
    }
}
