import Foundation
import Synchronization
import os

// Цепочка дека сведения внутри `AudioTap` (docs/BLEND.md §3, §13) — то же, что `deck-chain.ts` на ПК:
// громкость → изолятор (полки 180 Гц и 3200 Гц, колокол 1000 Гц) → ФВЧ → ФНЧ → эхо (задержка до 4 с, в обратной
// связи ФВЧ 300 Гц) → сдвиг тона. Значения — `BlendDeckAutomation` по времени файла, пересчёт раз в 64 кадра,
// громкость и смесь тона внутри куска — плавно. Без перехода — обход, звук не трогается.
//
// Главный поток пишет команды в ящик под замком, звуковой поток забирает их без ожидания (занят — в следующий
// раз), как `AudioTapParams`.

/// Часы монитора рендера: `mach_absolute_time`, секунды. Одни и для звукового потока (сырые тики), и для главного.
enum BlendClock {
    static let timebase: mach_timebase_info_data_t = {
        var info = mach_timebase_info_data_t()
        mach_timebase_info(&info)
        return info.denom == 0 ? mach_timebase_info_data_t(numer: 1, denom: 1) : info
    }()

    static func seconds(ticks: UInt64) -> Double {
        Double(ticks) * Double(timebase.numer) / Double(timebase.denom) / 1e9
    }

    static func now() -> Double {
        seconds(ticks: mach_absolute_time())
    }
}

/// Буферы проверяются по геометрии, а не по амплитуде: тишина в записи тоже валидный PCM.
struct BlendPCMLayout {
    let frames: Int
    let channels: Int
    private(set) var seen = 0

    mutating func add(channels n: Int, bytes: Int, hasData: Bool) -> Bool {
        guard frames > 0, n > 0, n <= channels - seen, hasData,
              bytes / MemoryLayout<Float>.stride / n >= frames else { return false }
        seen += n
        return true
    }

    var complete: Bool { channels > 0 && seen == channels }
}

/// Только признаки сигнала до/после DSP и монотонная метка последнего блока. Не измерение динамика.
struct BlendPCMObservation: Sendable {
    var began: UInt64 = 0 // monotonic boundary for this tap prepare/unprepare generation
    var block: UInt64 = 0
    var inputSignal: Bool?
    var outputSignal: Bool?
    var inputPeak: Float?
    var outputPeak: Float?
    var mediaStartMs: Double? // source-media timestamp of THIS callback, not acoustic delivery time
    var effectsMask: Int?
    var appliedDip: Float?
    var programActive: Bool?
    var validBlocks = 0
    var badBlocks = 0
    var lastBad: UInt64 = 0
    var prepares = 0
    var unprepares = 0

    // First adjacent callbacks bracketing the latest rate request (ticks). Diagnostic only.
    var rateRequest: UInt64 = 0
    var rateBefore: UInt64 = 0
    var rateAfter: UInt64 = 0
    var rateBlockBudget: Double = 0

    var rateCallbackNote: String? {
        guard rateBefore != 0, rateBefore <= rateRequest, rateAfter > rateRequest else { return nil }
        return String(format: "tapSpanMs=%.1f blockBudgetMs=%.1f tapAfterRequestMs=%.1f",
                      BlendClock.seconds(ticks: rateAfter - rateBefore) * 1000, rateBlockBudget * 1000,
                      BlendClock.seconds(ticks: rateAfter - rateRequest) * 1000)
    }

    /// Фиксированный порог −80 dBFS по пику; не применяется в решениях о переходе.
    static func signal(_ value: Float) -> Bool { value.isFinite && abs(value) > 0.0001 }

    func trace(now: Double) -> String {
        guard block != 0 else { return "PCM(нет)" }
        func flag(_ observed: Bool?) -> String { observed.map { $0 ? "1" : "0" } ?? "?" }
        // The journal uses the nearest millisecond; truncation can turn a one-second interval into 999 ms.
        let age = Int((max(0, now - BlendClock.seconds(ticks: block)) * 1000).rounded())
        return "PCM(age_ms=\(age),in=\(flag(inputSignal)),out=\(flag(outputSignal)))"
    }
}

/// Дырка в звуке, замеренная на звуковом потоке: когда кончилась (`BlendClock`) и сколько длилась, мс.
struct BlendRenderGap: Sendable, Equatable {
    var endSec: Double
    var ms: Double
}

/// Что монитор рендера накопил с прошлого забора.
struct BlendRenderReport: Sendable, Equatable {
    var gaps: [BlendRenderGap] = []
    var prepares = 0
    var unprepares = 0
}

