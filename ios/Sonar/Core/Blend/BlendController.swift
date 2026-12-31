import Foundation
import Observation

// Контроллер сведения на iPhone (docs/BLEND.md §6, §13) — порт `windows/src/player/blend/controller.svelte.ts`,
// менять — в обоих местах и в тестах (`BlendControllerTests` ↔ `controller.test.ts`).
//
// Отличия от ПК: кривые не кладутся рампами по часам, а считаются в деке по времени файла (`BlendDeckProgram`),
// поэтому нет `schedule` / `freeze`; при уходе фазы B — перемотка деком (`blendSeek`: свой провал громкости 10 мс
// поверх кривых, не рамп — они «держатся» и перебили бы программу), но только пока B тихий; слышимый B — только
// медленной подстройкой скорости с мёртвой зоной; молчащий B ставится на место заранее (`blendCue`); свой звук
// трека B (`sound`) берётся сразу.

enum BlendPhase: String, Sendable {
    case idle, planned, prerolling, running, promoting, fallback
}

/// Свой звук трека (`track_pref.sound`): скорость, тон в полутонах, связана ли высота со скоростью.
struct BlendSound: Hashable, Sendable {
    var rate: Double
    var pitch: Double
    var linked: Bool

    static let none = BlendSound(rate: 1, pitch: 0, linked: false)
}

@MainActor
protocol BlendTimer: AnyObject {
    func cancel()
}

/// Evidence must be newer than the first observation of this active play/seek
/// generation. A preroll callback or an advancing player clock isn't enough.
struct BlendRenderGate {
    private var baseline: UInt64?

    mutating func reset() { baseline = nil }

    mutating func accept(block: UInt64, age: Double) -> Bool {
        guard let baseline else {
            self.baseline = block
            return false
        }
        // Staying in AVPlayer's .playing isn't evidence once callbacks stop.
        return block > baseline && (0...0.25).contains(age)
    }
}

/// Дек плеера глазами контроллера: элемент со временем и скоростью плюс цепочка сведения.
@MainActor
protocol BlendDeckControl: AnyObject {
    var currentTime: Double { get set }
    var rate: Double { get set }
    /// Скорость без смены высоты (у связанного трека — как пластинка).
    var preservesPitch: Bool { get set }
    var isPaused: Bool { get }
    /// Fresh nonempty PCM from this generation, not just play() or an AVPlayer seek.
    func outputConfirmed() -> Bool
    func play()
    func pause()
    /// Новая программа кривых (nil — дек снова обычный).
    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double)
    func blendRamp(_ ramp: BlendRamp)
    /// Сдвиг тона сведения, множитель частоты.
    func blendShift(_ ratio: Double)
    /// Перемотка B в фазу: провал громкости (отдельно от кривых и рамп), перемотка на `sec`, громкость назад.
    /// `done` — когда перемотка кончилась (на главном акторе): задержка от запроса, с; nil — перемотка не вышла
    /// (элемент не готов или её отменила другая).
    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void)
    /// Optional commit-time authorization for async prepared renderer replacement. Legacy
    /// AVPlayer seeks keep their existing admission policy; the native renderer must recheck.
    func blendSeek(toSec sec: Double, ifStillQuiet: @escaping @MainActor @Sendable () -> Bool,
                   done: @escaping @MainActor @Sendable (Double?) -> Void)
    /// Confirm the paused B's cue position and completed media preroll. On success
    /// return seek latency (zero if already positioned); do not include preroll time.
    /// Nil means readiness could not be established for this item.
    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void)
}

extension BlendDeckControl {
    func blendSeek(toSec sec: Double, ifStillQuiet: @escaping @MainActor @Sendable () -> Bool,
                   done: @escaping @MainActor @Sendable (Double?) -> Void) {
        blendSeek(toSec: sec, done: done)
    }
}

@MainActor
protocol BlendHost: AnyObject {
    /// Монотонные часы, с.
    func now() -> Double
    func after(_ sec: Double, _ run: @escaping @MainActor () -> Void) -> BlendTimer
    func settings() -> BlendSettings
    /// Готовый анализ или nil (тогда хозяин сам ставит трек в очередь анализа).
    func analysis(_ ref: String) -> BlendAnalysis?
    /// Только уже загруженная карта. Не запрашивает на каждом тике анализ заново.
    func analysisVersion(_ ref: String) -> Int?
    func sound(_ ref: String) -> BlendSound
    /// Загрузить трек во второй дек на паузе с позиции `startSec`; nil — не вышло.
    /// Пока done не пришел, отмена принадлежит только этой подготовке, не текущей деке.
    func load(_ ref: String, startSec: Double, done: @escaping @MainActor ((any BlendDeckControl)?) -> Void) -> (@MainActor () -> Void)?
    /// Call accepted exactly once, synchronously, after checking ownership and immediately before committing.
    /// A rejected/stale preload must not retire A or publish a successful transition.
    func promote(_ deck: any BlendDeckControl, listenedMs: Double, accepted: () -> Void)
    /// Дек больше не нужен: остановить (хвост эха уже отзвучал или срезан рампой).
    /// Сброс DSP принадлежит плееру и выполняется после остановки уходящей деки.
    func release(_ deck: any BlendDeckControl)
    /// Retire B and let the normal queue path open the next item.
    func preparePlainNext(_ deck: any BlendDeckControl)
    /// Выравниватель громкости не трогает деки, пока идёт переход.
    func hold(_ on: Bool)
    /// Каждый тик контроллера (50 мс): хозяин пишет журнал перехода сам, не чаще, чем нужно.
    func trace()
    /// Строка журнала от контроллера (перемотки, остановки деков). По умолчанию — `CrashLog.note`.
    func blendNote(_ text: String)
    /// Событие перехода (docs/BLEND_DIAG.md): `name` — `TRANSITION_STARTED`, `PROMOTE_COMPLETED`, `DECK_STALL` …;
    /// `extra` — поля через пробел, первым идёт `op=<мс>` (сколько длилась операция). ID перехода и время от его
    /// начала хозяин берёт у контроллера (`traceId`, `traceStartedAt`), снимок деков дописывает сам. По умолчанию — ничего.
    func blendEvent(_ name: String, _ extra: String)
    /// Сведение отключено дистанционно (`RemoteFlags`, docs/RELIABILITY_7.md п. 6): уже слышный B доигрывает, новый
    /// переход не начинается. Настройку пользователя это не меняет. По умолчанию — нет.
    func blendDisabledRemotely() -> Bool
    /// Где поют в треке `ref` длиной `durationMs` — по уже загруженному синхронному тексту (`LyricsStore.blendVocals`).
    /// nil — текста нет: «После вокала» ищется только по звуку. По умолчанию — nil.
    func vocals(_ ref: String, durationMs: Double) -> BlendVocalSnapshot?
}

extension BlendHost {
    func analysisVersion(_ ref: String) -> Int? { nil }
    func preparePlainNext(_ deck: any BlendDeckControl) { release(deck) }
    func blendNote(_ text: String) { CrashLog.note(text) }
    func blendEvent(_ name: String, _ extra: String) {}
    func blendDisabledRemotely() -> Bool { false }
    func vocals(_ ref: String, durationMs: Double) -> BlendVocalSnapshot? { nil }
}

/// Queue identity for manual controls (track references need not be unique).
struct BlendManualScope: Equatable {
    let queue, currentIndex, nextIndex, loadGeneration: Int
    let queueRevision: UInt64
    var rate: Double = 1
    var linked = false
}

/// Что плеер знает на каждом тике текущего трека.
struct BlendConsider {
    var a: String
    var b: String?
    var deckA: any BlendDeckControl
    var posMs: Double
    var durMs: Double
    var enabled: Bool
    var rateA: Double
    var linkedA: Bool
    var tempoTarget: BlendFixedTempoTarget? = nil
    var manualScope: BlendManualScope? = nil
}

struct BlendCurrent: Hashable, Sendable {
    var from: String
    var to: String
    var plan: TransitionPlan
}

struct BlendNext: Hashable, Sendable {
    var from: String
    var to: String
    var plan: TransitionPlan
    /// Место в топе планировщика, с 1.
    var rank: Int
    var total: Int
    // Результат плана при скорости A. Время подготовки дека и сетевые задержки сюда не входят.
    var durationMs: Double? = nil
    var overlapMs: Double? = nil
}

struct BlendDone: Hashable, Sendable {
    var from: String
    var to: String
    var kind: BlendKind
    /// Сведения для суточной сводки (`DailySummary`); у `BlendDone` без плана (тесты) — пустые.
    var stat = TransitionStat.none
}

