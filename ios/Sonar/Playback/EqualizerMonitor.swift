import Foundation

/// Запас рассчитывается на главном потоке, а не внутри каждого PCM-блока.
/// Для неизвестной частоты до подтверждения маршрута используем консервативную
/// границу каскада. Нормализация потока и выравниватель исключают повторное ослабление.
struct EqualizerPreamp: Sendable {
    static let key = "audio.eq_headroom"
    private var values: [Double: Float] = [:]
    private var fallback: Float = 1

    init() {}

    init(_ gains: [Double], enabled: Bool, normalized: Bool, rate: Double) {
        guard enabled, !normalized, !Equalizer.isFlat(gains) else { return }
        for hz in Set([32_000, 44_100, 48_000, 96_000, EqualizerCurve.validRate(rate)]) {
            let db = EqualizerCurve.plot(gains, rate: hz).headroom
            values[hz] = Float(pow(10, -db / 20))
        }
        let maximum = gains.reduce(0) { $0 + max(0, Equalizer.clamp($1)) }
        fallback = Float(pow(10, -maximum / 20))
    }

    func gain(at rate: Double) -> Float { values[rate] ?? fallback }
}

/// Сравнение живёт только в открытом редакторе. Между потоками передаём
/// два коэффициента и выбор стороны, без сохранения звука.
final class EqualizerAudition: @unchecked Sendable {
    enum Side { case dry, wet }
    struct Levels: Equatable {
        let dry: Float
        let wet: Float

        init?(source: Double, filtered: Double, preamp: Float) {
            guard source.isFinite, filtered.isFinite, min(source, filtered) >= 1e-6,
                  preamp.isFinite, (0...1).contains(preamp) else { return nil }
            let ratio = (filtered / source).squareRoot()
            dry = Float(min(1, ratio * Double(preamp)))
            wet = Float(min(Double(preamp), 1 / ratio))
        }
    }

    private let lock = NSLock()
    private var measured: Levels?
    private var selected = Side.wet

    var levels: Levels? { lock.withLock { measured } }
    func select(_ side: Side) { lock.withLock { selected = side } }

    fileprivate func sample(_ levels: Levels?) -> (Levels, Side)? {
        guard lock.try() else { return nil }
        defer { lock.unlock() }
        if measured == nil { measured = levels }
        guard let measured else { return nil }
        return (measured, selected)
    }
}

/// Оценка мощности до и после EQ теми же весами, что на ПК. Метод
/// сравнивает две версии одного отрывка, абсолютную оценку LUFS не выдаёт.
struct EqualizerMonitor {
    private struct Weight {
        var bass = BiquadState()
        var shelf = BiquadState()

        @inline(__always)
        mutating func energy(_ sample: Float, _ hp: FloatBiquad, _ high: FloatBiquad) -> Double {
            let x = Double(shelf.process(bass.process(sample, hp), high))
            return x * x
        }
    }
    private struct Channel {
        var source = Weight()
        var filtered = Weight()
        var dry: Float = 0
        var wet: Float = 1
    }

    private var channels = [Channel]()
    private var hp = FloatBiquad(.identity)
    private var high = FloatBiquad(.identity)
    private var step: Float = 1
    private var required = 0
    private var dryPower = 0.0, wetPower = 0.0, frames = 0
    private var dry: Float = 0, wet: Float = 1
    private var preamp: Float = 1
    private var audition: EqualizerAudition?
    private var measuring = false
    private var initial = true
    private(set) var active = false

    mutating func prepare(rate: Double, count: Int) {
        self = Self()
        channels = Array(repeating: Channel(), count: count)
        step = Float(1 - exp(-1 / (0.012 * rate)))
        required = Int(0.64 * rate)
        let w = 2 * Double.pi * 38 / rate
        let a = sin(w) / (2 * pow(10, -6.0 / 20))
        let k = (1 + cos(w)) / (2 * (1 + a))
        hp = FloatBiquad(Biquad(b0: k, b1: -2 * k, b2: k, a1: -2 * cos(w) / (1 + a), a2: (1 - a) / (1 + a)))
        high = FloatBiquad(.highShelf(frequency: 1682, gainDb: 4, sampleRate: rate))
    }

    mutating func update(_ next: EqualizerAudition?, gain: Float) {
        if initial {
            for i in channels.indices { channels[i].wet = gain }
            initial = false
        }
        guard audition !== next || preamp != gain else { return }
        audition = next
        preamp = gain
        dry = 0
        wet = gain
        dryPower = 0
        wetPower = 0
        frames = 0
        measuring = next != nil
        active = true
        if measuring {
            for i in channels.indices {
                channels[i].source = Weight()
                channels[i].filtered = Weight()
            }
        }
    }

    mutating func begin() {
        guard let audition else { return }
        let levels: EqualizerAudition.Levels?
        if measuring, frames >= required {
            let number = Double(frames)
            levels = .init(source: dryPower / number, filtered: wetPower / number, preamp: preamp)
            if levels == nil { dryPower = 0; wetPower = 0; frames = 0 }
        } else { levels = nil }
        guard let (value, side) = audition.sample(levels) else { return }
        measuring = false
        dry = side == .dry ? value.dry : 0
        wet = side == .wet ? value.wet : 0
    }

    @inline(__always)
    mutating func process(_ source: Float, _ filtered: Float, channel i: Int) -> Float {
        if measuring && i < 2 {
            dryPower += channels[i].source.energy(source, hp, high)
            wetPower += channels[i].filtered.energy(filtered, hp, high)
            if i == 0 { frames += 1 }
        }
        channels[i].dry += (dry - channels[i].dry) * step
        channels[i].wet += (wet - channels[i].wet) * step
        return source * channels[i].dry + filtered * channels[i].wet
    }

    mutating func end() {
        guard active, audition == nil, preamp == 1, let first = channels.first,
              abs(first.wet - 1) < 0.0001, first.dry < 0.0001 else { return }
        for i in channels.indices { channels[i].dry = 0; channels[i].wet = 1 }
        active = false
    }
}