final class BlendDeckDSP: @unchecked Sendable {
    static let subFrames = 64
    /// Пауза между двумя вызовами `process` дольше длины блока на столько секунд — дырка (`AUDIO_GAP`).
    static let gapSlackSec = 0.06
    /// Сколько дырок помещается в кольцо между двумя заборами главного потока (50 мс тик — с огромным запасом).
    static let gapCapacity = 8
    /// За столько секунд провал уходит в 0 и возвращается в 1 (линейно, по кускам) — `BlendController.dipSec`.
    static let dipSec = 0.01
    /// Хвост эха после выключения посыла — столько задержек (обратная связь ≤ 0,5 — за 8 повторов затихает).
    static let echoTailRepeats = 8
    private static let maxChannels = 8
    private static let filterSlots = 6
    /// ФНЧ выше этой доли частоты дискретизации — обход (в покое он на Найквисте).
    private static let lpBypassShare = 0.45
    private static let hpBypassHz = BlendChain.hpRestHz + 0.5

    private struct Inbox: Sendable {
        var program: BlendDeckProgram?
        var echoDelaySec = 0.0
        var restart = false
        var ramps: [BlendRamp] = []
        var shift = 1.0
        /// Цель множителя «провала» перед перемоткой: 0 — тишина, 1 — без провала.
        var dip: Float = 1
        var version = 0
    }

    private struct Filters {
        var low = FloatBiquad(.identity), mid = FloatBiquad(.identity), high = FloatBiquad(.identity)
        var hp = FloatBiquad(.identity), lp = FloatBiquad(.identity)
        var lowOn = false, midOn = false, highOn = false, hpOn = false, lpOn = false
    }

    /// Кусок блока в 64 кадра: значения на его конце и откуда идём.
    private struct Sub {
        var gain0: Float = 1, gain1: Float = 1
        var filters = Filters()
        var send: Float = 0, feedback: Float = 0
        var echo = false
        var ratio = 1.0
        var mix0: Float = 0, mix1: Float = 0
    }

    /// Монитор рендера: счётчики кольца дырок, `prepare` / `unprepare` и скорость дека. Сами дырки лежат в буферах,
    /// выделенных в `init` (`gapEnds`, `gapMillis`): на звуковом потоке они только перезаписываются по индексу — ни массивов
    /// (копирование при записи — аллокация), ни кучи. Замок защищает и счётчики, и буферы; звуковой поток берёт его
    /// `withLockIfAvailable` (занят — пропуск), главный — `withLock`.
    private struct Monitor: Sendable {
        var count = 0
        var next = 0
        var prepares = 0
        var unprepares = 0
        var observation = BlendPCMObservation()
        /// Скорость дека (`AVPlayer.rate`), которую главный поток передал сюда: тап стоит до растяжки времени, и на
        /// 0,5× блоки приходят вдвое реже (`noteBlock`).
        var speed = 1.0
    }

    private let inbox = OSAllocatedUnfairLock(initialState: Inbox())
    private let monitor = OSAllocatedUnfairLock(initialState: Monitor())
    // An invalid callback must revoke admission even when best-effort diagnostics cannot get the
    // monitor lock. A monotonic max also handles callbacks observed out of completion order.
    private let invalidPCMThrough = Atomic<UInt64>(0)
    private let ticksNumer: UInt64
    private let ticksDenom: UInt64
    /// Кольцо дырок: конец (тики) и длина (мс). Пишет звуковой поток, читает главный — оба под замком `monitor`.
    private let gapEnds = UnsafeMutablePointer<UInt64>.allocate(capacity: BlendDeckDSP.gapCapacity)
    private let gapMillis = UnsafeMutablePointer<Float>.allocate(capacity: BlendDeckDSP.gapCapacity)
    /// Копия кольца для главного потока (`takeRenderReport`): под замком кладём сюда, дальше читаем без него.
    private let snapEnds = UnsafeMutablePointer<UInt64>.allocate(capacity: BlendDeckDSP.gapCapacity)
    private let snapMillis = UnsafeMutablePointer<Float>.allocate(capacity: BlendDeckDSP.gapCapacity)