@Observable
@MainActor
final class BlendController {
    static let tickSec = 0.05
    static let prerollSec = 8.0
    nonisolated static let minLeadSec = 1.5
    /// Стартовая оценка задержки старта `play()` → первый рост времени (дальше — замер, `startLatencySec`).
    static let playLeadSec = 0.25
    /// Deadline to abandon an unconfirmed start. Never used as evidence.
    static let outputWaitSec = 0.9
    /// Do not jump into a materially elapsed curve when first PCM arrives late.
    static let outputMusicalGraceSec = 0.30
    /// Ignore one missed observation; a sustained loss must restore A before handoff.
    static let outputLossGraceSec = 0.45
    static let rateStartupGuardSec = 0.45
    nonisolated static let minTrackMs = 60_000.0
    static let phaseSeekMs = 120.0
    /// После перемотки B столько секунд фазу перемоткой не трогаем: в AVPlayer перемотка асинхронная и глушит звук,
    /// время B пока стоит, ошибка растёт — без паузы каждая следующая перемотка отменяла прошлую, и звук B шёл
    /// «ёлочкой» до конца перехода (жалоба владельца 2026-12-03). На ПК `<audio>` мотает из буфера мгновенно.
    static let seekHoldSec = 0.6
    /// Больше стольких перемоток за переход не делаем: дальше расхождение догоняет только скорость.
    static let maxSeeks = 2
    static let corrMax = 0.02
    /// Мёртвая зона регулятора скорости B: внутри — ровно базовая скорость, поправки нет. Каждая смена `rate` у
    /// `AVPlayer` с `.timeDomain` — микро-дыра, поэтому мелкую фазу не гоним (docs/BLEND_FIX_1211.md §8.1 п. 5).
    static let deadZoneMs = 40.0
    /// Поправку скорости меняем не чаще раза за столько секунд и не больше чем на `rateStepMax` (доля скорости) за шаг.
    static let rateStepHoldSec = 1.0
    static let rateStepMax = 0.005
    /// B тише этого усиления — «тихий»: его ещё можно перематывать. Слышимого B не перематываем никогда.
    static let audibleGain = 0.1
    /// Перемотка тихого B кончается через сотни мс — тишина должна оставаться тихой и к её концу. Не меньше этого;
    /// на медленной сети окно растёт с оценкой задержки (`seekLookahead(latencyEst:)`).
    static let seekLookaheadSec = 0.8

    /// Окно «тихого B» вперёд: провал + две оценки задержки перемотки (с запасом на разброс), но не меньше 0,8 с.
    static func seekLookahead(latencyEst: Double) -> Double {
        max(seekLookaheadSec, dipSec + 2 * latencyEst)
    }
    /// За сколько секунд до старта B ставим его на место (cue). С запасом на перемотку 0,3–0,7 с и задержку старта.
    static let cueLeadSec = 2.0
    /// Границы и вес замеренной задержки старта `play()` → первый рост времени.
    static let startLatencyMin = 0.05
    static let startLatencyMax = 0.6
    static let startLatencyWeight = 0.3
    /// Остановка дека: прирост времени файла меньше этой доли хода часов за окно — пишем в журнал.
    static let stallWindowSec = 0.15
    static let stallRatio = 0.7
    static let cancelSec = 0.3
    static let gainSettleSec = 2.0
    static let shiftSettleBars = 8.0
    static let aRestSec = 1.0
    /// Скорость дека меняем, только если она ушла больше чем на 0,3 % от новой: `AVPlayer.rate` на каждом тике
    /// (до 20 раз в секунду) дёргает звук. На ПК — абсолютный `RATE_EPS`, у `<audio>` такого дёрганья нет.
    static let rateEpsRel = 3e-3
    /// Скорость дека — не чаще раза за столько секунд (если отличие меньше `rateJump`).
    static let rateHoldSec = 1.0
    static let rateJump = 0.02
    /// Провал громкости B перед перемоткой, с — как `DIP_SEC` в `controller.svelte.ts`. В AVPlayer перемотка
    /// идёт сразу после провала, поэтому цель сдвинута на `base * dipSec`: за это время B «ушёл» бы вперёд.
    static let dipSec = 0.01
    /// Короче этого «перемотка» не считается замером задержки (cue без перемотки отвечает 0).
    static let realSeekMinSec = 0.005

    /// Пара A → B с выбранным планом.
    private struct Pair {
        let a: String
        let b: String
        let deckA: any BlendDeckControl
        let anA: BlendAnalysis
        let anB: BlendAnalysis
        /// Exact duration used by the vocal revision key at plan time.
        let durationA: Double
        /// Пара, скорость A и настройки — поменялось что-то из этого, план считается заново.
        let key: String
        let settings: BlendSettings
        let rateA: Double
        let soundB: BlendSound
        let fixedTempo: Bool
        let plan: TransitionPlan
        let curves: BlendCurves
        let gainMul: Double
        let bStartBar: Double

        var pairKey: String { "\(a)>\(b)" }

        /// The selected moment is another plan from the same existing planner pool.
        func with(plan: TransitionPlan) -> Pair {
            Pair(a: a, b: b, deckA: deckA, anA: anA, anB: anB, durationA: durationA, key: key, settings: settings,
                 rateA: rateA, soundB: soundB, fixedTempo: fixedTempo, plan: plan,
                 curves: BlendMix.curvesFor(plan, nyquist: BlendDeckAutomation.nyquist),
                 gainMul: pow(10, plan.gainDb / 20), bStartBar: BlendTimeline.startBar(plan, anB))
        }

    }

    private enum Cue { case idle, pending, ready, failed }

    /// Окно замера хода дека для журнала остановок.
    private struct Watch {
        var valid = false
        var t0 = 0.0
        var pos0 = 0.0
        /// Начало остановки (host.now()), пока она идёт.
        var since: Double?
    }

    /// Идущий переход. Класс, как объект на ПК: отложенные дела держат его и после `reset()`.
    @MainActor
    private final class Live {
        var deckB: (any BlendDeckControl)?
        var bPlaying = false
        var bStartedAt = 0.0
        var promoted = false
        var aReleased = false
        var bar: Double
        var lastNow: Double
        var settleFrom: Double?
        var paused = false
        var pausedAt = 0.0
        var bWasPlaying = false
        var seeks = 0
        var promoteAt = 0.0
        var lastSeekAt = -Double.infinity
        /// B поставлен на место заранее: нет / идёт / готов / не вышел.
        var cue = Cue.idle
        /// Идёт перемотка B (`blendSeek`): пока она не кончилась, фазу не меряем.
        var seeking = false
        var rollingPermitEpoch = 0
        /// B реально поехал (время файла пошло) — до этого фазу не меряем: после `play()` время ещё стоит.
        var bRolling = false
        var rollingAt = 0.0
        var outgoingProgramStarted = false
        var missingOutputSince: Double?
        var measuring = false
        var playAt = 0.0
        var cuePos = 0.0
        /// Текущая поправка скорости B (доля, + — замедлить: B впереди), когда меняли в последний раз.
        var corr = 0.0
        var lastCorrAt = -Double.infinity
        var watchA = Watch()
        var watchB = Watch()
        /// Флаг от существующего наблюдателя хода B до передачи, не детектор тишины.
        var bClockStall: Bool?
        /// Журнал перехода (docs/BLEND_DIAG.md): когда начали грузить B, началось ли наложение, когда писали прогресс.
        var prerollAt = 0.0
        var cancelPendingLoad: (@MainActor () -> Void)?
        var loadDeadline = 0.0
        var crossfadeStarted = false
        var lastProgressAt = -Double.infinity
        /// Сведение дошло до конца (settle), но A ещё не отпущен: `TRANSITION_COMPLETED` — после его отпускания.
        var settled = false

        init(bar: Double, lastNow: Double) {
            self.bar = bar
            self.lastNow = lastNow
        }
    }

    private(set) var phase = BlendPhase.idle
    private(set) var current: BlendCurrent?
    private(set) var next: BlendNext?
    private(set) var phaseErrMs = 0.0
    /// Сколько раз B перемотали в текущем переходе — для журнала (`TRANSITION_CROSSFADE_PROGRESS`).
    var seekCount: Int { live?.seeks ?? 0 }
    private(set) var done: BlendDone?
    /// Переход не состоялся — обычный кроссфейд (плана нет или B не успел загрузиться): сводка для обучения (`TelemetryLive`).
    @ObservationIgnored var onFallback: (@MainActor (TransitionStat) -> Void)?

    /// Строго внутри подтверждения B, до сдвига позиции в очереди.

    @ObservationIgnored private unowned let host: any BlendHost
    @ObservationIgnored private var pair: Pair?
    /// Что и когда мы последний раз записали в скорость дека (`setRate`).
    @ObservationIgnored private var rateMemo: [ObjectIdentifier: (value: Double, at: Double)] = [:]
    @ObservationIgnored private var live: Live?
    /// ID идущего перехода (`t<число>-<4 hex>`), с `preroll` и до его конца; хозяин пишет его в каждую строку журнала.
    @ObservationIgnored private(set) var traceId = ""
    /// `host.now()` в момент `TRANSITION_STARTED` — от него считается `+<мс>` в журнале.
    @ObservationIgnored private(set) var traceStartedAt = 0.0
    /// События перехода ещё идут: между `TRANSITION_STARTED` и `TRANSITION_COMPLETED` / `TRANSITION_FAILED`.
    @ObservationIgnored private(set) var traceActive = false
    private var failed: String?
    private var directHLSFailure = false
    @ObservationIgnored private weak var failedDeckA: (any BlendDeckControl)?
    /// Для пары не нашлось плана при этих настройках, скорости, темпе и тексте (`key`, как ПК `noPlan`): не пересчитываем
    /// на каждом тике, но пересчитаем, как только что-то из этого поменяется (пришёл текст, сменили настройку).
    @ObservationIgnored private var noPlan: (pair: String, key: String, settings: BlendSettings, durationB: Double, preservePause: Bool)?
    @ObservationIgnored private var options: [TransitionPlan] = []
    // A user-selected moment may survive a seek of this exact deck and planning key only.
    @ObservationIgnored private weak var preferredDeck: (any BlendDeckControl)?
    @ObservationIgnored private var preferredMoment: (key: String, settings: BlendSettings, plan: TransitionPlan, scope: BlendManualScope?)?
    @ObservationIgnored private var manualScope: BlendManualScope?
    @ObservationIgnored private var token = 0
    @ObservationIgnored private var timer: BlendTimer?
    @ObservationIgnored private var jobs: [Int: (timer: BlendTimer, run: @MainActor () -> Void)] = [:]
    @ObservationIgnored private var jobSeq = 0
    /// Задержка старта `play()` → первый рост времени, с: скользящее среднее по переходам (живёт между ними).
    @ObservationIgnored private(set) var startLatencySec = BlendController.playLeadSec
    /// Задержка точной перемотки B, с: скользящее среднее по cue и перемоткам. Нужна запасному старту (цель вперёд).
    @ObservationIgnored private(set) var seekLatencyEstSec = 0.4

