import Foundation

/// Свои пресеты эквалайзера («Мои» на ПК, `audio.eq_presets`): на ПК — массив `[{name, gains}]`, на
/// iPhone настройки бывают только простыми значениями, поэтому тот же JSON лежит строкой. Новые сверху,
/// одинаковое название заменяет старый.
enum EqualizerUserPresets {
    static let key = "audio.eq_presets"
    static let maxName = 24

    private struct Item: Codable {
        var name: String
        var gains: [Double]
    }

    static func parse(_ raw: String) -> [Equalizer.Preset] {
        guard let data = raw.data(using: .utf8), let items = try? JSONDecoder().decode([Item].self, from: data) else { return [] }
        var seen = Set<String>()
        return items.compactMap { item in
            let name = item.name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty, item.gains.count == Equalizer.frequencies.count, !seen.contains(name) else { return nil }
            seen.insert(name)
            return Equalizer.Preset(name: name, gains: item.gains.map(Equalizer.clamp))
        }
    }

    static func encode(_ presets: [Equalizer.Preset]) -> String {
        guard !presets.isEmpty else { return "" }
        let items = presets.map { Item(name: $0.name, gains: $0.gains) }
        guard let data = try? JSONEncoder().encode(items) else { return "" }
        return String(decoding: data, as: UTF8.self)
    }

    /// Сохранить текущую кривую под названием; пустое название — без изменений.
    static func adding(_ name: String, gains: [Double], to list: [Equalizer.Preset]) -> [Equalizer.Preset] {
        let clean = String(name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(maxName))
        guard !clean.isEmpty else { return list }
        return [Equalizer.Preset(name: clean, gains: gains.map(Equalizer.clamp))] + list.filter { $0.name != clean }
    }

    static func removing(_ name: String, from list: [Equalizer.Preset]) -> [Equalizer.Preset] {
        list.filter { $0.name != name }
    }

    /// Какой пресет сейчас: сначала свои, потом встроенные (как `activePreset` на ПК).
    static func matching(_ gains: [Double], user: [Equalizer.Preset]) -> Equalizer.Preset? {
        let same: (Equalizer.Preset) -> Bool = { preset in
            preset.gains.count == gains.count && zip(preset.gains, gains).allSatisfy { abs($0 - $1) < 0.05 }
        }
        return user.first(where: same) ?? Equalizer.preset(matching: gains)
    }
}

/// Кривая эквалайзера для рисунка: настоящая АЧХ тех же фильтров, что звучат (`Equalizer.filters`),
/// в дБ на логарифмической шкале 20 Гц … 20 кГц.
enum EqualizerCurve {
    static let sampleRate = 48_000.0
    static let minFrequency = 20.0
    static let maxFrequency = 20_000.0

    /// Усиление одного биквада на частоте, дБ.
    static func response(_ filter: Biquad, frequency: Double, sampleRate: Double = sampleRate) -> Double {
        let w = 2 * Double.pi * frequency / sampleRate
        let c1 = cos(w), s1 = sin(w), c2 = cos(2 * w), s2 = sin(2 * w)
        let numRe = filter.b0 + filter.b1 * c1 + filter.b2 * c2
        let numIm = -(filter.b1 * s1 + filter.b2 * s2)
        let denRe = 1 + filter.a1 * c1 + filter.a2 * c2
        let denIm = -(filter.a1 * s1 + filter.a2 * s2)
        let num = numRe * numRe + numIm * numIm
        let den = max(Double.leastNormalMagnitude, denRe * denRe + denIm * denIm)
        return 10 * log10(max(Double.leastNormalMagnitude, num) / den)
    }

    static func validRate(_ rate: Double) -> Double {
        rate.isFinite && (8_000...768_000).contains(rate) ? rate : sampleRate
    }

    static func frequency(at part: Double, rate: Double = sampleRate) -> Double {
        let top = min(maxFrequency, validRate(rate) / 2 - 1)
        return minFrequency * pow(top / minFrequency, min(1, max(0, part)))
    }

    static func position(of frequency: Double, rate: Double = sampleRate) -> Double {
        let top = min(maxFrequency, validRate(rate) / 2 - 1)
        return log(frequency / minFrequency) / log(top / minFrequency)
    }

    struct Plot {
        let rate: Double
        let points: [(x: Double, hz: Double, db: Double)]
        let bands: [Double?]
        let peak: Double
        let scale: Double
        var headroom: Double { max(0, peak) }
    }

    /// Передаточные функции каскада перемножаются, в дБ их складываем.
    /// Коэффициенты округляются до Float точно так же, как внутри TapContext.
    static func plot(_ gains: [Double], rate: Double, count: Int = 256) -> Plot {
        let rate = validRate(rate)
        let filters = Equalizer.filters(gains.map(Equalizer.clamp), sampleRate: rate).filter { !$0.isIdentity }.map { source in
            let f = FloatBiquad(source)
            return Biquad(b0: Double(f.b0), b1: Double(f.b1), b2: Double(f.b2), a1: Double(f.a1), a2: Double(f.a2))
        }
        func total(_ frequency: Double) -> Double {
            filters.reduce(0) { $0 + response($1, frequency: frequency, sampleRate: rate) }
        }
        let n = min(4096, max(2, count))
        let samples = (0..<n).map { i -> (x: Double, hz: Double, db: Double) in
            let x = Double(i) / Double(n - 1)
            let hz = Double(Float(frequency(at: x, rate: rate)))
            return (x, hz, total(hz))
        }
        let bands = Equalizer.frequencies.map { f -> Double? in
            Equalizer.supports(f, sampleRate: rate) ? total(f) : nil
        }
        let peak = samples.map(\.db).max() ?? 0
        let magnitude = max(samples.map { abs($0.db) }.max() ?? 0, bands.compactMap { $0 }.map(abs).max() ?? 0)
        return Plot(rate: rate, points: samples, bands: bands, peak: peak,
                    scale: max(Equalizer.maxDb, ceil(magnitude / 6) * 6))
    }

    static func points(_ gains: [Double], count: Int = 96) -> [(x: Double, db: Double)] {
        plot(gains, rate: sampleRate, count: count).points.map { ($0.x, $0.db) }
    }
}
