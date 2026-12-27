import Foundation

/// Постоянный ориентир очереди. Как на ПК в fixed-tempo-wave.ts, сравниваем естественные
/// темпы записей, а не скорость дека во время сведения или личную скорость пользователя.
struct FixedTempoSelection: Sendable, Equatable {
    let seedRef: String
    let bpm: Double?
    private let profile: [Double]

    init?(seed: BlendAnalysis, expectedRef: String) {
        guard !expectedRef.isEmpty, seed.ref == expectedRef, let profile = Self.rhythm(seed) else { return nil }
        seedRef = expectedRef
        bpm = Self.naturalBPM(seed)
        self.profile = profile
    }

    private static func naturalBPM(_ a: BlendAnalysis) -> Double? {
        a.gridStable && (0.6...1).contains(a.bpmConf) && (60...200).contains(a.bpm) ? a.bpm : nil
    }

    private static func rhythm(_ a: BlendAnalysis) -> [Double]? {
        let b = a.bars
        let channels = [b.low, b.onsets, b.mid, b.energy]
        guard !b.low.isEmpty, channels.allSatisfy({ $0.count == b.low.count }) else { return nil }
        let indices = b.low.indices.filter { i in channels.allSatisfy { (0...1).contains($0[i]) } }
        guard !indices.isEmpty else { return nil }
        let strong = indices.sorted { i, j in
            b.low[i] + b.onsets[i] > b.low[j] + b.onsets[j]
        }.prefix((indices.count + 1) / 2)
        return channels.map { channel in
            strong.reduce(0.0) { $0 + channel[$1] } / Double(strong.count)
        }
    }

    /// Каждую следующую запись сверяем и с началом очереди, и с последней принятой.
    /// Без достоверной сетки сужаем допуск по звучанию. 75 и 150 не объединяем арифметически.
    func score(_ candidate: FixedTempoSelection, after tail: FixedTempoSelection?, index: Int) -> Double? {
        guard candidate.seedRef != seedRef else { return nil }
        let current = tail ?? self
        func distance(_ source: FixedTempoSelection) -> Double {
            zip(source.profile, candidate.profile).reduce(0.0) { $0 + abs($1.0 - $1.1) } / 4
        }
        func delta(from value: Double?) -> Double {
            guard let value, let next = candidate.bpm else { return 0.1 }
            return abs(log(next / value))
        }
        let character = distance(self)
        guard character <= (bpm != nil && candidate.bpm != nil ? 0.24 : 0.12) else { return nil }
        let drift = delta(from: bpm), jump = delta(from: current.bpm ?? bpm)
        guard drift <= 0.25, jump <= 0.22 else { return nil }
        return character + 0.25 * distance(current) + 0.3 * drift + 0.4 * jump + 0.002 * Double(index)
    }
}
