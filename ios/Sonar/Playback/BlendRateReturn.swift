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
// Одна команда транспорту. Наблюдения за PCM и HLS не управляют громкостью.
// Менять в обоих местах (контракт «временный коэффициент не пишется в настройки, возврат к цели»): зеркала —
// windows/src/player/blend-rate-return.test.ts (ПК), android/app/src/main/java/com/folzy/sonar/playback/BlendRateReturn.kt
// (Android), docs/BLEND.md §6.3.

/// Слышимый дек глазами возврата скорости: только команды скорости.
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
    /// Когда (часы `now`) тап последний раз отдал полный блок PCM (даже тишину); 0 — не отдавал.
    var lastPCMAt: Double { get }
    /// Callback cadence at the source tap, not an acoustic gap.
    var rateCallbackNote: String? { get }
}

extension RateReturnDeck {
    func softenReturn(from: Float, to: Float) {}
    func cancelSmoothing() {}
    var rateCallbackNote: String? { nil }
}

@MainActor
final class BlendRateReturn {
    /// Через сколько секунд после конца перехода (`hold(false)`) идёт шаг к цели: A уже затих и отпущен
    /// (`BlendController.aRestSec`), момент передачи дека не трогаем.
    nonisolated static let delaySec = 2.0
    /// На рендере скорость B возвращается в settleRender сразу. У AVPlayer
    /// при заметной разнице — одним шагом после задержки BlendRateReturn.
    nonisolated static func returnDelay(held: Double, target: Double, direct: Bool) -> Double {
        direct || same(Float(held), Float(target)) ? 0 : delaySec
    }

    /// Как часто смотреть, пошёл ли свежий PCM после записи.
    static let pollSec = 0.02
    // A native AVPlayer rate command can rebuild rendering. Give a transient wait
    // or stale callback at the scheduled return a bounded chance to clear; never add
    // additional rate writes, and never leave the track at the temporary rate indefinitely.
    static let readinessBudget = 0.30
    static let readyPCMAge = 0.15
    static let routeQuietSec = 0.15
    static let pcmTimeout = 0.6
    static let hlsSettleSec = 0.3
    static let hlsTimeout = 1.2

    enum Phase: Equatable {
        /// Возврата нет: дек идёт на цели.
        case idle
        /// B текущий на скорости сведения, переход ещё держит деки.
        case held
        /// Переход кончился; ждем безопасного момента очередной записи.
        case waiting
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
        let preWriteState: String, readinessWaitMs: Int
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
    /// Признак свежего PCM после записи: блок новее записанного в момент записи скорости и не старше 0,25 с.
    private var gate = BlendRenderGate()
    private var wroteAt = 0.0
    private var writeCompletedAt = 0.0
    private var from: Float = 1
    private var requested: Float = 1
    private var returnStartedAt = 0.0
    private var routeChangedAt: Double?
    private var preWriteState = "steady"
    private var readinessWaitMs = 0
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

