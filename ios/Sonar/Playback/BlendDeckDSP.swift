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

/// Diagnostics on the input of an individual AVAudioMix track. Never the final device output.
struct BlendPCMFlightBucket: Sendable {
    /// Bounded, decimated statistics at the tap only. No PCM samples survive the callback.
    /// Measurements are weighted by sampled frame pairs, not duration or acoustic output.
    struct Stereo: Sendable {
        var pairs = 0, rejected = 0, hotL = 0, hotR = 0
        var energyL = 0.0, energyR = 0.0, cross = 0.0

        static func measure(frames: Int, read: (Int) -> (Float, Float)) -> Stereo {
            var result = Stereo()
            guard frames > 0 else { return result }
            let step = (frames - 1) / 64 + 1
            var i = 0
            while i < frames {
                let (l, r) = read(i)
                if l.isFinite && r.isFinite {
                    let x = Double(l), y = Double(r)
                    result.pairs += 1
                    result.energyL += x * x
                    result.energyR += y * y
                    result.cross += x * y
                    if abs(x) > 0.9 { result.hotL += 1 }
                    if abs(y) > 0.9 { result.hotR += 1 }
                } else { result.rejected += 1 }
                i += step
            }
            return result
        }

        mutating func merge(_ rhs: Stereo) {
            pairs += rhs.pairs; rejected += rhs.rejected
            hotL += rhs.hotL; hotR += rhs.hotR
            energyL += rhs.energyL; energyR += rhs.energyR; cross += rhs.cross
        }

        // All logarithms and strings are computed on the journal queue.
        var leftRMS: Float? { pairs > 0 ? Float(min(Double(Float.greatestFiniteMagnitude), sqrt(energyL / Double(pairs)))) : nil }
        var rightRMS: Float? { pairs > 0 ? Float(min(Double(Float.greatestFiniteMagnitude), sqrt(energyR / Double(pairs)))) : nil }
        var correlationMilli: Int? {
            guard pairs > 0, energyL / Double(pairs) > 1e-8, energyR / Double(pairs) > 1e-8 else { return nil }
            let value = cross / sqrt(energyL * energyR)
            guard value.isFinite else { return nil }
            return Int((max(-1, min(1, value)) * 1000).rounded())
        }
        var hotLMilli: Int? { pairs > 0 ? (hotL * 1000 / pairs) : nil }
        var hotRMilli: Int? { pairs > 0 ? (hotR * 1000 / pairs) : nil }
    }
    // A bit per actual validated tap channel count (1...8), and per layout (1 interleaved, 2 planar).
    var channelMask = 0, layoutMask = 0
    var beforeStereo = Stereo(), afterStereo = Stereo()

    var firstSec = 0.0, lastSec = 0.0, graphStartSec = 0.0, cadenceEndSec = 0.0
    var valid = 0, invalid = 0, unknown = 0, quiet = 0, attenuated = 0, reduced = 0, signal = 0, frames = 0
    var droppedBeforeOrWithin = 0
    var maxCadenceMs = -1.0, budgetAtMaxCadenceMs = -1.0, maxSourceMs = -1.0, maxDSPMs = -1.0
    var firstMediaMs: Double?, lastMediaMs: Double?
    var lastError: Int32 = 0
    var flags: UInt32 = 0
    var invalidMask: UInt8 = 0 // 1 source error, 2 unsupported layout/format, 4 empty, 8 invalid buffers
    var requestedFrames = 0
    var maxInputPeak: Float?, maxOutputPeak: Float?
    var activeProgramBlocks = 0, dipBlocks = 0
}

struct BlendPCMFlightReport: Sendable {
    // 0 unavailable, 1 entered source read, 2 source returned/processing, 3 callback completed,
    // 4 overlap/unstable. Age is measured from entry, not acoustic latency.
    let livePhase: Int
    let liveEntrySec: Double, liveGraphStartSec: Double
    let droppedTotal: Int // all missed or discarded observations since this recorder was created
    let buckets: [BlendPCMFlightBucket] // sparse; first may partially overlap the requested window
}

struct BlendPCMFlightTiming: Sendable {
    let entered: UInt64, sourceReady: UInt64
    let requested: Int
    let flags: UInt32
}