    init(host: any BlendHost) {
        self.host = host
    }

    /// Сведения о переходе для суточной сводки (`statOf` в `controller.svelte.ts`); без плана — кроссфейд (`kind: "none"`).
    static func stat(of plan: TransitionPlan?, _ anA: BlendAnalysis, _ anB: BlendAnalysis) -> TransitionStat {
        TransitionStat(
            kind: plan?.kind.rawValue ?? "none",
            lenSec: plan.map { $0.tempoA > 0 ? Double($0.bars) * 240 / $0.tempoA : 0 } ?? 0,
            beatmatch: plan?.sync ?? false,
            bpmA: anA.bpm, bpmB: anB.bpm,
            keyA: anA.key, keyB: anB.key,
            shift: plan?.shift ?? 0
        )
    }

    static func ratio(semitones: Double) -> Double {
        pow(2, semitones / 12)
    }

    // MARK: - снаружи

    /// Каждый тик текущего трека. true — переход запланирован или идёт.
    @discardableResult
    func consider(_ c: BlendConsider) -> Bool {
        manualScope = c.manualScope
        if let preferredMoment, preferredDeck !== c.deckA || preferredMoment.scope != c.manualScope || !c.enabled {
            preferredDeck = nil
            self.preferredMoment = nil
        }
        if started() {
            // очередь поменяли, пока B ещё не текущий: B уже не следующий — переход гасим
            if live?.promoted != true && c.b != pair?.b {
                cancel(reason: "очередь_изменена")
                return false
            }
            return true
        }
        // отключено дистанционно, а B уже звучит (ещё до `running`): переход доигрываем, музыку не обрываем
        if !c.enabled, host.blendDisabledRemotely(), live?.bPlaying == true { return true }
        guard c.enabled, let b = c.b, c.durMs >= Self.minTrackMs else { noPlan = nil; return drop() }
        let pairKey = "\(c.a)>\(b)"
        // Repeat or direct launch may produce the same refs on a new item.
        // Only the outgoing item that actually failed gets a plain handoff.
        if failedDeckA !== c.deckA {
            failed = nil
            failedDeckA = nil
        } else if failed == pairKey {
            return false
        }
        let settings = host.settings()
        let intent = "\(pairKey)|\(c.rateA)|\(c.linkedA)|\(c.tempoTarget?.bpm ?? 0)|"
        // Как на ПК, с начала загрузки B учитываем только явное изменение управления.
        if phase == .prerolling, let pair, pair.deckA === c.deckA, pair.key.hasPrefix(intent) {
            var controls = settings
            controls.ratings = pair.settings.ratings
            if controls == pair.settings { return true }
        }

        // До преролла отслеживаем обе разметки в памяти. Длительность B берём из прошлой
        // попытки, чтобы даже при отказе не запускать анализ заново на каждом тике.
        let vocalsA = settings.timing == .cutLimit ? nil : host.vocals(c.a, durationMs: c.durMs)
        let versions = "\(host.analysisVersion(c.a) ?? 0)|\(host.analysisVersion(b) ?? 0)"
        func readB(_ duration: Double) -> BlendVocalSnapshot? {
            guard settings.timing == .auto else { return nil }
            return b == c.a ? vocalsA : host.vocals(b, durationMs: duration)
        }
        func key(_ vocalsB: BlendVocalSnapshot?) -> String {
            "\(intent)\(versions)|\(vocalsA?.revision ?? 0)|\(vocalsB?.revision ?? 0)"
        }
        let durationB = pair?.b == b ? pair?.anB.durationMs : (noPlan?.pair == pairKey ? noPlan?.durationB : nil)
        let knownB = durationB.flatMap { readB($0) }
        let currentKey = key(knownB)
        if let noPlan, noPlan.key == currentKey, noPlan.settings == settings { return false }
        noPlan = nil
        if let pair, pair.deckA !== c.deckA || pair.key != currentKey || pair.settings != settings { drop() }
        guard pair != nil else {
            guard let anA = host.analysis(c.a), let anB = host.analysis(b) else { return false }
            let vocalsB = durationB == anB.durationMs ? knownB : readB(anB.durationMs)
            return prepare(c, b: b, anA: anA, anB: anB, key: key(vocalsB), settings: settings,
                           vocalsA: vocalsA?.timing, vocalsB: vocalsB?.timing)
        }
        if phase == .planned && prerollDue(c.posMs) { preroll() }
        return true
    }

    /// Пауза: деки и часы перехода стоят (кривые идут по времени файла — им стоять не надо).
    func pause() {
        guard let l = live, !l.paused, l.settleFrom == nil else { return }
        l.paused = true
        l.rollingPermitEpoch &+= 1 // a pending prepared correction cannot cross a user pause
        l.pausedAt = host.now()
        l.missingOutputSince = nil
        stopTimer()
        l.bWasPlaying = l.deckB != nil && !l.promoted && l.deckB?.isPaused == false
        if l.bWasPlaying { l.deckB?.pause() }
    }

    func resume() {
        guard let l = live, l.paused else { return }
        l.paused = false
        l.lastNow = host.now()
        l.loadDeadline += max(0, l.lastNow - l.pausedAt)
        // часы стояли: замер задержки старта и окна остановок начинаем заново
        l.measuring = false
        l.watchA = Watch()
        l.watchB = Watch()
        if l.bWasPlaying, let b = l.deckB {
            l.bStartedAt += max(0, l.lastNow - l.pausedAt)
            l.playAt = l.lastNow
            l.cuePos = b.currentTime
            l.bRolling = false
            b.play()
        }
        loop()
    }

    /// Отменить переход (перемотка, «Следующий», выключили): A возвращается, B затихает.
    /// `reason` — только для журнала (`TRANSITION_FAILED reason=…`).
    func cancel(reason: String = "отмена") {
        noPlan = nil
        guard let pair, let l = live else {
            reset()
            return
        }
        if l.settleFrom != nil { return }
        if l.promoted {
            wrapUp(Self.cancelSec)
            return
        }
        flushStalls(l)
        fail(reason)
        if let deckB = l.deckB {
            deckB.blendRamp(.gain(0, seconds: Self.cancelSec))
            later(Self.cancelSec) { [weak self] in self?.host.release(deckB) }
        }
        restoreOutgoing(pair, l)
        reset()
    }

    /// Only a still-rendering B may take over. End of A must fall through to
    /// the ordinary queue path once, not wait for an old transition.
    @discardableResult
    func finishNow(naturalEnd: Bool = false) -> Bool {
        if live?.promoted == true { return false }
        if case let .rejected(reason) = promote() {
            if naturalEnd { fallBackToPlainNext(reason) } else { cancel(reason: reason) }
            return false
        }
        wrapUp(Self.cancelSec)
        return true
    }

    /// До передачи остаётся A. После передачи только B имеет право продолжать.
    func invalidateHandoff(_ reason: String) {
        guard let l = live else { return }
        if l.promoted { abort() } else { fallBackToPlainNext(reason) }
    }

    /// Жёсткий стоп (трек сменили вручную после промоута): всё в покой сразу.
    func abort() {
        noPlan = nil
        guard let pair, let l = live, l.promoted else {
            cancel(reason: "прервано")
            return
        }
        releaseA(l, pair.deckA)
        l.deckB?.blendStart(nil, echoDelaySec: 0)
        l.deckB?.blendShift(1)
        flushStalls(l)
        // дек уже передан: переход состоялся, но его оборвали — `TRANSITION_COMPLETED aborted=1` (после `PROMOTE_COMPLETED`)
        complete("aborted=1")
        reset()
    }

    /// Ошибка элемента дека. true — сведение обработало её само.
    @discardableResult
    func onDeckError(_ deck: any BlendDeckControl) -> Bool {
        guard let pair, let l = live else { return false }
        if let deckB = l.deckB, deckB === deck, !l.promoted {
            rememberFailure(pair)
            cancel(reason: "ошибка_B")
            return true
        }
        if pair.deckA === deck && l.promoted {
            releaseA(l, pair.deckA)
            return true
        }
        return false
    }