    // звуковой поток
    /// Время прошлого `process` (тики) и длина его блока при скорости 1×, с — монитор рендера. 0 — прошлого блока нет
    /// (начало, перестройка). `speedSeen` — скорость, которую звуковой поток видел на прошлом блоке.
    private var lastBlockTicks: UInt64 = 0
    private var lastBlockSec = 0.0
    private var speedSeen = 1.0
    private var seen = 0
    private var ready = false
    private var fresh = false
    private var sampleRate = 44100.0
    private var channels = 0
    private var automation = BlendDeckAutomation()
    private var shift = 1.0
    /// Провал перед перемоткой: множитель громкости поверх кривых (не рампа — рампы после конца «держатся»).
    private var dipTarget: Float = 1
    private var dipGain: Float = 1
    private var pitchMix: Float = 0
    private var lastValues = BlendDeckAutomation.rest
    private var lastFilters = Filters()
    private var echoHp = FloatBiquad(.identity)
    private var delaySamples = 0
    private var delayLength = 1
    private var delayWrite = 0
    private var writeBase = 0
    private var tailFrames = 0
    private var subCount = 0
    private var subCapacity = 0
    private var subs: UnsafeMutablePointer<Sub>?
    private var delay: UnsafeMutablePointer<Float>?
    private let states = UnsafeMutablePointer<BiquadState>.allocate(capacity: filterSlots * maxChannels)
    private var shifters: [PitchShifter] = []

    init() {
        ticksNumer = UInt64(BlendClock.timebase.numer)
        ticksDenom = UInt64(BlendClock.timebase.denom)
        states.initialize(repeating: BiquadState(), count: Self.filterSlots * Self.maxChannels)
        gapEnds.initialize(repeating: 0, count: Self.gapCapacity)
        gapMillis.initialize(repeating: 0, count: Self.gapCapacity)
        snapEnds.initialize(repeating: 0, count: Self.gapCapacity)
        snapMillis.initialize(repeating: 0, count: Self.gapCapacity)
    }

    deinit {
        gapEnds.deallocate()
        gapMillis.deallocate()
        snapEnds.deallocate()
        snapMillis.deallocate()
        states.deallocate()
        subs?.deallocate()
        delay?.deallocate()
    }

    // MARK: главный поток

    /// Новый переход (nil — дек снова обычный). Рампы и сдвиг тона сбрасываются.
    func start(_ program: BlendDeckProgram?, echoDelaySec: Double) {
        inbox.withLock {
            $0.program = program
            $0.echoDelaySec = echoDelaySec
            $0.restart = true
            $0.ramps = []
            $0.shift = 1
            $0.dip = 1
            $0.version &+= 1
        }
    }

    /// Провал громкости: true — плавно в тишину за `dipSec`, false — обратно к 1. Кривые и рампы не трогает.
    func setDip(_ down: Bool) {
        inbox.withLock {
            $0.dip = down ? 0 : 1
            $0.version &+= 1
        }
    }

    func ramp(_ ramp: BlendRamp) {
        inbox.withLock {
            $0.ramps.append(ramp)
            $0.version &+= 1
        }
    }

    /// Сдвиг тона, множитель частоты (1 — без сдвига).
    func setShift(_ ratio: Double) {
        inbox.withLock {
            $0.shift = ratio
            $0.version &+= 1
        }
    }

    /// Скорость дека для монитора рендера (главный поток; при смене скорости, `play()` и каждом тике монитора). Тап стоит
    /// до растяжки времени: на 0,5× блоки приходят вдвое реже — это не дыра.
    func setSpeed(_ speed: Double) {
        let value = speed.isFinite && speed > 0 ? speed : 1
        monitor.withLock { $0.speed = value }
    }

    /// Main thread, immediately before submitting a rate change. prepare/unprepare reset the window.
    func markRateRequest() {
        monitor.withLock {
            $0.observation.rateRequest = mach_absolute_time()
            $0.observation.rateBefore = 0
            $0.observation.rateAfter = 0
        }
    }

    /// Nonempty AudioTap block, in the same monotonic clock as BlendClock.
    var pcmObservation: BlendPCMObservation {
        monitor.withLock { state in
            var snapshot = state.observation
            let rejected = invalidPCMThrough.load(ordering: .acquiring)
            snapshot.lastBad = rejected > snapshot.began ? rejected : 0
            snapshot.prepares = state.prepares
            snapshot.unprepares = state.unprepares
            return snapshot
        }
    }
    /// Playback admission (including rate return): never authorize a handoff with the last
    /// valid block if the same tap has since reported an error/empty buffer. Raw history
    /// remains in pcmObservation for diagnosis. Amplitude is intentionally not a criterion.
    var latestPCMBlock: UInt64 {
        let sample = pcmObservation
        return sample.block > sample.lastBad ? sample.block : 0
    }