/// Own lock, independent of PCM admission. Only the reader can wait or allocate; the callback
/// either writes one fixed-size numeric bucket or records a missed observation. No audio stored.
final class BlendPCMFlight: @unchecked Sendable {
    static let capacity = 450
    private struct Cursor: Sendable {
        var index = -1, count = 0, reportedDrops = 0
        var band = -1, epoch: UInt64 = 0, lastEntry: UInt64 = 0
        var lastBlockMs = -1.0, lastSpeed = 1.0
    }
    private let cursor = OSAllocatedUnfairLock(initialState: Cursor())
    private let epoch = Atomic<UInt64>(0)
    private let dropped = Atomic<Int>(0)
    private let active = Atomic<Int>(0)
    private let entered = Atomic<UInt64>(0), returned = Atomic<UInt64>(0), finished = Atomic<UInt64>(0)
    private let overlapping = Atomic<UInt64>(0)
    private let storage = UnsafeMutablePointer<BlendPCMFlightBucket>.allocate(capacity: capacity)

    init() { storage.initialize(repeating: BlendPCMFlightBucket(), count: Self.capacity) }
    deinit { storage.deinitialize(count: Self.capacity); storage.deallocate() }
    func resetGraph(at tick: UInt64) { epoch.max(tick, ordering: .releasing) }

    // All three markers carry the same entry token. They must be visible even when GetSourceAudio
    // never returns or the reader owns the history lock. No publication ever waits for a slot.
    func enter(_ tick: UInt64) {
        let before = active.wrappingAdd(1, ordering: .acquiringAndReleasing).oldValue
        if before > 0 { overlapping.max(tick, ordering: .releasing) }
        entered.max(tick, ordering: .releasing)
    }
    func sourceReturned(_ tick: UInt64) { returned.max(tick, ordering: .releasing) }
    func finish(_ tick: UInt64) {
        finished.max(tick, ordering: .releasing)
        active.wrappingSubtract(1, ordering: .acquiringAndReleasing)
    }

    private func live(since: Double) -> (Int, Double, Double) {
        let graph = epoch.load(ordering: .acquiring), entry = entered.load(ordering: .acquiring)
        let count = active.load(ordering: .acquiring), compared = overlapping.load(ordering: .acquiring)
        let ready = returned.load(ordering: .acquiring), end = finished.load(ordering: .acquiring)
        let g = BlendClock.seconds(ticks: graph), e = BlendClock.seconds(ticks: entry)
        // An in-flight callback can be older than the history requested by the caller.
        // Keep its exact start so a long outstanding source read is not reported as no callback.
        guard entry > graph, count > 0 || e >= since else { return (0, -1, g) }
        guard epoch.load(ordering: .acquiring) == graph, entered.load(ordering: .acquiring) == entry,
              active.load(ordering: .acquiring) == count, count <= 1, compared < entry,
              ready <= entry, end <= entry else { return (4, -1, g) }
        if count == 0, end == entry { return (3, e, g) }
        if count == 1, end < entry { return (ready == entry ? 2 : 1, e, g) }
        return (4, -1, g)
    }