    /// Local sheet actions never replace a preparing or audible peer. A stale
    /// button from another queue item or settings snapshot is a no-op.
    private func manualVersionsMatch(_ pair: Pair) -> Bool {
        let versions = "\(host.analysisVersion(pair.a) ?? 0)|\(host.analysisVersion(pair.b) ?? 0)"
        let vocalsA = pair.settings.timing == .cutLimit ? nil : host.vocals(pair.a, durationMs: pair.durationA)
        let vocalsB = pair.settings.timing == .auto
            ? (pair.a == pair.b ? vocalsA : host.vocals(pair.b, durationMs: pair.anB.durationMs)) : nil
        return pair.key.hasSuffix("|\(versions)|\(vocalsA?.revision ?? 0)|\(vocalsB?.revision ?? 0)")
    }

    private func editablePair(_ expected: BlendNext, generation: Int, deckA: any BlendDeckControl, scope: BlendManualScope?) -> Pair? {
        guard generation == token, scope == manualScope, phase == .planned, live == nil, next == expected,
              let pair, pair.deckA === deckA, !deckA.isPaused, !pair.fixedTempo,
              abs(deckA.rate - pair.rateA) < 0.001, host.sound(pair.b) == pair.soundB,
              pair.settings == host.settings(), !host.blendDisabledRemotely(), manualVersionsMatch(pair),
              deckA.currentTime.isFinite, deckA.currentTime * 1000 < Self.prerollAtMs(pair) else { return nil }
        return pair
    }

    private func alternative(to pair: Pair) -> TransitionPlan? {
        guard let from = options.firstIndex(of: pair.plan), options.count > 1 else { return nil }
        return (1..<options.count).lazy.map { self.options[(from + $0) % self.options.count] }.first {
            pair.deckA.currentTime * 1000 < Self.prerollAtMs($0, anA: pair.anA, anB: pair.anB, rateA: pair.rateA) &&
            Self.ahead($0, pair.anA, pair.anB, posMs: pair.deckA.currentTime * 1000, rateA: pair.rateA)
        }
    }

    func canChooseMoment(_ expected: BlendNext, generation: Int, deckA: any BlendDeckControl, scope: BlendManualScope? = nil) -> Bool {
        guard let pair = editablePair(expected, generation: generation, deckA: deckA, scope: scope) else { return false }
        return alternative(to: pair) != nil
    }

    @discardableResult
    func chooseMoment(_ expected: BlendNext, generation: Int, deckA: any BlendDeckControl, scope: BlendManualScope? = nil) -> Bool {
        guard let pair = editablePair(expected, generation: generation, deckA: deckA, scope: scope),
              let plan = alternative(to: pair) else { return false }
        preferredDeck = deckA
        preferredMoment = (pair.key, pair.settings, plan, scope)
        setPair(pair.with(plan: plan))
        return true
    }

    /// The normal seek path resets the controller. Retain the selected plan
    /// for the exact deck/key so that preview doesn't silently pick another.
    func previewAtMs(_ expected: BlendNext, generation: Int, deckA: any BlendDeckControl, scope: BlendManualScope? = nil) -> Double? {
        guard let pair = editablePair(expected, generation: generation, deckA: deckA, scope: scope),
              Self.ahead(pair.plan, pair.anA, pair.anB, posMs: deckA.currentTime * 1000, rateA: pair.rateA) else { return nil }
        // Leave media time before the preroll boundary even after a seek
        // rounding/tick. This is still roughly eight seconds before B.
        return max(0, Self.prerollAtMs(pair) - 350 * pair.rateA)
    }

    func rememberPreview(_ expected: BlendNext, generation: Int, deckA: any BlendDeckControl, scope: BlendManualScope? = nil) -> Double? {
        guard let ms = previewAtMs(expected, generation: generation, deckA: deckA, scope: scope), let pair else { return nil }
        preferredDeck = deckA
        preferredMoment = (pair.key, pair.settings, pair.plan, scope)
        return ms
    }

    /// Переход идёт (B играет или уже текущий).
    var isActive: Bool { started() }

    /// Read-only diagnostic view of the actual live pair, never a lookahead or playlist guess.
    func diagnosticPeer(of current: any BlendDeckControl) -> (any BlendDeckControl)? {
        guard traceActive, let pair, let b = live?.deckB else { return nil }
        if pair.deckA === current { return b }
        if b === current { return pair.deckA }
        return nil
    }

    // Async host loading must not install a deck for an abandoned preroll.
    var generation: Int { token }

    /// A failed live handoff must not immediately be retried by ordinary overlap.
    func needsSingleDeckFallback(_ a: String, _ b: String, on deckA: (any BlendDeckControl)?) -> Bool {
        if let noPlan, noPlan.pair == "\(a)>\(b)", noPlan.preservePause { return true }
        guard let deckA else { return false }
        return failedDeckA === deckA && failed == "\(a)>\(b)"
    }

    func failedFor(_ a: String, _ b: String) -> Bool {
        (failedDeckA != nil && failed == "\(a)>\(b)") || noPlan?.pair == "\(a)>\(b)"
    }

    func plainTransitionHint(_ a: String, _ b: String) -> String? {
        let key = "\(a)>\(b)"
        if failedDeckA != nil && failed == key {
            return directHLSFailure ? "Следующий трек идёт потоком HLS и начнётся без наложения" : "Следующий трек не удалось подготовить для сведения. Переход без наложения."
        }
        if let noPlan, noPlan.pair == key, noPlan.preservePause {
            return "Сохраняем паузу в конце трека. Переход без наложения."
        }
        return nil
    }

    private func rememberFailure(_ pair: Pair, directHLS: Bool = false) {
        directHLSFailure = directHLS
        failed = pair.pairKey
        failedDeckA = pair.deckA
    }

    // MARK: - план

    private func started() -> Bool {
        phase == .running || phase == .promoting
    }

    private func prepare(_ c: BlendConsider, b: String, anA: BlendAnalysis, anB: BlendAnalysis, key: String,
                         settings: BlendSettings, vocalsA: BlendVocalTiming?, vocalsB: BlendVocalTiming?) -> Bool {
        let fixedRate = c.tempoTarget?.rate(for: anB)
        if c.tempoTarget != nil, fixedRate == nil { return false }
        var soundB = host.sound(b)
        if let fixedRate {
            soundB.pitch = BlendFixedTempoTarget.userPitch(linked: soundB.linked, ownRate: soundB.rate, pitch: soundB.pitch)
            soundB.linked = false
            soundB.rate = fixedRate
        }
        var opts = PlanOpts(
            type: settings.type, lengthSec: settings.lengthSec, cutSec: settings.cutSec,
            tempoTolPct: settings.tempoTolPct, keyShift: settings.keyShift,
            rateA: c.rateA, rateB: soundB.rate, linkedA: c.linkedA, linkedB: soundB.linked, ratings: settings.ratings,
            timing: settings.timing, vocalsA: vocalsA, vocalsB: vocalsB,
            heldTempo: true
        )
        options = BlendPlanner.plan(anA, anB, opts: opts)
        let pairKey = "\(c.a)>\(b)"
        // Первый из подходящих планов, старт которого ещё впереди.
        var fits = options.filter { Self.ahead($0, anA, anB, posMs: c.posMs, rateA: c.rateA) }
        let pause = settings.type == .auto && settings.timing == .auto ? BlendTailAnalysis.protectedPauseEnd(anA) : nil
        if fits.isEmpty, settings.timing != .cutLimit {
            opts.timing = .cutLimit
            options = BlendPlanner.plan(anA, anB, opts: opts)
            if let pause { options.removeAll { $0.outMs < pause } }
            fits = options.filter { Self.ahead($0, anA, anB, posMs: c.posMs, rateA: c.rateA) }
        }
        let wanted = preferredMoment.flatMap { preferred in
            preferredDeck === c.deckA && preferred.key == key && preferred.settings == settings && preferred.scope == c.manualScope
                ? fits.first { $0 == preferred.plan } : nil
        }
        if wanted == nil { preferredDeck = nil; preferredMoment = nil }
        guard let plan = wanted ?? fits.first else {
            setPair(nil)
            // Запасной кроссфейд до 12 с не должен занять подтверждённую паузу.
            noPlan = (pairKey, key, settings, anB.durationMs, pause.map { anA.durationMs - $0 <= 12_000 * c.rateA } ?? false)
            onFallback?(Self.stat(of: nil, anA, anB))
            return true
        }
        let chosen = Pair(
            a: c.a, b: b, deckA: c.deckA, anA: anA, anB: anB, durationA: c.durMs, key: key, settings: settings, rateA: c.rateA,
            soundB: soundB, fixedTempo: fixedRate != nil, plan: plan,
            curves: BlendMix.curvesFor(plan, nyquist: BlendDeckAutomation.nyquist),
            gainMul: pow(10, plan.gainDb / 20),
            bStartBar: BlendTimeline.startBar(plan, anB)
        )
        setPair(chosen)
        phase = .planned
        return true
    }

    private func setPair(_ p: Pair?) {
        pair = p
        if p == nil { rateMemo = [:] }
        next = p.map { p in
            BlendNext(
                from: p.a, to: p.b, plan: p.plan,
                rank: (options.firstIndex(of: p.plan) ?? 0) + 1, total: options.count,
                // телефон держит темп A весь переход (`heldTempo`), поэтому и время на часах — по ровному темпу
                durationMs: BlendTimeline.plannedWallMs(p.plan, fromBar: min(0, p.bStartBar), toBar: p.curves.endBar, held: true),
                overlapMs: BlendTimeline.plannedWallMs(
                    p.plan, fromBar: max(0, Double(p.plan.inAtBar)), toBar: p.curves.promoteBar, held: true)
            )
        }
    }