    /// Забрать накопленное монитором рендера (главный поток): дырки по порядку и счётчики графа. Кольцо очищается.
    /// Значения копируются под замком (звуковой поток пишет туда же), массив собирается уже вне замка.
    func takeRenderReport() -> BlendRenderReport {
        let cap = Self.gapCapacity
        let taken = monitor.withLock { (m: inout Monitor) -> (count: Int, prepares: Int, unprepares: Int) in
            let first = m.count == cap ? m.next : 0
            for k in 0 ..< m.count {
                let i = (first + k) % cap
                snapEnds[k] = gapEnds[i]
                snapMillis[k] = gapMillis[i]
            }
            let out = (count: m.count, prepares: m.prepares, unprepares: m.unprepares)
            m.count = 0
            m.next = 0
            return out
        }
        var report = BlendRenderReport(prepares: taken.prepares, unprepares: taken.unprepares)
        for k in 0 ..< taken.count {
            report.gaps.append(BlendRenderGap(endSec: BlendClock.seconds(ticks: snapEnds[k]), ms: Double(snapMillis[k])))
        }
        return report
    }

    // MARK: звуковой поток

    /// Начало каждого вызова `process` тапа: если после прошлого блока прошло больше его длины + запас — записать дырку.
    /// Длина блока — frames / sampleRate × max(1, 1/скорость): на замедленном деке блоки идут реже (slowed, синк темпа),
    /// на быстром — не чаще длины блока. Скорость взята меньшая из прошлой и нынешней, чтобы смена скорости не давала
    /// ложной дырки. Без аллокаций и ожидания: замок — только `withLockIfAvailable`. Паузу плеера отличает от дырки главный поток.
    func noteBlock(frames: Int, at now: UInt64 = mach_absolute_time(), inputSignal: Bool? = nil, outputSignal: Bool? = nil,
                   inputPeak: Float? = nil, outputPeak: Float? = nil, effectsMask: Int? = nil, mediaStartMs: Double? = nil) {
        let previous = lastBlockTicks
        let speed = monitor.withLockIfAvailable { state in
            if frames > 0, now > state.observation.began {
                let mark = state.observation.rateRequest
                // previous advances on EVERY valid callback, even when this try-lock failed.
                // Never substitute a later pair if the straddling callback could not be recorded.
                if mark != 0, state.observation.rateAfter == 0, previous > state.observation.began,
                   previous <= mark, mark < now,
                   lastBlockSec > 0, invalidPCMThrough.load(ordering: .acquiring) < previous {
                    state.observation.rateBefore = previous
                    state.observation.rateAfter = now
                    let slowest = max(0.25, min(state.speed, speedSeen))
                    state.observation.rateBlockBudget = lastBlockSec * max(1, 1 / slowest)
                }
                state.observation.block = now
                state.observation.inputSignal = inputSignal
                state.observation.outputSignal = outputSignal
                state.observation.inputPeak = inputPeak
                state.observation.effectsMask = effectsMask
                state.observation.outputPeak = outputPeak
                state.observation.mediaStartMs = mediaStartMs
                state.observation.appliedDip = dipGain
                state.observation.programActive = !automation.isIdle
                state.observation.validBlocks &+= 1
            }
            return state.speed
        } ?? speedSeen
        let slowest = max(0.25, min(speed, speedSeen))
        let expected = lastBlockSec * max(1, 1 / slowest)
        lastBlockTicks = now
        lastBlockSec = frames > 0 ? Double(frames) / sampleRate : 0
        speedSeen = speed
        guard previous != 0, now > previous, ticksDenom > 0 else { return }
        let elapsed = Double((now - previous) * ticksNumer / ticksDenom) / 1e9
        guard elapsed > expected + Self.gapSlackSec else { return }
        let gapMs = Float((elapsed - expected) * 1000)
        _ = monitor.withLockIfAvailable { (m: inout Monitor) in
            self.gapEnds[m.next] = now
            self.gapMillis[m.next] = gapMs
            m.next = (m.next + 1) % BlendDeckDSP.gapCapacity
            m.count = min(BlendDeckDSP.gapCapacity, m.count + 1)
        }
    }

    // Geometry/error observation: does not qualify as fresh PCM for the existing handoff gate.
    func noteInvalidBlock() {
        let now = mach_absolute_time()
        invalidPCMThrough.max(now, ordering: .releasing)
        // Counters alone are best-effort. The invalidation above never waits on the real-time thread.
        _ = monitor.withLockIfAvailable {
            if now > $0.observation.began { $0.observation.badBlocks &+= 1 }
        }
    }