    func record(_ t: BlendPCMFlightTiming, ended: UInt64, frames: Int, sampleRate: Double, speed: Double,
                invalidMask: UInt8 = 0, error: Int32 = 0, mediaMs: Double? = nil,
                input: Float? = nil, output: Float? = nil, program: Bool = false, dipped: Bool = false,
                tapChannels: Int = 0, tapLayout: Int = 0, beforeStereo: BlendPCMFlightBucket.Stereo? = nil,
                afterStereo: BlendPCMFlightBucket.Stereo? = nil) {
        let captured = cursor.withLockIfAvailable { c -> Bool in
            let graph = epoch.load(ordering: .acquiring)
            guard t.entered > graph, t.entered > c.lastEntry, t.sourceReady >= t.entered, ended >= t.sourceReady else { return false }
            let at = BlendClock.seconds(ticks: t.entered), band = Int(at * 10)
            let misses = dropped.load(ordering: .relaxed), newlyMissed = misses &- c.reportedDrops
            if c.index < 0 || band != c.band || graph != c.epoch {
                c.index = (c.index + 1) % Self.capacity
                c.count = min(Self.capacity, c.count + 1)
                storage[c.index] = BlendPCMFlightBucket()
                storage[c.index].firstSec = at
                storage[c.index].graphStartSec = BlendClock.seconds(ticks: graph)
                c.band = band
            }
            let b = storage.advanced(by: c.index)
            b.pointee.lastSec = at
            b.pointee.droppedBeforeOrWithin &+= newlyMissed
            // A missed callback, new graph or invalid previous block cannot establish a trusted pair.
            if c.lastEntry != 0, graph == c.epoch, newlyMissed == 0, c.lastBlockMs >= 0 {
                let span = BlendClock.seconds(ticks: t.entered - c.lastEntry) * 1000
                if span > b.pointee.maxCadenceMs {
                    b.pointee.maxCadenceMs = span
                    b.pointee.cadenceEndSec = at
                    b.pointee.budgetAtMaxCadenceMs = c.lastBlockMs * max(1, 1 / max(0.25, min(c.lastSpeed, speed)))
                }
            }
            b.pointee.maxSourceMs = max(b.pointee.maxSourceMs, BlendClock.seconds(ticks: t.sourceReady - t.entered) * 1000)
            b.pointee.maxDSPMs = max(b.pointee.maxDSPMs, BlendClock.seconds(ticks: ended - t.sourceReady) * 1000)
            b.pointee.requestedFrames &+= max(0, t.requested)
            b.pointee.flags |= t.flags
            if invalidMask != 0 {
                b.pointee.invalid &+= 1
                b.pointee.invalidMask |= invalidMask
                if error != 0 { b.pointee.lastError = error }
            } else {
                b.pointee.valid &+= 1
                if (1...8).contains(tapChannels) {
                    b.pointee.channelMask |= 1 << (tapChannels - 1)
                    b.pointee.layoutMask |= tapLayout
                }
                if let beforeStereo { b.pointee.beforeStereo.merge(beforeStereo) }
                if let afterStereo { b.pointee.afterStereo.merge(afterStereo) }

                b.pointee.frames &+= max(0, frames)
                if let mediaMs, mediaMs.isFinite {
                    if b.pointee.firstMediaMs == nil { b.pointee.firstMediaMs = mediaMs }
                    b.pointee.lastMediaMs = mediaMs
                }
                if let input, input >= 0, input.isFinite { b.pointee.maxInputPeak = max(b.pointee.maxInputPeak ?? 0, input) }
                if let output, output >= 0, output.isFinite { b.pointee.maxOutputPeak = max(b.pointee.maxOutputPeak ?? 0, output) }
                if program { b.pointee.activeProgramBlocks &+= 1 }
                if dipped { b.pointee.dipBlocks &+= 1 }
                if let input, let output, input >= 0, output >= 0, input.isFinite, output.isFinite {
                    // -54 and -80 dBFS; 35 dB ratio. Paired values from the very same block.
                    if input >= 0.0019952623, output <= 0.0001, input >= output * 56.23413 { b.pointee.attenuated &+= 1 }
                    else if input < 0.0019952623, output < 0.0019952623 { b.pointee.quiet &+= 1 }
                    else if output >= 0.0019952623 { b.pointee.signal &+= 1 }
                    else { b.pointee.reduced &+= 1 } // low output, but not the severe attenuation signature
                } else { b.pointee.unknown &+= 1 } // bypass/nonfinite are not silence
            }
            c.epoch = graph; c.lastEntry = t.entered; c.reportedDrops = misses
            c.lastBlockMs = invalidMask == 0 && sampleRate > 0 && frames > 0 ? 1000 * Double(frames) / sampleRate : -1
            c.lastSpeed = speed
            return true
        }
        if captured != true { dropped.wrappingAdd(1, ordering: .relaxed) }
    }

    /// Main actor only. Reading cannot block the audio thread or interact with the admission lock.
    @MainActor func snapshot(since: Double) -> BlendPCMFlightReport {
        let cutoff = max(since, BlendClock.now() - 45)
        var buckets: [BlendPCMFlightBucket] = []
        buckets.reserveCapacity(Self.capacity)
        cursor.withLockUnchecked { c in
            for i in 0..<c.count {
                let b = storage[(c.index + Self.capacity + 1 - c.count + i) % Self.capacity]
                if b.lastSec >= cutoff { buckets.append(b) }
            }
        }
        let current = live(since: since)
        return BlendPCMFlightReport(livePhase: current.0, liveEntrySec: current.1, liveGraphStartSec: current.2,
                                    droppedTotal: dropped.load(ordering: .relaxed), buckets: buckets)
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
        var returnEdge: (delta: Double, at: UInt64)?
        var version = 0
    }