    private static func prerollAtMs(_ pair: Pair) -> Double {
        pair.plan.outMs + pair.bStartBar * BlendPlanner.barMs(pair.anA) - prerollSec * 1000 * pair.rateA
    }

    private static func prerollAtMs(_ plan: TransitionPlan, anA: BlendAnalysis, anB: BlendAnalysis, rateA: Double) -> Double {
        plan.outMs + BlendTimeline.startBar(plan, anB) * BlendPlanner.barMs(anA) - prerollSec * 1000 * rateA
    }

    private func prerollDue(_ posMs: Double) -> Bool {
        guard let pair else { return false }
        return posMs >= Self.prerollAtMs(pair)
    }

    /// Старт B ещё впереди хотя бы на полторы секунды.
    nonisolated static func ahead(_ plan: TransitionPlan, _ anA: BlendAnalysis, _ anB: BlendAnalysis, posMs: Double, rateA: Double) -> Bool {
        plan.outMs + BlendTimeline.startBar(plan, anB) * BlendPlanner.barMs(anA) - posMs >= minLeadSec * 1000 * rateA
    }

    // MARK: - ход перехода

    private func preroll() {
        guard let pair else { return }
        // отложенное прошлого перехода (в т. ч. его `PROMOTE_COMPLETED` / `TRANSITION_COMPLETED`) — до нового ID
        flush()
        traceActive = false
        phase = .prerolling
        let p = pair.plan
        host.blendNote("переход: \(p.kind.rawValue) · \(p.sync ? "синк" : "без синка") · тактов \(p.bars) · темп \(Int(p.tempoA.rounded()))→\(Int(p.tempoB.rounded())) ×\(p.beatRatio) · сдвиг тона \(String(format: "%.1f", p.shift))")
        current = BlendCurrent(from: pair.a, to: pair.b, plan: pair.plan)
        let l = Live(bar: barOfA(pair), lastNow: host.now())
        l.prerollAt = host.now()
        // A may also stall. Bound an unanswered resolver even when media time stands still.
        l.loadDeadline = l.prerollAt + 2 * Self.prerollSec
        live = l
        traceId = BlendTrace.newId()
        traceStartedAt = host.now()
        traceActive = true
        event("TRANSITION_STARTED", "kind=\(p.kind.rawValue) sync=\(p.sync ? 1 : 0) bars=\(p.bars) tempo=\(Int(p.tempoA.rounded()))→\(Int(p.tempoB.rounded())) shift=\(String(format: "%.1f", p.shift))")
        host.hold(true)
        let token = token
        let startSec = BlendTimeline.expectedB(pair.plan, pair.anB, bar: pair.bStartBar) / 1000
        event("TRANSITION_PREROLL_STARTED", "startSec=\(String(format: "%.2f", max(0, startSec)))")
        let cancel = host.load(pair.b, startSec: max(0, startSec)) { [weak self] deck in
            self?.loaded(token, deck)
        }
        guard live === l else { return } // a synchronous load rejection already reset this plan
        if l.deckB == nil { l.cancelPendingLoad = cancel }
        loop()
    }

    private func loaded(_ token: Int, _ deck: (any BlendDeckControl)?) {
        guard token == self.token, let pair, let l = live else {
            if let deck { host.release(deck) }
            return
        }
        l.cancelPendingLoad = nil
        // не загрузился или загрузился, когда старт B уже прошёл, — обычная смена трека
        guard let deck, barOfA(pair) <= pair.bStartBar, l.paused || host.now() < l.loadDeadline else {
            let late = deck != nil
            event("TRANSITION_PREROLL_COMPLETED", op: host.now() - l.prerollAt, "ok=0 reason=\(late ? "поздняя_загрузка" : "загрузка_B_не_вышла")")
            if let deck { host.release(deck) }
            flushStalls(l)
            fail(late ? "поздняя_загрузка" : "загрузка_B_не_вышла")
            rememberFailure(pair)
            reset()
            phase = .fallback
            onFallback?(Self.stat(of: pair.plan, pair.anA, pair.anB))
            return
        }
        event("TRANSITION_PREROLL_COMPLETED", op: host.now() - l.prerollAt, "ok=1")
        l.deckB = deck
        // B can be cued without touching A's gain or filters. Late or
        // unsupported playback still leaves A in its original program.
        deck.blendStart(
            BlendDeckProgram(curves: pair.curves, side: .b, gainMul: pair.gainMul, map: .b(pair.plan, pair.anB)),
            echoDelaySec: pair.curves.echoDelaySec
        )
        deck.preservesPitch = !pair.soundB.linked
        setRate(deck, rateB(pair, bar: max(0, pair.bStartBar)), immediate: true)
        deck.blendShift(Self.ratio(semitones: pair.plan.shift))
    }

    private func loop() {
        stopTimer()
        timer = host.after(Self.tickSec) { [weak self] in
            guard let self else { return }
            self.timer = nil
            self.tick()
            if let l = self.live, !l.paused, self.timer == nil { self.loop() }
        }
    }

    private func stopTimer() {
        timer?.cancel()
        timer = nil
    }

    private func tick() {
        guard let pair, let l = live else { return }
        // журнал перехода — с тика контроллера, а не текущего дека: тот может стоять, а переход идёт
        host.trace()
        let now = host.now()
        if let from = l.settleFrom {
            settle(pair, from: from, now: now)
            return
        }
        let secPerBar = advance(pair, l, now: now)
        if !l.paused { progress(pair, l, now: now) }
        if l.outgoingProgramStarted && !l.promoted { syncA(pair, bar: l.bar) }
        if !l.paused && !l.promoted { watchStall(&l.watchA, "A", pair.deckA, l, now: now) }
        guard let deckB = l.deckB else {
            // No second deck, so there is no overlap. Do not spend the rest of A waiting for
            // a source that missed its cue; let ordinary queue preloading use its own lease.
            if l.bar >= pair.bStartBar || now >= l.loadDeadline {
                let reason = "таймаут_загрузки_B"
                event("TRANSITION_PREROLL_COMPLETED", op: now - l.prerollAt, "ok=0 reason=\(reason)")
                fallBackToPlainNext(reason)
            }
            return
        }
        if !l.bPlaying {
            let untilStart = (pair.bStartBar - l.bar) * secPerBar
            // тик грубый (50 мс): стартуем на тик раньше, если до срока меньше полтика, — иначе опоздание до 50 мс
            let due = untilStart - Self.tickSec / 2 <= startLatencySec
            if l.cue == .idle && untilStart <= Self.cueLeadSec { cueB(pair, l, deckB) }
            if l.cue == .failed {
                fallBackToPlainNext("подготовка_B_не_вышла")
                return
            }
            // The early-start estimate is not a deadline. Let the cue finish
            // until the planned start (one timer tick of tolerance), never beyond it.
            if untilStart < -Self.tickSec || (untilStart <= 0 && l.cue != .ready) {
                fallBackToPlainNext("таймаут_подготовки_B")
                return
            }
            if due && l.cue == .ready { startB(deckB) }
        }
        guard let after = live else { return }
        if after.bPlaying && !after.bRolling && !after.seeking { checkRolling(after, deckB, now: now) }
        if after.bPlaying && !after.promoted && !after.outgoingProgramStarted {
            let inTime = now - after.bStartedAt < Self.outputWaitSec && after.bar < pair.curves.promoteBar
            if !inTime {
                fallBackToPlainNext("нет_вывода_B")
                return
            }
            if after.bRolling && !after.seeking && deckB.outputConfirmed() {
                // Starting the A curve at its *current* media time can otherwise
                // jump straight to its muted segment, even though B just started.
                let plannedStart = max(0, pair.bStartBar)
                let lateSec = max(0, (after.bar - plannedStart) * secPerBar)
                let lateMs = Int((lateSec * 1000).rounded())
                let waitedMs = Int(((now - after.bStartedAt) * 1000).rounded())
                let gainA = BlendTimeline.deckValue(pair.curves, side: .a, .gain, bar: after.bar, gainMul: pair.gainMul)
                let gain = gainB(pair, bar: after.bar)
                let reject = lateSec > Self.outputMusicalGraceSec
                event("TRANSITION_OUTPUT_GATE", """
                decision=\(reject ? "plain" : "accept") bar=\(String(format: "%.2f", after.bar)) \
                plannedBBar=\(String(format: "%.2f", plannedStart)) lateMs=\(lateMs) waitedMs=\(waitedMs) \
                plannedGainA=\(String(format: "%.2f", gainA)) plannedGainB=\(String(format: "%.2f", gain))
                """)
                if reject {
                    fallBackToPlainNext("поздний_вывод_B")
                    return
                }
                pair.deckA.blendStart(
                    BlendDeckProgram(curves: pair.curves, side: .a, gainMul: pair.gainMul,
                                     map: .a(pair.plan, pair.anA)),
                    echoDelaySec: pair.curves.echoDelaySec
                )
                after.outgoingProgramStarted = true
            }
        } else if after.outgoingProgramStarted && !after.promoted {
            // No evidence is expected while we deliberately seek the quiet deck.
            if after.seeking || deckB.outputConfirmed() {
                after.missingOutputSince = nil
            } else if let since = after.missingOutputSince {
                if now - since >= Self.outputLossGraceSec {
                    fallBackToPlainNext("потерян_вывод_B")
                    return
                }
            } else {
                after.missingOutputSince = now
            }
        }
        if after.outgoingProgramStarted && !after.crossfadeStarted && after.bar >= 0 {
            after.crossfadeStarted = true
            event("TRANSITION_CROSSFADE_STARTED", "bar=\(String(format: "%.2f", after.bar))")
        }
        if after.outgoingProgramStarted && phase == .prerolling && after.bar >= min(0, pair.bStartBar) { phase = .running }
        if after.outgoingProgramStarted && !after.promoted && after.bRolling {
            syncB(pair, deckB, bar: after.bar, secPerBar: secPerBar)
            if let l = live {
                // во время перемотки время B стоит по делу — окно остановок начинаем заново
                if l.seeking { l.watchB = Watch() } else { watchStall(&l.watchB, "B", deckB, l, now: now) }
            }
        }
        if after.bPlaying && !after.promoted && after.bar >= pair.curves.promoteBar,
           case let .rejected(reason) = promote() {
            fallBackToPlainNext(reason)
            return
        }
        if let end = live, end.promoted, end.settleFrom == nil, end.bar >= pair.curves.endBar {
            wrapUp(Self.aRestSec)
        }
    }