    /// Переход отпустил деки: запланировать возврат.
    func transitionEnded() {
        guard phase == .held else { return }
        phase = .waiting
        returnStartedAt = now()
        schedule(Self.delaySec) { [weak self] in self?.step(waitForReady: true) }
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

    /// Route changes can invalidate the most recent PCM without changing item ownership.
    /// This is a short guard on a waiting return, never permission to start/rebind audio.
    func routeChanged() {
        guard phase == .held || phase == .waiting else { return }
        routeChangedAt = now()
    }

    // MARK: - шаги

    private func readiness(_ deck: any RateReturnDeck) -> String {
        let time = now()
        if let routeChangedAt, time + 1e-9 < routeChangedAt + Self.routeQuietSec { return "route_settling" }
        guard deck.isSteady else { return "transport_waiting" }
        if deck.hasTap {
            let pcm = deck.lastPCMAt
            guard pcm > (routeChangedAt ?? 0), (0 ... Self.readyPCMAge).contains(time - pcm) else { return "pcm_stale" }
        }
        return "steady"
    }

    private func step(waitForReady: Bool = false) {
        guard let deck, deck.isCurrent else { return finish() }
        let goal = target()
        guard goal.isFinite, goal > 0 else { return finish() }
        if Self.same(deck.playingRate, goal) { return finish() }
        if !deck.isPlaying {
            write(goal)
            return finish()
        }
        let state = readiness(deck)
        if waitForReady {
            let sinceDue = max(0, now() - returnStartedAt - Self.delaySec)
            let left = Self.readinessBudget - sinceDue
            if state != "steady", left > 1e-9 {
                schedule(min(Self.pollSec, left)) { [weak self] in self?.step(waitForReady: true) }
                return
            }
            readinessWaitMs = Int((sinceDue * 1000).rounded())
            preWriteState = state
        } else {
            // Next Blend transition is already planned using the target rate of A.
            // Do not defer to a stale quiet-window timer inside its handoff.
            preWriteState = "next_transition"
            readinessWaitMs = 0
        }
        beginMeasuredWrite(goal)
    }

    private func beginMeasuredWrite(_ value: Float) {
        guard let deck, deck.isCurrent else { return finish() }
        from = deck.playingRate
        let owner = generation
        write(value)
        guard generation == owner else { return }
        if deck.isCurrent, deck.isPlaying {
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
        wroteAt = now()
        deck.setRate(value)
        writeCompletedAt = now()
        if temporary != nil {
            temporary = nil
            onChange?()
        }
    }

    private func poll() {
        guard let deck, deck.isCurrent else { return finish() }
        let waited = now() - wroteAt
        let fresh = confirmed(deck, waited: waited)
        let limit = deck.hasTap ? Self.pcmTimeout : Self.hlsTimeout
        guard fresh || waited >= limit - 1e-9 || !deck.isPlaying else {
            schedule(Self.pollSec) { [weak self] in self?.poll() }
            return
        }
        let currentGeneration = generation
        let ms = Int((waited * 1000).rounded())
        let source = !deck.isPlaying ? "stopped" : fresh ? (deck.hasTap ? "pcm_fresh" : "hls_transport") : "timeout"
        let measured = Measurement(phase: source, waitedMs: ms, from: from, requested: requested,
                                   actual: deck.playingRate, step: 1, protectedMute: false,
                                   writeMs: Int((max(0, wroteAt - returnStartedAt) * 1000).rounded()),
                                   preWriteState: preWriteState, readinessWaitMs: readinessWaitMs)
        onMeasurement?(measured)
        let line = String(format: "%.3f→%.3f", Double(from), Double(requested))
        let missing = !fresh ? (deck.hasTap ? " (PCM не дождались)" : " (подтверждения не дождались)") : ""
        let window = deck.hasTap ? deck.rateCallbackNote ?? "tapSpanMs=unknown" : "tap=absent"
        onNote?("скорость после сведения: \(line) · \(source) через \(ms) мс · шаг=1 mute=0\(missing) · pre=\(preWriteState) wait_ms=\(readinessWaitMs) · \(window)")
        guard generation == currentGeneration else { return }
        finish()
    }

    /// Наблюдение после команды: у файла — блок PCM новее базы записи и не старше 0,25 с (`BlendRenderGate`),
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
        deck = nil
        routeChangedAt = nil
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
    private let player: AVQueuePlayer
    private weak var item: AVPlayerItem?
    private let dsp: BlendDeckDSP?
    private let ownsSelection: @MainActor () -> Bool

    init(player: AVQueuePlayer, item: AVPlayerItem, dsp: BlendDeckDSP?, ownsSelection: @escaping @MainActor () -> Bool) {
        self.ownsSelection = ownsSelection
        self.player = player
        self.item = item
        self.dsp = dsp
    }

    var playingRate: Float { player.rate != 0 ? player.rate : player.defaultRate }
    var isPlaying: Bool { player.rate != 0 }
    var isCurrent: Bool { ownsSelection() && item != nil && player.currentItem === item }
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

    var rateCallbackNote: String? { dsp?.pcmObservation.rateCallbackNote }

    var lastPCMAt: Double {
        guard let block = dsp?.latestPCMBlock, block > 0 else { return 0 }
        return BlendClock.seconds(ticks: block)
    }
}