    private struct Filters {
        var low = FloatBiquad(.identity), mid = FloatBiquad(.identity), high = FloatBiquad(.identity)
        var hp = FloatBiquad(.identity), lp = FloatBiquad(.identity)
        var lowOn = false, midOn = false, highOn = false, hpOn = false, lpOn = false
    }

    /// Кусок блока в 64 кадра: значения на его конце и откуда идём.
    private struct Sub {
        var frameScale: Float = 1
        var gain0: Float = 1, gain1: Float = 1
        var filters = Filters()
        var send: Float = 0, feedback: Float = 0
        var echo = false
        var wet0: Float = 1, wet1: Float = 1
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

    // После смены выхода сохраняем формат каждого prepare, в том числе неподдержанный.
    // На звуковом потоке нет ожидания, строк, журналирования или выделения памяти.
    struct RouteFormat: Sendable {
        var rate: Double = 0
        var channels = 0, maxFrames = 0, id = 0, flags = 0, bits = 0, stride = 0
        var badMask = 0, badCode = 0
    }
    private let formatBox = OSAllocatedUnfairLock(initialState: RouteFormat())
    var routeFormat: RouteFormat { formatBox.withLock { $0 } }

    func noteFormat(rate: Double, channels: Int, maxFrames: Int, id: Int, flags: Int, bits: Int, stride: Int) {
        _ = formatBox.withLockIfAvailable {
            $0 = RouteFormat(rate: rate, channels: channels, maxFrames: maxFrames,
                             id: id, flags: flags, bits: bits, stride: stride)
        }
    }

    let flight = BlendPCMFlight()
    @MainActor func pcmFlight(since: Double) -> BlendPCMFlightReport { flight.snapshot(since: since) }

    // Only the tap callback reads audio-thread-owned speed/dip/automation values.
    func recordFlight(_ timing: BlendPCMFlightTiming, ended: UInt64, frames: Int, rate: Double,
                      mask: UInt8 = 0, error: Int32 = 0, mediaMs: Double? = nil,
                      input: Float? = nil, output: Float? = nil, tapChannels: Int = 0, tapLayout: Int = 0,
                      beforeStereo: BlendPCMFlightBucket.Stereo? = nil,
                      afterStereo: BlendPCMFlightBucket.Stereo? = nil) {
        if mask != 0 {
            _ = formatBox.withLockIfAvailable {
                $0.badMask |= Int(mask)
                if error != 0 { $0.badCode = Int(error) }
            }
        }
        flight.record(timing, ended: ended, frames: frames, sampleRate: rate, speed: speedSeen,
                      invalidMask: mask, error: error, mediaMs: mediaMs, input: input, output: output,
                      program: !automation.isIdle, dipped: dipGain < 0.999,
                      tapChannels: tapChannels, tapLayout: tapLayout,
                      beforeStereo: beforeStereo, afterStereo: afterStereo)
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
    /// Частота фильтров деки может отличаться от аппаратного выхода.
    private let preparedRate = Atomic<Double>(0)
    var equalizerRate: Double? {
        let rate = preparedRate.load(ordering: .acquiring)
        return rate > 0 && rate.isFinite ? rate : nil
    }
    private var sampleRate = 44100.0
    private var channels = 0
    private var automation = BlendDeckAutomation()
    private var shift = 1.0
    /// Провал перед перемоткой: множитель громкости поверх кривых (не рампа — рампы после конца «держатся»).
    private var dipTarget: Float = 1
    private var dipGain: Float = 1
    private var graphBegan: UInt64 = 0
    private var edge: Double = 0

    // После единственной команды varispeed смягчаем границу на первом свежем блоке.
    // Привязка обоих концов исключает сдвиг времени и накопление задержки.
    func returnEdge(_ delta: Double) {
        inbox.withLock {
            $0.returnEdge = abs(delta) <= 0.12 && delta != 0 ? (delta, mach_absolute_time()) : nil
            $0.version &+= 1
        }
    }

    func takeReturnEdge() -> Double {
        defer { edge = 0 }
        return edge
    }

    static func smooth(_ data: UnsafeMutablePointer<Float>, stride: Int, frames: Int, delta: Double) {
        guard frames >= 128, stride > 0, abs(delta) <= 0.12, delta != 0 else { return }
        let last = frames - 1
        // x + d x(1−x)^6. Начальная производная 1+d, конечная 1.
        // Для четырёхточечной интерполяции нужен один исходный сосед за уже
        // обработанной границей. Держим его в регистре, без копии буфера в аудиопотоке.
        var previous = data[delta > 0 ? 0 : last * stride]
        for k in 1..<last {
            let i = delta > 0 ? k : last - k
            let u = 1 - Double(i) / Double(last)
            let cube = u * u * u
            let x = Double(i) * (1 + delta * cube * cube)
            let j = min(last - 1, Int(x))
            let t = Float(x - Double(j))
            let original = data[i * stride]
            let b = data[j * stride], c = data[(j + 1) * stride]
            let linear = b * (1 - t) + c * t
            if j > 0, j + 1 < last, t > 0 {
                let a = delta > 0 && j == i ? previous : data[(j - 1) * stride]
                let d = delta < 0 && j + 1 == i ? previous : data[(j + 2) * stride]
                let left = (2 - t) * (2 * b - c - a)
                let right = (1 + t) * (2 * c - b - d)
                let cubic = linear + (t * (1 - t) / 6) * (left + right)
                // Не добавлять перегруз на фронте. Уровень уже горячего входа остаётся за лимитером.
                let peak = max(1, abs(b), abs(c))
                data[i * stride] = min(peak, max(-peak, cubic))
            } else {
                data[i * stride] = linear
            }
            previous = original
        }
    }
    private var pitchMix: Float = 0
    private var lastValues = BlendDeckAutomation.rest
    private var lastFilters = Filters()
    private var echoHp = FloatBiquad(.identity)
    private var echoSeconds = 0.0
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
            $0.returnEdge = nil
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
            let boundary = mach_absolute_time()
            flight.resetGraph(at: boundary)
            $0.observation = BlendPCMObservation(began: boundary)
        }
        graphBegan = mach_absolute_time()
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
        // Выход мог сменить частоту при той же активной программе.
        updateDelay()
        clear()
        lastFilters = Self.filters(lastValues, sampleRate: sampleRate)
        ready = channels > 0
        preparedRate.store(ready ? sampleRate : 0, ordering: .releasing)
    }