    /// Событие перехода для журнала (docs/BLEND_DIAG.md): `op` — сколько длилась операция, с. Вне перехода молчит.
    private func event(_ name: String, op: Double = 0, _ extra: String = "") {
        guard traceActive else { return }
        let ms = Int((max(0, op) * 1000).rounded())
        host.blendEvent(name, extra.isEmpty ? "op=\(ms)" : "op=\(ms) \(extra)")
    }

    /// Переход не состоялся (или сорван): `TRANSITION_FAILED reason=…`, события на этом кончаются.
    private func fail(_ reason: String) {
        guard traceActive else { return }
        event("TRANSITION_FAILED", op: host.now() - traceStartedAt, "reason=\(reason)")
        traceActive = false
    }

    /// `extra` — `aborted=1`, если переход прервали уже после передачи дека (пауза, перемотка, другой трек).
    private func complete(_ extra: String = "") {
        guard traceActive else { return }
        event("TRANSITION_COMPLETED", op: host.now() - traceStartedAt, extra)
        traceActive = false
    }

    /// `TRANSITION_CROSSFADE_PROGRESS` раз в секунду (с прогрева B тоже: по полю `phase` видно, что ещё грузим). Заменил
    /// строку «сведение: …» из `PlaybackEngine.traceBlend`: те же фаза, сдвиг фазы и перемотки; деки — в снимке события.
    private func progress(_ pair: Pair, _ l: Live, now: Double) {
        guard traceActive, now - l.lastProgressAt >= 1 else { return }
        l.lastProgressAt = now
        let x = BlendMath.clamp(l.bar / max(1e-6, pair.curves.endBar), 0, 1)
        let gainA = BlendTimeline.deckValue(pair.curves, side: .a, .gain, bar: l.bar, gainMul: pair.gainMul)
        let gain = gainB(pair, bar: l.bar)
        let bStage = l.deckB == nil ? "loading" : !l.bPlaying ? "preparing" :
            !l.outgoingProgramStarted ? "waitingOutput" : "outputSeen"
        event("TRANSITION_CROSSFADE_PROGRESS", """
        phase=\(phase.rawValue) bar=\(String(format: "%.2f", l.bar)) progress=\(String(format: "%.2f", x)) \
        aProgram=\(l.outgoingProgramStarted ? "curve" : "rest") bStage=\(bStage) \
        plannedGainA=\(String(format: "%.2f", gainA)) plannedGainB=\(String(format: "%.2f", gain)) \
        phase_ms=\(Int(phaseErrMs.rounded())) seeks=\(l.seeks)
        """)
    }

    /// Такт сейчас: до промоута — по A, после — по часам и темпу перехода. Возвращает секунд на такт.
    private func advance(_ pair: Pair, _ l: Live, now: Double) -> Double {
        if !l.promoted {
            l.bar = barOfA(pair)
            l.lastNow = now
            let rate = pair.deckA.rate
            return BlendPlanner.barMs(pair.anA) / 1000 / (rate > 0 ? rate : 1)
        }
        let tempo = pair.fixedTempo ? pair.rateA * pair.anA.bpm : (Self.heldTempo(pair.plan) ?? pair.plan.tempoA)
        let secPerBar = 240 / tempo
        l.bar += (now - l.lastNow) / secPerBar
        l.lastNow = now
        return secPerBar
    }

    private func barOfA(_ pair: Pair) -> Double {
        (pair.deckA.currentTime * 1000 - pair.plan.outMs) / BlendPlanner.barMs(pair.anA)
    }

    /// Темп перехода на iPhone — ровный, без плавного хода от темпа A к темпу B, который на ПК даёт `BlendMix.tempoAt`.
    /// Каждая смена `AVPlayer.rate` на играющем деке — дыра в звуке (журнал сборки 1352: дек вставал на 160–490 мс
    /// на каждой ступеньке, это и есть «лесенка»), а плавный ход давал по шесть ступенек на дек. Поэтому оба дека
    /// идут на темпе A: A не трогаем вовсе, B с самого начала ставится на темп A (пока он тихий) и держит его до
    /// конца перехода. Скорость B контроллер после перехода не пишет: это временный коэффициент, к цели B (скорость
    /// трека / сессии, свой звук, «В темпе трека», иначе 1×) его возвращает плеер после
    /// `hold(false)` (`BlendRateReturn`), а не в момент передачи дека: прежняя ступенька там и была
    /// обрывом ~100 мс. В `rate` плеера и `rateA` следующего плана коэффициент не попадает (P0 2026-12-18).
    /// Менять в обоих местах (Android `BlendController.kt`).
    /// Менять только вместе с `docs/BLEND.md` §6 (на ПК плавный ход остаётся: `<audio>` дыр не даёт).
    static func heldTempo(_ plan: TransitionPlan) -> Double? {
        plan.sync ? plan.tempoA : nil
    }

    private func syncA(_ pair: Pair, bar: Double) {
        guard !pair.fixedTempo, let tempo = Self.heldTempo(pair.plan) else { return }
        setRate(pair.deckA, tempo / pair.anA.bpm)
    }

    private func rateB(_ pair: Pair, bar: Double) -> Double {
        guard !pair.fixedTempo, let tempo = Self.heldTempo(pair.plan) else { return pair.soundB.rate }
        return tempo * pair.plan.beatRatio / pair.anB.bpm
    }

    /// Усиление B (кривая × поправка) на такте — «слышен ли он».
    private func gainB(_ pair: Pair, bar: Double) -> Double {
        BlendTimeline.deckValue(pair.curves, side: .b, .gain, bar: bar, gainMul: pair.gainMul)
    }

    /// Поставить молчащий B на место заранее: к старту он уже стоит на нужной секунде, и старт — один `play()`.
    private func cueB(_ pair: Pair, _ l: Live, _ deck: any BlendDeckControl) {
        l.cue = .pending
        let sec = max(0, BlendTimeline.expectedB(pair.plan, pair.anB, bar: pair.bStartBar)) / 1000
        deck.blendCue(toSec: sec) { [weak self, weak l] latency in
            guard let self, let l, self.live === l else { return }
            l.cue = latency == nil ? .failed : .ready
            self.event("TRANSITION_CUE_RESULT", "ok=\(latency == nil ? 0 : 1)")
            guard let pair = self.pair else { return }
            self.noteSeek(pair, l, what: "перемотка B (заранее)", latency: latency)
        }
    }

    /// Строка журнала про перемотку / cue: задержка, такт и усиление B в момент, когда она кончилась.
    private func noteSeek(_ pair: Pair, _ l: Live, what: String, latency: Double?) {
        let bar = String(format: "%.2f", l.bar)
        let gain = String(format: "%.2f", gainB(pair, bar: l.bar))
        if let latency {
            // cue «уже на месте» отвечает `done(0)` без перемотки — это не замер задержки, оценку не трогаем
            if latency >= Self.realSeekMinSec {
                seekLatencyEstSec = BlendMath.clamp(seekLatencyEstSec * 0.7 + latency * 0.3, 0.05, 1.5)
            }
            host.blendNote("\(what): запрос → готово \(Int((latency * 1000).rounded())) мс, такт \(bar), усиление B \(gain)")
        } else {
            host.blendNote("\(what): не вышла (дек не готов или отменена), такт \(bar), усиление B \(gain)")
        }
    }

    /// Never overlap playback with a pending or failed initial seek/preroll.
    private func startB(_ deck: any BlendDeckControl) {
        guard let l = live, l.cue == .ready else { return }
        let now = host.now()
        l.cuePos = deck.currentTime
        l.measuring = true
        l.playAt = now
        l.bPlaying = true
        l.bStartedAt = now
        deck.play()
        event("TRANSITION_SECOND_DECK_STARTED", "cue=\(l.cue) bar=\(String(format: "%.2f", l.bar))")
    }

    /// После cue-старта: время B пошло — меряем задержку старта (EWMA) и разрешаем следить за фазой.
    private func checkRolling(_ l: Live, _ deck: any BlendDeckControl, now: Double) {
        let waited = now - l.playAt
        if deck.currentTime > l.cuePos + 0.003 {
            l.bRolling = true
            l.rollingAt = now
            if l.measuring {
                // рост видим на тике, а не в момент старта: в среднем с запозданием в пол-тика
                let measured = max(0, waited - Self.tickSec / 2)
                let w = Self.startLatencyWeight
                let next = startLatencySec * (1 - w) + measured * w
                startLatencySec = BlendMath.clamp(next, Self.startLatencyMin, Self.startLatencyMax)
            }
        }
    }

