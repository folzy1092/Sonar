import Foundation

// Результат анализа трека для сведения (docs/BLEND.md §4.3–4.4) — зеркало `BlendAnalysis` из
// `windows/src/player/blend/analysis.ts`: те же поля и те же ключи JSON, чтобы позже их можно было
// синхронизировать. Считает `BlendAnalyzer`, хранит `BlendAnalysisStore`.

/// Поменяли алгоритм — поднять: старые результаты пересчитаются при следующем проигрывании.
/// Совпадает с `ANALYSIS_VERSION` на ПК: алгоритм тот же.
let blendAnalysisVersion = 3

enum PhraseKind: String, Codable, Sendable, CaseIterable {
    case intro, body, build, drop, outro
}

struct BlendPhrase: Codable, Hashable, Sendable {
    var bar: Int
    var kind: PhraseKind
}

struct BlendSection: Codable, Hashable, Sendable {
    enum Role: String, Codable, Sendable {
        case intro, verse, build, chorus, outro, unknown
        case pause = "break"
    }
    var bar: Int
    var role: Role
    var confidence: Double
}

/// Энергия по тактам (0…1) и шестнадцатые с низкой атакой.
struct BlendBars: Codable, Hashable, Sendable {
    var energy: [Double]
    var low: [Double]
    var mid: [Double]
    var onsets: [Double]
    /// По маске на такт. Бит 0 — «раз». В анализах первой версии масок нет.
    var kicks: [Int]? = nil
    /// Надёжность локальной сетки 0…100, −1 при недостатке наблюдений.
    var pulse: [Int]? = nil
    /// Биты 0…3 — акценты на долях.
    var accents: [Int]? = nil
    /// Окно около этого такта. −1 — тональность не определяется.
    var localKey: [Int]? = nil
    var localKeyConf: [Int]? = nil
    var highAttack: [Double]? = nil
}

struct BlendAnalysis: Codable, Hashable, Sendable {
    var version: Int
    var ref: String
    var durationMs: Double
    /// Без тишины по краям.
    var startMs: Double
    var endMs: Double
    var bpm: Double
    var bpmConf: Double
    /// Длина доли, 60000 / bpm.
    var beatMs: Double
    /// Первая доля сетки.
    var firstBeatMs: Double
    /// Какая доля сетки — «раз», 0…3.
    var downbeat: Int
    var gridStable: Bool
    /// 0…11 мажор, 12…23 минор, nil — не знаем.
    var key: Int?
    var keyConf: Double
    /// ~LUFS.
    var loudness: Double
    var localLufs: [Double]? = nil
    var bars: BlendBars
    var phrases: [BlendPhrase]
    var sections: [BlendSection]? = nil

    /// Из файла и из очереди принимаем только целую карту именно этого трека.
    func usable(for expected: String) -> Bool {
        let count = bars.low.count
        guard !ref.isEmpty, ref == expected, durationMs.isFinite, startMs >= 0, startMs < endMs,
              endMs <= durationMs, (60...200).contains(bpm), (300...1000).contains(beatMs),
              firstBeatMs.isFinite, (0...3).contains(downbeat), (0...1).contains(bpmConf),
              (0...1).contains(keyConf), loudness.isFinite, key.map({ (0...23).contains($0) }) ?? true,
              [bars.energy, bars.low, bars.mid, bars.onsets].allSatisfy({ values in
                  values.count == count && values.allSatisfy { (0...1).contains($0) }
              }), count == 0 ? phrases.isEmpty : phrases.first?.bar == 0,
              phrases.indices.allSatisfy({ i in
                  bars.low.indices.contains(phrases[i].bar) && (i == 0 || phrases[i].bar > phrases[i - 1].bar)
              }) else { return false }
        if version == 1 {
            return bars.kicks == nil && bars.pulse == nil && bars.accents == nil &&
                bars.localKey == nil && bars.localKeyConf == nil && sections == nil
        }
        if version == blendAnalysisVersion {
            guard let localLufs, !localLufs.isEmpty, abs(Double(localLufs.count) - ceil(durationMs / 1000)) <= 1,
                  localLufs.allSatisfy({ (-70...60).contains($0) }),
                  let high = bars.highAttack, high.count == count, high.allSatisfy({ (0...1).contains($0) }) else { return false }
        }
        guard version == 2 || version == blendAnalysisVersion, let kicks = bars.kicks, kicks.count == count else { return false }
        if let sections {
            guard sections.count == phrases.count, sections.indices.allSatisfy({ i in
                sections[i].bar == phrases[i].bar && (0...1).contains(sections[i].confidence)
            }) else { return false }
        }
        if bars.pulse != nil || bars.accents != nil {
            guard let pulse = bars.pulse, let accents = bars.accents,
                  pulse.count == count, pulse.allSatisfy({ (-1...100).contains($0) }),
                  accents.count == count, accents.allSatisfy({ (0...15).contains($0) }) else { return false }
        }
        if bars.localKey != nil || bars.localKeyConf != nil {
            guard let keys = bars.localKey, let confidence = bars.localKeyConf,
                  keys.count == count, keys.allSatisfy({ (-1...23).contains($0) }),
                  confidence.count == count, confidence.allSatisfy({ (0...100).contains($0) }) else { return false }
        }
        return kicks.allSatisfy { UInt16(exactly: $0) != nil }
    }
}

let beatsPerBar = 4
