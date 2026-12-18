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
// Почему один шаг, а не плавный выезд, как на ПК (`rate-glide.ts`): у AVPlayer каждая запись скорости играющего дека
// перестраивает рендер — дек вставал на 160–490 мс на каждой ступеньке (журнал сборки 1352, «лесенка»). Глайд из N
// ступенек дал бы N дыр. Поэтому ровно одна запись, через `delaySec` после конца перехода (не в момент передачи дека,
// где раньше и был обрыв ~100 мс), под мягким провалом громкости тапа: громкость уходит за 10 мс, скорость пишется
// (`playImmediately` — без переоценки буфера), громкость возвращается, как только тап отдал свежий PCM на новой
// скорости. Худший случай — короткая мягкая тишина вместо щелчка; на паузе и при перемотке запись бесплатная.
// Менять в обоих местах: контракт для Windows и Android — в отчёте подагента C (2026-12-18).

/// Слышимый дек глазами возврата скорости: только команды скорости и провала громкости.
@MainActor
protocol RateReturnDeck: AnyObject {
    /// Скорость, на которой дек сейчас идёт (играет — у плеера, на паузе — та, с которой он поедет).
    var playingRate: Float { get }
    var isPlaying: Bool { get }
    /// Элемент дека всё ещё текущий у своего плеера (не отпущен, не заменён новым треком).
    var isCurrent: Bool { get }
    /// У дека есть тап (файл): громкость можно мягко увести вокруг записи. HLS — нет.
    var canDuck: Bool { get }
    /// Скорость дека: всегда скорость «по умолчанию», у играющего — ещё и одна запись в плеер.
    func setRate(_ rate: Float)
    /// Провал громкости тапа: true — в тишину за 10 мс, false — обратно.
    func duck(_ down: Bool)
    /// Когда (часы `now`) тап последний раз отдал непустой блок PCM; 0 — не отдавал.
    var lastPCMAt: Double { get }
}

@MainActor
final class BlendRateReturn {
    /// Через сколько секунд после конца перехода (`hold(false)`) идёт шаг к цели: A уже затих и отпущен
    /// (`BlendController.aRestSec`), момент передачи дека не трогаем.
    static let delaySec = 2.0
    /// Сколько ждать после начала провала до записи скорости: провал (10 мс) должен успеть дойти до выхода.
    static let duckLeadSec = 0.06
    /// Как часто смотреть, пошёл ли свежий PCM после записи.
    static let pollSec = 0.02
    /// Дольше этого провал не держим, даже если тап молчит.
    static let maxDuckSec = 0.6

    enum Phase: Equatable {
        /// Возврата нет: дек идёт на цели.
        case idle
        /// B текущий на скорости сведения, переход ещё держит деки.
        case held
        /// Переход кончился, ждём `delaySec`.
        case waiting
        /// Громкость уходит, сейчас будет запись.
        case ducking
        /// Скорость записана, ждём свежий PCM, чтобы вернуть громкость.
        case writing
    }

    private(set) var phase = Phase.idle
    /// Скорость, на которой слышимый дек идёт не по цели (коэффициент сведения); nil — дек на цели.
    private(set) var temporary: Float?
    /// Слышимая скорость поменялась (кнопка скорости, экран блокировки).
    var onChange: (@MainActor () -> Void)?
    /// Строка журнала: шаг сделан, через сколько пошёл звук.
    var onNote: (@MainActor (String) -> Void)?

    private let now: @MainActor () -> Double
    private let after: @MainActor (Double, @escaping @MainActor () -> Void) -> BlendTimer
    private let target: @MainActor () -> Float
    private var deck: (any RateReturnDeck)?
    private var timer: BlendTimer?
    /// Поколение: любая новая команда (пауза, перемотка, ручная скорость, новый трек, новый переход) его меняет,
    /// и отложенные шаги прошлого возврата ничего не делают.
    private(set) var generation = 0
    private var ducked = false
    private var wroteAt = 0.0
    private var from: Float = 1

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
    static let epsRel = 3e-3

    static func same(_ a: Float, _ b: Float) -> Bool {
        abs(Double(a) - Double(b)) <= Double(b) * epsRel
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

    /// Переход отпустил деки (`hold(false)`): через `delaySec` — один мягкий шаг к цели.
    func transitionEnded() {
        guard phase == .held else { return }
        phase = .waiting
        schedule(Self.delaySec) { [weak self] in self?.step() }
    }

    /// Начинается следующий переход (`hold(true)`): прошлый возврат не ждёт — шаг сейчас, пока B ещё тихо грузится.
    /// План уже посчитан от цели (`rateA`), A должен идти на ней.
    func transitionStarting() {
        guard phase == .held || phase == .waiting else { return }
        generation += 1
        cancelTimer()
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

    private func step() {
        guard let deck, deck.isCurrent else { return finish() }
        let goal = target()
        // уже на цели (плеер сам записал скорость при «Играть» после звонка и т. п.) — только выровнять «по умолчанию»
        if Self.same(deck.playingRate, goal) || !deck.isPlaying || !deck.canDuck {
            write(goal)
            return finish()
        }
        from = temporary ?? deck.playingRate
        deck.duck(true)
        ducked = true
        phase = .ducking
        schedule(Self.duckLeadSec) { [weak self] in
            guard let self else { return }
            guard self.deck?.isCurrent == true else { return self.finish() }
            self.write(self.target())
            self.phase = .writing
            self.schedule(Self.pollSec) { [weak self] in self?.poll() }
        }
    }

    private func write(_ goal: Float) {
        guard let deck else { return }
        deck.setRate(goal)
        wroteAt = now()
        if temporary != nil {
            temporary = nil
            onChange?()
        }
    }

    private func poll() {
        guard let deck else { return finish() }
        let waited = now() - wroteAt
        let fresh = deck.lastPCMAt > wroteAt
        guard fresh || waited >= Self.maxDuckSec - 1e-9 || !deck.isPlaying || !deck.isCurrent else {
            schedule(Self.pollSec) { [weak self] in self?.poll() }
            return
        }
        let ms = Int((waited * 1000).rounded())
        let line = String(format: "%.3f→%.3f", Double(from), Double(target()))
        onNote?("скорость после сведения: \(line) · звук через \(ms) мс\(fresh ? "" : " (PCM не дождались)")")
        finish()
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
    private let player: AVQueuePlayer
    private weak var item: AVPlayerItem?
    private let dsp: BlendDeckDSP?

    init(player: AVQueuePlayer, item: AVPlayerItem, dsp: BlendDeckDSP?) {
        self.player = player
        self.item = item
        self.dsp = dsp
    }

    var playingRate: Float { player.rate != 0 ? player.rate : player.defaultRate }
    var isPlaying: Bool { player.rate != 0 }
    var isCurrent: Bool { item != nil && player.currentItem === item }
    var canDuck: Bool { dsp != nil }

    func setRate(_ rate: Float) {
        if abs(player.defaultRate - rate) > 1e-5 { player.defaultRate = rate }
        dsp?.setSpeed(Double(rate))
        // одна запись в играющий плеер; `playImmediately` — без переоценки буфера (`automaticallyWaitsToMinimizeStalling`)
        if player.rate != 0, abs(player.rate - rate) > 1e-5 { player.playImmediately(atRate: rate) }
    }

    func duck(_ down: Bool) {
        dsp?.setDip(down)
    }

    var lastPCMAt: Double {
        guard let block = dsp?.latestPCMBlock, block > 0 else { return 0 }
        return BlendClock.seconds(ticks: block)
    }
}