    /// Доли B держатся за сеткой перехода: мелкий уход — не трогаем, средний — медленной подстройкой скорости,
    /// крупный — перемоткой, но только пока B тихий (слышимого B перемотка роняет в ноль на сотни мс).
    private func syncB(_ pair: Pair, _ deck: any BlendDeckControl, bar: Double, secPerBar: Double) {
        let base = rateB(pair, bar: bar)
        guard pair.plan.sync, let l = live else {
            setRate(deck, base)
            return
        }
        // страховка: дек, которого отпустили посреди перемотки, колбэк мог не позвать
        if l.seeking && host.now() - l.lastSeekAt > 3 { l.seeking = false }
        if l.seeking {
            // The seek is in flight: no new rate or phase commands against the decoder.
            return
        }
        let wantMs = BlendTimeline.expectedB(pair.plan, pair.anB, bar: bar)
        let rate = deck.rate > 0 ? deck.rate : 1
        let errMs = (deck.currentTime * 1000 - wantMs) / rate
        phaseErrMs = errMs
        let now = host.now()
        if abs(errMs) > Self.phaseSeekMs && wantMs >= 0 {
            // тихий сейчас и к концу перемотки (кривая может и падать, не только расти)
            let ahead = bar + Self.seekLookahead(latencyEst: seekLatencyEstSec) / max(1e-3, secPerBar)
            let quiet = max(gainB(pair, bar: bar), gainB(pair, bar: ahead)) < Self.audibleGain
            if quiet && l.seeks < Self.maxSeeks && now - l.lastSeekAt >= Self.seekHoldSec {
                l.seeks += 1
                l.lastSeekAt = now
                l.seeking = true
                // провал громкости на 10 мс, потом перемотка (дек сам). Пока она идёт, время B стоит, а сетка уходит:
                // цель берём на такт, где сетка будет к её концу (провал + замеренная задержка), иначе B садится позади
                let leadBars = (Self.dipSec + seekLatencyEstSec) / max(1e-3, secPerBar)
                let aimMs = BlendTimeline.expectedB(pair.plan, pair.anB, bar: bar + leadBars)
                let seekNumber = l.seeks
                let permitEpoch = l.rollingPermitEpoch
                let key = pair.key
                let plan = pair.plan
                let a = pair.deckA
                deck.blendSeek(toSec: aimMs / 1000, ifStillQuiet: { [weak self, weak l, weak deck, weak a] in
                    guard let self, let l, let deck, let a, self.live === l,
                          l.seeking, l.seeks == seekNumber, l.rollingPermitEpoch == permitEpoch,
                          l.bRolling, !l.paused, !l.promoted,
                          l.settleFrom == nil, !deck.isPaused, !a.isPaused,
                          l.deckB === deck, let current = self.pair,
                          current.key == key, current.plan == plan, current.deckA === a,
                          self.host.now() - l.lastSeekAt < 3 else { return false }
                    let map = BlendBarMap.b(current.plan, current.anB)
                    let aBar = self.barOfA(current)
                    let bBar = map.bar(atMs: deck.currentTime * 1000)
                    let destinationBar = map.bar(atMs: aimMs)
                    guard aBar < current.curves.promoteBar else { return false }
                    return Self.rollingCorrectionQuiet(curves: current.curves, aBar: aBar,
                        bBar: bBar, destinationBar: destinationBar,
                        aMsPerBar: BlendPlanner.barMs(current.anA), bMsPerBar: map.msPerBar)
                }, done: { [weak self, weak l] latency in
                    guard let self, let l, self.live === l, l.seeks == seekNumber,
                          let pair = self.pair else { return }
                    l.seeking = false
                    self.noteSeek(pair, l, what: "перемотка B", latency: latency)
                })
                return
            }
        }
        // A gross phase offset is only correctable by a safe seek, not by the 2% fine regulator.
        // In the seek cooldown/after its limit, don't chase hundreds of milliseconds with live rate writes.
        // Keep the last planned speed; small quiet drift may still be corrected below.
        if abs(errMs) > Self.phaseSeekMs { return }
        // Слышимого B скоростью не подстраиваем: каждая ступенька — дыра. Лучше чуть не в бит, чем провал звука.
        guard gainB(pair, bar: bar) < Self.audibleGain else {
            setRate(deck, base * (1 - l.corr))
            return
        }
        // The first moving timestamp after AVPlayer started is often a startup transient
        // (1958/1980). Keep reporting phase error, but don't immediately retune the renderer.
        guard now - l.rollingAt >= Self.rateStartupGuardSec else { return }
        regulate(l, deck, base: base, errMs: errMs, now: now)
    }

    /// Commit-time quiet proof for rolling PCM replacement: the A-based planned bar, B's
    /// actual media-mapped bar, and the proposed destination must all stay below threshold.
    /// Check every curve knot as well as endpoints (a short peak may lie inside the interval).
    /// Raw B gain bounds trimmed gain from above. Conservative 200ms at the renderer's maximum
    /// supported 4x covers a native quantum and control scheduling margin; not acoustic proof.
    static func rollingCorrectionQuiet(curves: BlendCurves, aBar: Double, bBar: Double,
                                       destinationBar: Double, aMsPerBar: Double, bMsPerBar: Double) -> Bool {
        guard [aBar, bBar, destinationBar, aMsPerBar, bMsPerBar].allSatisfy(\.isFinite),
              aMsPerBar > 0, bMsPerBar > 0 else { return false }
        let marginMs = 800.0
        func quiet(_ bar: Double, msPerBar: Double) -> Bool {
            let lo = bar - marginMs / msPerBar, hi = bar + marginMs / msPerBar
            guard lo.isFinite, hi.isFinite, hi < curves.promoteBar else { return false }
            let points = curves.b[.gain] ?? []
            func under(_ at: Double) -> Bool {
                let gain = BlendMix.valueAt(points, rest: curves.rest[.gain], bar: at)
                return gain.isFinite && gain >= 0 && gain < audibleGain
            }
            guard under(lo), under(hi), points.allSatisfy({ point in
                point.bar.isFinite && point.v.isFinite && point.v >= 0 &&
                    (!(lo...hi).contains(point.bar) || point.v < audibleGain)
            }) else { return false }
            // Equal-power interpolation can peak ABOVE both endpoints. Check its
            // analytic interior maximum as well, including partial segments.
            for (from, to) in zip(points, points.dropFirst()) {
                guard from.bar <= to.bar else { return false }
                guard to.shape == .eq, to.bar > from.bar else { continue }
                let x = atan2(to.v, from.v) / (.pi / 2)
                let peakBar = from.bar + (to.bar - from.bar) * x
                if (lo...hi).contains(peakBar), !under(peakBar) { return false }
            }
            return true
        }
        return quiet(aBar, msPerBar: aMsPerBar) && quiet(bBar, msPerBar: bMsPerBar)
            && quiet(destinationBar, msPerBar: bMsPerBar)
    }

    /// Регулятор скорости B: мёртвая зона, цель — `|err|/1000` (не больше `corrMax`) со знаком ошибки; к цели идём
    /// шагами не больше `rateStepMax` и не чаще раза в `rateStepHoldSec`. В зоне цель — 0 (поправка тоже уходит шагами).
    private func regulate(_ l: Live, _ deck: any BlendDeckControl, base: Double, errMs: Double, now: Double) {
        var target = 0.0
        if abs(errMs) > Self.deadZoneMs {
            // ошибка > 0 — B впереди, замедляем
            target = BlendMath.clamp(abs(errMs) / 1000, 0, Self.corrMax) * (errMs > 0 ? 1 : -1)
        }
        if abs(target - l.corr) > 1e-9 && now - l.lastCorrAt >= Self.rateStepHoldSec - 1e-9 {
            l.corr += BlendMath.clamp(target - l.corr, -Self.rateStepMax, Self.rateStepMax)
            l.lastCorrAt = now
        }
        setRate(deck, base * (1 - l.corr))
    }

    /// Журнал остановок: прирост времени файла за окно ≥ 150 мс меньше 0,7 от хода часов — дек встал. Одна запись
    /// на эпизод (пишем, когда ход вернулся или дек остановили).
    private func watchStall(_ w: inout Watch, _ name: String, _ deck: any BlendDeckControl, _ l: Live, now: Double) {
        guard !deck.isPaused else {
            closeStall(&w, name, deck, l, endAt: now)
            w.valid = false
            return
        }
        let pos = deck.currentTime
        guard w.valid else {
            w = Watch(valid: true, t0: now, pos0: pos, since: nil)
            return
        }
        let dt = now - w.t0
        guard dt >= Self.stallWindowSec - 1e-9 else { return }
        let grown = pos - w.pos0
        let windowStart = w.t0
        w.t0 = now
        w.pos0 = pos
        let rate = deck.rate
        let slow = grown < Self.stallRatio * dt * rate
        if name == "B", grown.isFinite, grown >= 0, dt.isFinite, rate.isFinite, rate > 0 {
            l.bClockStall = l.bClockStall == true || slow
        }
        if grown < 0 {
            // перемотка назад — не остановка
            closeStall(&w, name, deck, l, endAt: windowStart)
        } else if slow {
            if w.since == nil { w.since = windowStart }
        } else {
            closeStall(&w, name, deck, l, endAt: windowStart)
        }
    }