    func prepare(sampleRate rate: Double, channels count: Int, maxFrames: Int) {
        monitor.withLock {
            $0.prepares &+= 1
            $0.observation = BlendPCMObservation(began: mach_absolute_time())
        }
        lastBlockTicks = 0
        sampleRate = rate > 0 ? rate : 44100
        channels = min(max(0, count), Self.maxChannels)
        subs?.deallocate()
        subCapacity = max(1, maxFrames / Self.subFrames + 2)
        subs = .allocate(capacity: subCapacity)
        subs?.initialize(repeating: Sub(), count: subCapacity)
        delay?.deallocate()
        delayLength = Int(BlendChain.echoMaxSec * sampleRate) + 1
        delay = .allocate(capacity: delayLength * max(1, channels))
        delay?.initialize(repeating: 0, count: delayLength * max(1, channels))
        shifters = (0 ..< channels).map { _ in PitchShifter() }
        echoHp = FloatBiquad(.highPass(frequency: BlendChain.echoHpHz, q: BlendMix.qRest, sampleRate: sampleRate))
        delaySamples = min(delayLength - 1, delaySamples)
        clear()
        lastFilters = Self.filters(lastValues, sampleRate: sampleRate)
        ready = channels > 0
    }

    func unprepare() {
        monitor.withLock {
            $0.unprepares &+= 1
            $0.observation = BlendPCMObservation(began: mach_absolute_time())
        }
        lastBlockTicks = 0
        ready = false
    }

    /// Начало блока: значения кусков. false — переход не идёт, `process` звать не надо.
    /// startMs — время файла первого кадра (nil — неизвестно), durationMs — сколько файла в блоке.
    func begin(startMs: Double?, durationMs: Double, frames: Int) -> Bool {
        guard ready, frames > 0, let subs else { return false }
        pullInbox()
        guard !automation.isIdle || shift != 1 || pitchMix > 0 || tailFrames > 0 || dipGain != 1 || dipTarget != 1 else {
            return false
        }
        let msPerFrame = durationMs > 0 ? durationMs / Double(frames) : 1000 / sampleRate
        subCount = min(subCapacity, (frames + Self.subFrames - 1) / Self.subFrames)
        // сразу после новой программы ход громкости — не от покоя (1), а от первого значения: иначе B хлопнет
        var gain: Float? = fresh ? nil : Float(automation.current.gain)
        fresh = false
        for k in 0 ..< subCount {
            let first = k * Self.subFrames
            let count = k == subCount - 1 ? frames - first : Self.subFrames
            let dt = Double(count) / sampleRate
            let values = automation.step(ms: startMs.map { $0 + Double(first + count) * msPerFrame }, dt: dt)
            if values != lastValues {
                lastValues = values
                lastFilters = Self.filters(values, sampleRate: sampleRate)
            }
            let dip0 = dipGain
            let dipStep = Float(dt / Self.dipSec)
            dipGain = dipTarget > dipGain ? min(dipTarget, dipGain + dipStep) : max(dipTarget, dipGain - dipStep)
            let mix0 = pitchMix
            let target: Float = abs(shift - 1) > 0.0005 ? 1 : 0
            let stepMix = Float(dt / BlendChain.pitchXfadeSec)
            pitchMix = target > pitchMix ? min(target, pitchMix + stepMix) : max(target, pitchMix - stepMix)
            let echoOn = values.echoSend > 0 || values.feedback > 0
            tailFrames = echoOn ? delaySamples * Self.echoTailRepeats : max(0, tailFrames - count)
            subs[k] = Sub(
                gain0: (gain ?? Float(values.gain)) * dip0, gain1: Float(values.gain) * dipGain, filters: lastFilters,
                send: Float(values.echoSend), feedback: Float(values.feedback),
                echo: delaySamples > 0 && (echoOn || tailFrames > 0),
                ratio: shift, mix0: mix0, mix1: pitchMix
            )
            gain = Float(values.gain)
        }
        writeBase = delayWrite
        delayWrite = (delayWrite + frames) % delayLength
        return true
    }

