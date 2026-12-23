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
// Для большого возврата у стабильно рендерящегося файла — не более двух ступеней: середина по отношению
// темпов, затем текущая цель. Без искусственной тишины; между записями ждем новый PCM и интервал стабилизации.
// Для HLS, нестабильного вывода и остальных изменений сохраняется один защищенный шаг. Частых записей rate
// нет: на некоторых устройствах каждая перестраивает рендер. Ни таймлайн, ни PCM не измеряют звук в динамике.
// Менять в обоих местах (контракт «временный коэффициент не пишется в настройки, возврат к цели»): зеркала —
// windows/src/player/blend-rate-return.test.ts (ПК), android/app/src/main/java/com/folzy/sonar/playback/BlendRateReturn.kt
// (Android), docs/BLEND.md §6.3.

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
    /// Провал громкости: true — в тишину (файл: в тапе за 10 мс; HLS: `player.volume` в ноль), false — обратно
    /// (у HLS плавно).
    func duck(_ down: Bool)
    /// Когда (часы `now`) тап последний раз отдал полный блок PCM (даже тишину); 0 — не отдавал.
    var lastPCMAt: Double { get }
    /// Callback cadence at the source tap, not an acoustic gap.
    var rateCallbackNote: String? { get }
}

extension RateReturnDeck {
    var rateCallbackNote: String? { nil }
}

@MainActor
final class BlendRateReturn {
    /// Через сколько секунд после конца перехода (`hold(false)`) идёт шаг к цели: A уже затих и отпущен
    /// (`BlendController.aRestSec`), момент передачи дека не трогаем.
    static let delaySec = 2.0
    // Large DJ offsets only; manual speed changes and fixed-tempo are not targets for interpolation.
    private static let splitRange: ClosedRange<Float> = 0.06 ... 0.12
    private static let splitLead = 0.45
    private static let splitInterval = 0.45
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
    private var measurementStep = 1
    private var returnStartedAt = 0.0
    private var needsFinalWrite = false
    // Avoid adding an extra rate write on hardware that rebuilt slowly this session.
    private var splitWasSlow = false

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
        let split = deck.map(canSplit) ?? false
        schedule(split ? Self.splitLead : Self.delaySec) { [weak self] in self?.step(allowSplit: split) }
    }

    /// Начинается следующий переход (`hold(true)`): прошлый возврат не ждёт — шаг сейчас, пока B ещё тихо грузится.
    /// План уже посчитан от цели (`rateA`), A должен идти на ней.
    func transitionStarting() {
        guard phase == .held || phase == .waiting || needsFinalWrite else { return }
        generation += 1
        cancelTimer()
        // A new plan owns subsequent writes. Do not start a delayed second stage inside it.
        if needsFinalWrite { settle(); return }
        if phase == .held { returnStartedAt = now() }
        step()
    }

    /// Пауза или перемотка: сразу к цели одной записью — на паузе она тихая (только скорость «по умолчанию», плеер не
    /// запускается), при перемотке тонет в её же перестройке. Без провала громкости.
    func settle() {
        if let deck, temporary != nil, deck.isCurrent { deck.setRate(target()) }
        finish()
    }

    /// Новый трек, новая очередь, ручная скорость: скорость ставит сам плеер, возврат забыть.
    func cancel() {
        finish()
    }

    // MARK: - шаги

    private func freshFile(_ deck: any RateReturnDeck) -> Bool {
        let pcm = deck.lastPCMAt
        return deck.isCurrent && deck.isPlaying && deck.isSteady && deck.hasTap &&
            pcm > 0 && (0 ... Self.healthyPCMAge).contains(now() - pcm)
    }

    private func canSplit(_ deck: any RateReturnDeck) -> Bool {
        let goal = target()
        guard !splitWasSlow, freshFile(deck), goal.isFinite, goal > 0 else { return false }
        return Self.splitRange.contains(abs(deck.playingRate / goal - 1))
    }

    private func step(allowSplit: Bool = false) {
        guard let deck, deck.isCurrent else { return finish() }
        let goal = target()
        if Self.same(deck.playingRate, goal) || !deck.isPlaying {
            write(goal)
            return finish()
        }
        if allowSplit {
            if canSplit(deck) {
                needsFinalWrite = true
                beginMeasuredWrite(sqrt(deck.playingRate * goal), intermediate: true)
                return
            }
            // Conditions may change between the end of the overlap and the first write.
            // If not ready anymore, don't move the protected step closer to the handoff.
            let remaining = Self.delaySec - (now() - returnStartedAt)
            if remaining > 0 {
                schedule(remaining) { [weak self] in self?.step() }
                return
            }
        }
        deck.duck(true)
        ducked = true
        phase = .ducking
        schedule(Self.duckLeadSec) { [weak self] in
            guard let self else { return }
            guard self.deck?.isCurrent == true else { return self.finish() }
            self.beginMeasuredWrite(self.target(), intermediate: false)
        }
    }

    private func beginMeasuredWrite(_ value: Float, intermediate: Bool) {
        guard let deck, deck.isCurrent else { return finish() }
        from = deck.playingRate
        let owner = generation
        write(value, intermediate: intermediate)
        guard generation == owner else { return }
        phase = .writing
        schedule(Self.pollSec) { [weak self] in self?.poll() }
    }

    private func write(_ value: Float, intermediate: Bool = false) {
        guard let deck, deck.isCurrent else { return }
        gate.reset()
        if deck.hasTap { _ = gate.accept(block: Self.ticks(deck.lastPCMAt), age: 0) }
        requested = value
        wroteAt = now()
        deck.setRate(value)
        writeCompletedAt = now()
        let next: Float? = intermediate ? value : nil
        if temporary != next {
            temporary = next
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
        if deck.hasTap, deck.isPlaying, slow { splitWasSlow = true }
        let currentGeneration = generation
        let ms = Int((waited * 1000).rounded())
        let source = !deck.isPlaying ? "stopped" : fresh ? (deck.hasTap ? "pcm_fresh" : "hls_transport") : "timeout"
        let measured = Measurement(phase: source, waitedMs: ms, from: from, requested: requested,
                                   actual: deck.playingRate, step: measurementStep, protectedMute: ducked,
                                   writeMs: Int((max(0, wroteAt - returnStartedAt) * 1000).rounded()))
        onMeasurement?(measured)
        let line = String(format: "%.3f→%.3f", Double(from), Double(requested))
        let missing = !fresh ? (deck.hasTap ? " (PCM не дождались)" : " (подтверждения не дождались)") : ""
        let window = deck.hasTap ? deck.rateCallbackNote ?? "tapSpanMs=unknown" : "tap=absent"
        onNote?("скорость после сведения: \(line) · \(source) через \(ms) мс · шаг=\(measurementStep) mute=\(ducked ? 1 : 0)\(missing) · \(window)")
        guard generation == currentGeneration else { return }
        guard needsFinalWrite else { return finish() }
        measurementStep = 2
        phase = .waiting
        schedule(max(0, Self.splitInterval - waited)) { [weak self] in
            guard let self, let deck = self.deck, deck.isCurrent else { self?.finish(); return }
            self.needsFinalWrite = false
            if !slow, self.freshFile(deck) {
                self.beginMeasuredWrite(self.target(), intermediate: false)
            } else {
                self.step() // finish once with the conservative policy, never a third step
            }
        }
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
        needsFinalWrite = false
        measurementStep = 1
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

    var lastPCMAt: Double {
        guard let block = dsp?.latestPCMBlock, block > 0 else { return 0 }
        return BlendClock.seconds(ticks: block)
    }
}