    /// Незакрытые остановки — в журнал (дек перестали сторожить: промоут, конец или отмена перехода).
    private func flushStalls(_ l: Live) {
        let now = host.now()
        if let pair { closeStall(&l.watchA, "A", pair.deckA, l, endAt: now) }
        if let deckB = l.deckB { closeStall(&l.watchB, "B", deckB, l, endAt: now) }
    }

    private func closeStall(_ w: inout Watch, _ name: String, _ deck: any BlendDeckControl, _ l: Live, endAt: Double) {
        guard let since = w.since else { return }
        w.since = nil
        let ms = max(0, Int(((endAt - since) * 1000).rounded()))
        let rate = String(format: "%.3f", deck.rate)
        // не через `event`: остановку могут дописать уже после конца перехода (`flushStalls` в `reset`)
        host.blendEvent("DECK_STALL", "op=\(ms) deck=\(name) ms=\(ms) rate=\(rate) seeks=\(l.seeks)")
    }

    private enum PromotionResult { case committed, rejected(String) }

    /// B стал текущим: плеер принимает играющий дек; A догорает по кривой и освобождается через 300 мс — а у «Эха»
    /// (`promoteBar < endBar`) его отпускает `wrapUp`: хвост эха A ещё звучит, пауза через 300 мс его оборвала бы.
    @discardableResult
    private func promote() -> PromotionResult {
        guard let pair, let l = live, let deckB = l.deckB, !l.paused, !l.promoted,
              l.outgoingProgramStarted, !l.seeking, deckB.outputConfirmed() else { return .rejected("нет_вывода_B") }
        let deckA = pair.deckA
        event("TRANSITION_PROMOTING_STARTED", "bar=\(String(format: "%.2f", l.bar))")
        event("PROMOTE_STARTED", "listened_ms=\(Int(((host.now() - l.bStartedAt) * 1000).rounded()))")
        flushStalls(l)
        let switchStart = host.now()
        host.promote(deckB, listenedMs: (switchStart - l.bStartedAt) * 1000) {
            l.promoted = true
            l.promoteAt = switchStart
            phase = .promoting
            var stat = Self.stat(of: pair.plan, pair.anA, pair.anB)
            stat.bClockStall = l.bClockStall
            done = BlendDone(from: pair.a, to: pair.b, kind: pair.plan.kind, stat: stat)
            event("PROMOTE_NEW_DECK_ACTIVATED")
        }
        guard l.promoted else {
            event("PROMOTE_REJECTED", "reason=ownership")
            return .rejected("сменилась_дека") // caller restores A and disposes only the rejected B
        }
        event("PROMOTE_PRIMARY_DECK_SWITCHED", op: host.now() - switchStart)
        if pair.curves.promoteBar >= pair.curves.endBar {
            later(Self.cancelSec) { [weak self] in self?.releaseA(l, deckA) }
        }
        return .committed
    }

    private func restoreOutgoing(_ pair: Pair, _ l: Live) {
        guard l.outgoingProgramStarted else { return }
        pair.deckA.blendRamp(.values(pair.curves.rest, seconds: Self.cancelSec))
        setRate(pair.deckA, pair.rateA, immediate: true)
    }

    private func fallBackToPlainNext(_ reason: String) {
        guard let pair, let l = live, !l.promoted else { return }
        rememberFailure(pair, directHLS: reason == "нет_PCM_HLS")
        flushStalls(l)
        fail(reason)
        restoreOutgoing(pair, l)
        let deck = l.deckB
        reset()
        phase = .fallback
        if let deck { host.preparePlainNext(deck) }
        onFallback?(Self.stat(of: pair.plan, pair.anA, pair.anB))
    }

    private func releaseA(_ l: Live, _ deckA: any BlendDeckControl) {
        if l.aReleased { return }
        l.aReleased = true
        host.release(deckA)
        event("PROMOTE_COMPLETED", op: host.now() - l.promoteAt)
        // сведение уже доиграло (settle), ждали только отпускания A
        if l.settled { complete() }
    }

    /// Конец перехода: A уходит в тишину и отпускается, B — в нейтраль. Скорость B здесь НЕ пишем: каждая запись
    /// `AVPlayer.rate` на играющем деке — обрыв звука на 100–500 мс (раньше тут была ступенька к собственной скорости
    /// B — «дыра в момент передачи дека», 1.0.1). К цели B возвращает плеер позже и мягко (`BlendRateReturn`).
    /// Менять в обоих местах (Android `BlendController.kt`).
    private func wrapUp(_ sec: Double) {
        guard let pair, let l = live else { return }
        let deckA = pair.deckA
        deckA.blendRamp(.gain(0, seconds: sec))
        later(sec) { [weak self] in
            self?.releaseA(l, deckA)
        }
        if let deckB = l.deckB {
            // к концу перехода поправка громкости уже 1 (`BlendTimeline.trim`); оборвали раньше — остаток уходит плавно
            let trim = BlendTimeline.trim(pair.curves, side: .b, bar: l.bar, gainMul: pair.gainMul)
            deckB.blendRamp(.values(pair.curves.rest.with(.gain, trim), seconds: sec))
            if trim != 1 { deckB.blendRamp(.gain(1, seconds: Self.gainSettleSec)) }
        }
        host.hold(false)
        l.settleFrom = host.now()
        l.paused = false
        if timer == nil { loop() }
    }

    /// После перехода сдвиг тона B плавно уходит за 8 тактов.
    private func settle(_ pair: Pair, from: Double, now: Double) {
        let sec = Self.shiftSettleBars * 240 / pair.plan.tempoB
        let x = pair.plan.shift != 0 ? (now - from) / sec : 1
        live?.deckB?.blendShift(x >= 1 ? 1 : Self.ratio(semitones: pair.plan.shift * (1 - x)))
        if x >= 1 { reset() }
    }

    // MARK: - отложенные дела

    private func later(_ sec: Double, _ run: @escaping @MainActor () -> Void) {
        jobSeq += 1
        let id = jobSeq
        let t = host.after(sec) { [weak self] in self?.runJob(id) }
        jobs[id] = (t, run)
    }

    private func runJob(_ id: Int) {
        guard let job = jobs.removeValue(forKey: id) else { return }
        job.run()
    }

    /// Отложенное прошлого перехода — сейчас (новый не ждёт, пока старый B отпустят).
    private func flush() {
        for id in jobs.keys.sorted() {
            guard let job = jobs.removeValue(forKey: id) else { continue }
            job.timer.cancel()
            job.run()
        }
    }

    @discardableResult
    private func drop() -> Bool {
        if let l = live {
            if let pair, !l.promoted { restoreOutgoing(pair, l) }
            if let deckB = l.deckB { host.release(deckB) }
        }
        // план сбросили до передачи дека — провал; после (переход дошёл, ждём отпускания A) — это не провал (как ПК `drop`)
        if let l = live, l.settleFrom == nil, !l.promoted { fail("сброс_плана") }
        reset()
        return false
    }

    private func reset() {
        let ended = live
        if let l = live { flushStalls(l) }
        let held = live != nil && live?.settleFrom == nil
        token += 1
        ended?.cancelPendingLoad?()
        ended?.cancelPendingLoad = nil
        stopTimer()
        setPair(nil)
        live = nil
        current = nil
        phase = .idle
        phaseErrMs = 0
        if held { host.hold(false) }
        // конец перехода: B в нейтрали, удержание снято. Не отпущен A — `TRANSITION_COMPLETED` напишет `releaseA`
        if traceActive, let ended {
            if ended.promoted, !ended.aReleased {
                ended.settled = true
            } else {
                complete()
            }
        }
    }

    /// Скорость дека. Плавная смена темпа по плану («лесенка», жалоба владельца 2026-12-13 в четвёртый раз): каждая запись
    /// `AVPlayer.rate` на играющем деке — микродыра, а рамп темпа раньше давал их по полтора десятка в секунду. Теперь
    /// ступенька не меньше `rateEpsRel` и не чаще раза в `rateHoldSec`; большой скачок и установка «с места»
    /// (`immediate`) идут сразу. Чужую запись (скорость дека сменили не мы) тоже не задерживаем.
    private func setRate(_ deck: any BlendDeckControl, _ rate: Double, immediate: Bool = false) {
        let diff = abs(deck.rate - rate)
        guard diff > rate * Self.rateEpsRel else { return }
        let id = ObjectIdentifier(deck)
        let now = host.now()
        if !immediate, diff < rate * Self.rateJump, let memo = rateMemo[id],
           abs(memo.value - deck.rate) < 1e-4, now - memo.at < Self.rateHoldSec { return }
        let previous = deck.rate
        deck.rate = rate
        if traceActive, let pair, let l = live {
            let side = deck === pair.deckA ? "A" : "B"
            let rollingMs = side == "B" && l.bRolling ? Int((max(0, now - l.rollingAt) * 1000).rounded()) : -1
            event("TRANSITION_RATE_WRITE", "deck=\(side) from=\(String(format: "%.3f", previous)) to=\(String(format: "%.3f", rate)) rolling_ms=\(rollingMs)")
        }
        rateMemo[id] = (value: rate, at: now)
    }
}