    /// Один отсчёт канала `channel` на кадре `frame` блока, начатого `begin`.
    @inline(__always)
    func process(_ x: Float, channel: Int, frame: Int) -> Float {
        guard channel < channels, let subs, subCount > 0 else { return x }
        let s = subs[min(frame / Self.subFrames, subCount - 1)]
        let t = Float(frame % Self.subFrames) / Float(Self.subFrames)
        let st = states + channel * Self.filterSlots
        var y = x * (s.gain0 + (s.gain1 - s.gain0) * t)
        let f = s.filters
        if f.lowOn { y = st[0].process(y, f.low) }
        if f.midOn { y = st[1].process(y, f.mid) }
        if f.highOn { y = st[2].process(y, f.high) }
        if f.hpOn { y = st[3].process(y, f.hp) }
        if f.lpOn { y = st[4].process(y, f.lp) }
        if s.echo, let delay {
            let line = delay + channel * delayLength
            let w = (writeBase + frame) % delayLength
            let d = line[(w - delaySamples + delayLength) % delayLength]
            line[w] = y * s.send + s.feedback * st[5].process(d, echoHp)
            y += d
        }
        let mix = s.mix0 + (s.mix1 - s.mix0) * t
        if mix > 0 {
            let wet = shifters[channel].process(y, ratio: s.ratio)
            y += (wet - y) * mix
        }
        return y
    }

    private func pullInbox() {
        let taken = inbox.withLockIfAvailable { (box: inout Inbox) -> Inbox? in
            let out = box
            box.ramps = []
            box.restart = false
            return out
        }
        guard let got = taken, let box = got, box.version != seen else { return }
        seen = box.version
        if box.restart {
            automation.start(box.program)
            fresh = true
            delaySamples = min(delayLength - 1, max(0, Int((box.echoDelaySec * sampleRate).rounded())))
            clear()
        }
        for ramp in box.ramps { automation.enqueue(ramp) }
        shift = box.shift
        dipTarget = box.dip
    }

    private func clear() {
        states.update(repeating: BiquadState(), count: Self.filterSlots * Self.maxChannels)
        delay?.update(repeating: 0, count: delayLength * max(1, channels))
        tailFrames = 0
        pitchMix = 0
        shifters.forEach { $0.reset() }
    }

    private static func filters(_ v: DeckValues, sampleRate sr: Double) -> Filters {
        var f = Filters()
        let iso = { (db: Double) in min(BlendChain.isoMaxDb, max(BlendChain.isoMinDb, db)) }
        if v.low != 0 {
            f.low = FloatBiquad(.lowShelf(frequency: BlendChain.lowHz, gainDb: iso(v.low), sampleRate: sr))
            f.lowOn = true
        }
        if v.mid != 0 {
            f.mid = FloatBiquad(.peaking(frequency: BlendChain.midHz, gainDb: iso(v.mid), q: BlendChain.midQ, sampleRate: sr))
            f.midOn = true
        }
        if v.high != 0 {
            f.high = FloatBiquad(.highShelf(frequency: BlendChain.highHz, gainDb: iso(v.high), sampleRate: sr))
            f.highOn = true
        }
        if v.hpHz > hpBypassHz {
            f.hp = FloatBiquad(.highPass(frequency: min(v.hpHz, sr * lpBypassShare), q: max(0.1, v.hpQ), sampleRate: sr))
            f.hpOn = true
        }
        if v.lpHz < sr * lpBypassShare {
            f.lp = FloatBiquad(.lowPass(frequency: max(20, v.lpHz), q: BlendMix.qRest, sampleRate: sr))
            f.lpOn = true
        }
        return f
    }
}

extension Biquad {
    /// ФВЧ второго порядка (RBJ), как `highpass` Web Audio.
    static func highPass(frequency: Double, q: Double, sampleRate: Double) -> Biquad {
        let w0 = 2 * Double.pi * frequency / sampleRate
        let cosw = cos(w0), alpha = sin(w0) / (2 * q), a0 = 1 + alpha
        return Biquad(b0: (1 + cosw) / 2 / a0, b1: -(1 + cosw) / a0, b2: (1 + cosw) / 2 / a0,
                      a1: -2 * cosw / a0, a2: (1 - alpha) / a0)
    }

    /// ФНЧ второго порядка (RBJ), как `lowpass` Web Audio.
    static func lowPass(frequency: Double, q: Double, sampleRate: Double) -> Biquad {
        let w0 = 2 * Double.pi * frequency / sampleRate
        let cosw = cos(w0), alpha = sin(w0) / (2 * q), a0 = 1 + alpha
        return Biquad(b0: (1 - cosw) / 2 / a0, b1: (1 - cosw) / a0, b2: (1 - cosw) / 2 / a0,
                      a1: -2 * cosw / a0, a2: (1 - alpha) / a0)
    }
}