    func unprepare() {
        preparedRate.store(0, ordering: .releasing)
        monitor.withLock {
            $0.unprepares &+= 1
            let boundary = mach_absolute_time()
            flight.resetGraph(at: boundary)
            $0.observation = BlendPCMObservation(began: boundary)
        }
        lastBlockTicks = 0
        edge = 0
        ready = false
    }

    /// Начало блока: значения кусков. false — переход не идёт, `process` звать не надо.
    /// startMs — время файла первого кадра (nil — неизвестно), durationMs — сколько файла в блоке.
    func begin(startMs: Double?, durationMs: Double, frames: Int) -> Bool {
        guard ready, frames > 0, let subs else { return false }
        edge = 0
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
            let wet0 = Float(automation.echoReturn)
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
                frameScale: 1 / Float(count),
                gain0: (gain ?? Float(values.gain)) * dip0, gain1: Float(values.gain) * dipGain, filters: lastFilters,
                send: Float(values.echoSend), feedback: Float(min(BlendMix.echoFeedback, max(0, values.feedback))),
                echo: delaySamples > 0 && (echoOn || tailFrames > 0),
                wet0: wet0, wet1: Float(automation.echoReturn),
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
        // Последний кусок блока может содержать меньше 64 кадров.
        let t = Float(frame % Self.subFrames) * s.frameScale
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
            y += d * (s.wet0 + (s.wet1 - s.wet0) * t)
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
            box.returnEdge = nil
            return out
        }
        guard let got = taken, let box = got, box.version != seen else { return }
        seen = box.version
        if box.restart {
            automation.start(box.program)
            fresh = true
            echoSeconds = box.echoDelaySec.isFinite ? max(0, min(box.echoDelaySec, BlendChain.echoMaxSec)) : 0
            updateDelay()
            clear()
        }
        for ramp in box.ramps { automation.enqueue(ramp) }
        shift = box.shift
        dipTarget = box.dip
        if let request = box.returnEdge, !box.restart, shift == 1, dipTarget == 1 {
            let now = mach_absolute_time()
            if request.at >= graphBegan, now >= request.at, BlendClock.seconds(ticks: now - request.at) <= 0.1 { edge = request.delta }
        }
    }

    private func updateDelay() {
        delaySamples = min(delayLength - 1, Int((echoSeconds * sampleRate).rounded()))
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
