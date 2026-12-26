import Foundation

// Зеркало windows/src/player/blend/groove.ts. Время атак хранится в шестнадцатых от начала
// первого полного такта. При подборе перехода позиции B переводятся в такты A.
enum BlendGroove {
    static func kickMasks(_ f: BlendFrames, starts: [Double], barMs: Double) -> [Int] {
        var masks = [Int](repeating: 0, count: starts.count)
        guard let first = starts.first, barMs > 0, f.count > 3,
              let top = f.low.max(), top > 0, let rise = f.fluxLow.max(), rise > 0 else { return masks }

        for i in 1..<(f.count - 2) {
            let peak = f.fluxLow[i]
            guard Double(peak) >= 0.24 * Double(rise), peak > f.fluxLow[i - 1], peak >= f.fluxLow[i + 1] else { continue }
            let energy = Double(max(f.low[i], f.low[i + 1], f.low[i + 2]))
            let mid = Double(max(f.mid[i], f.mid[i + 1], f.mid[i + 2]))
            guard energy >= 0.04 * Double(top), energy >= 0.2 * mid,
                  i < 2 || Double(f.low[i - 2]) <= 0.65 * energy else { continue }
            let pos = BlendMath.jsRound((BlendFeatures.frameTimeMs(i) - first) * 16 / barMs)
            guard pos >= 0, pos < Double(16 * starts.count) else { continue }
            let tick = Int(pos)
            masks[tick >> 4] |= 1 << (tick & 15)
        }
        return masks
    }

    /// Соседние биты одной атаки объединяем. Серия начинается с трёх ударов
    /// с интервалами не более половины такта. Отдельные всплески отбрасываем.
    static func groove(_ masks: [Int], from: Int, until: Double) -> [Int] {
        var attacks = [Int]()
        var run = [Int]()
        var i = max(0, from)
        while i < masks.count, Double(i) < until {
            for bit in 0..<16 where masks[i] & (1 << bit) != 0 {
                let tick = 16 * i + bit
                if Double(tick) >= 16 * until { break }
                let gap = tick - (run.last ?? -16)
                if gap < 2 { continue }
                if gap > 8 { run.removeAll(keepingCapacity: true) }
                run.append(tick)
                if run.count == 3 { attacks.append(contentsOf: run) }
                else if run.count > 3 { attacks.append(tick) }
            }
            i += 1
        }
        return attacks
    }

    static func guidedSwap(_ a: BlendBars, _ b: BlendBars, out: Int, entry: Int,
                           bars: Int, ratio: Double) -> Double? {
        guard let left = a.kicks, let right = b.kicks, ratio > 0, ratio.isFinite else { return nil }
        let n = Double(bars)
        let middle = n / 2
        let incoming = groove(right, from: entry, until: Double(entry) + n * ratio + 1)
            .map { (Double($0) / 16 - Double(entry)) / ratio }
        guard let first = incoming.first else { return nil }
        let index = out + Int(middle)
        if first > middle, a.low.indices.contains(index), a.low[index] >= 0.4 {
            return min(n - 0.25, first)
        }

        let outgoing = groove(left, from: out, until: Double(out) + n)
        var target = middle
        if let last = outgoing.last, outgoing.count >= 2 {
            let after = Double(2 * last - outgoing[outgoing.count - 2]) / 16 - Double(out)
            if after >= middle - 1 && after < middle { target = after }
        }
        // Ближайший спад A важнее номинальной середины.
        var i = max(1, Int(ceil(middle - 1)))
        while i < bars, Double(i) <= middle + 1 {
            if a.low.indices.contains(out + i - 1), a.low.indices.contains(out + i),
               a.low[out + i - 1] - a.low[out + i] > 0.3 {
                target = Double(i)
                break
            }
            i += 1
        }
        return incoming.first { $0 >= target && $0 <= middle + 1 && $0 <= n - 0.25 }
    }
}
