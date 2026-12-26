import Foundation

// Зеркало windows/src/player/blend/pulse.ts. Положение атаки определяет спектральный поток,
// силу — энергия следующего окна. Хай-хэт сам по себе не подтверждает удвоение темпа.
enum BlendPulse {
    static func localPulse(_ f: BlendFrames, starts: [Double], barMs: Double, kicks: [Int])
        -> (pulse: [Int], accents: [Int]) {
        let beat = barMs / 4
        let radius = min(145, beat * 0.36)
        func flux(_ i: Int) -> Double { Double(f.fluxLow[i]) + 0.25 * Double(f.fluxMid[i]) }
        var floorFlux = 0.0
        for i in 0..<f.count { floorFlux = max(floorFlux, flux(i) * 0.075) }
        var pulse = [Int]()
        var accents = [Int]()
        for (bar, start) in starts.enumerated() {
            var total = 0.0
            var hits = 0
            var strong = [Double](repeating: 0, count: beatsPerBar)
            for k in 0..<beatsPerBar {
                let t = start + Double(k) * beat
                let from = max(1, Int(ceil(BlendFeatures.frameAt(t - radius))))
                let end = min(f.count - 2, Int(floor(BlendFeatures.frameAt(t + radius))))
                guard from <= end else { continue }
                var peak = floorFlux
                var index: Int?
                for i in from...end {
                    let v = flux(i)
                    if v > peak && v > flux(i - 1) && v >= flux(i + 1) {
                        peak = v
                        index = i
                    }
                }
                guard let index else { continue }
                let error = abs(BlendFeatures.frameTimeMs(index) - t)
                hits += 1
                total += min(1, max(0, (90 - error) / 65))
                if error <= 45 {
                    for j in index...min(index + 2, f.count - 1) {
                        strong[k] = max(strong[k], Double(f.low[j]) + 0.2 * Double(f.mid[j]))
                    }
                }
            }
            // Три четверти с низкой атакой вне доли отличают заметный уход сетки от паузы.
            let mask = kicks.indices.contains(bar) ? kicks[bar] : 0
            var outside = 0
            for k in 0..<beatsPerBar where (mask >> (4 * k)) & 0xE != 0 { outside += 1 }
            if hits >= 2 { pulse.append(BlendMath.jsRoundInt(100 * total / Double(hits))) }
            else { pulse.append(outside >= 3 ? 0 : -1) }
            let threshold = 0.45 * (strong.max() ?? 0)
            var accent = 0
            for k in strong.indices where strong[k] > threshold { accent |= 1 << k }
            accents.append(accent)
        }
        return (pulse, accents)
    }

    private static func steady(_ bars: BlendBars, from: Int, count: Int) -> Bool {
        guard let pulse = bars.pulse else { return true }
        var weak = 0
        for i in stride(from: from, to: min(from + count, pulse.count), by: 1) {
            let value = pulse[i]
            if value < 0 { continue }
            if value < 35 { return false }
            if value < 60 {
                weak += 1
                if weak >= 2 { return false }
            }
        }
        return true
    }

    /// Сравниваем один отрезок записи в двух сетках. В быстром такте акценты 1 и 3
    /// должны совпасть с обеими долями пары медленного такта.
    private static func octave(_ slow: BlendBars, _ s: Int, _ fast: BlendBars, _ f: Int, count: Int) -> Bool {
        guard let left = slow.accents, let right = fast.accents else { return false }
        var support = 0
        for i in 0..<count {
            let index = s + i / 2
            guard left.indices.contains(index), right.indices.contains(f + i) else { continue }
            let pair = (left[index] >> (2 * (i % 2))) & 3
            let mask = right[f + i]
            if pair == 0 || mask == 0 { continue }
            if mask == 10 { return false }
            if mask == 5 && pair == 3 { support += 1 }
        }
        return support >= 2
    }

    static func localSync(_ a: BlendBars, _ b: BlendBars, out: Int, entry: Int, bars: Int, ratio: Double) -> Bool {
        guard out >= 0, entry >= 0, bars > 0, ratio == 1 || ratio == 2 || ratio == 0.5,
              steady(a, from: out, count: bars),
              steady(b, from: entry, count: Int(ceil(Double(bars) * ratio))) else { return false }
        if ratio == 1 || (a.pulse == nil && b.pulse == nil) { return true }
        if ratio == 2 { return octave(a, out, b, entry, count: bars * 2) }
        return octave(b, entry, a, out, count: bars)
    }
}
