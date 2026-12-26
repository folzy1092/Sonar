import Foundation

/// Слева синтетическая гласная 200 Гц с двумя гармониками, справа отдельная метка атаки.
enum SyntheticVoice {
    static func sample(_ frame: Int) -> SIMD2<Float> {
        let x = Double(frame) * 2 * .pi / 240
        let vocal = 0.5 * sin(x) + 0.14 * sin(x * 2) + 0.03 * sin(x * 3)
        let pulse = max(0, 1 - Double(abs(frame % 9600 - 4800)) / 24)
        return .init(Float(vocal), Float(pulse))
    }

    /// После первых 2400 кадров — двухсекундный возврат. Интеграл от скорости,
    /// независимо от часов транспорта, используется и для поиска ожидаемой атаки.
    static func distance(_ output: Double, initial: Double, returning: Bool) -> Double {
        guard returning, output > 2400 else { return output * initial }
        let x = (output - 2400) / 96_000
        return output * initial + (1 - initial) * 96_000 * (x * x * x - 0.5 * pow(x, 4))
    }

    static func compare(_ initial: Double, preserve: Bool, left: [Float], right: [Float],
                        position: Double, source: String, returning: Bool = false, checkMixer: Bool = false) -> Bool {
        guard left.count == right.count, !left.isEmpty, left.allSatisfy(\.isFinite),
              right.allSatisfy(\.isFinite) else { return false }
        let expected = distance(Double(left.count), initial: initial, returning: returning)
        guard abs(expected - position) < 0.01 else { return false }
        func outputTime(_ input: Int) -> Double {
            guard returning else { return Double(input) / initial }
            var lo = 0.0, hi = Double(left.count)
            for _ in 0..<32 {
                let mid = (lo + hi) / 2
                if distance(mid, initial: initial, returning: true) < Double(input) { lo = mid } else { hi = mid }
            }
            return (lo + hi) / 2
        }
        // Измеряем позиции самих ударов в правом канале. Окно шире диапазона поиска WSOLA.
        let marks = Array(stride(from: 4800, through: Int(position) - 960, by: 9600))
        var times = [Int]()
        var offsets = [Int]()
        var widths = [Int]()
        for mark in marks {
            let center = Int(outputTime(mark).rounded())
            guard center >= 720, center + 720 < right.count else { return false }
            let range = (center - 720)...(center + 720)
            let strongest = range.max { right[$0] < right[$1] }!
            if right[strongest] < 0.08 { continue }
            times.append(strongest)
            offsets.append(strongest - center)
            widths.append(range.filter { right[$0] >= right[strongest] / 2 }.count)
        }
        guard times.count >= 2 else { return false }
        let measured = Double(times.count - 1) * 9600 / Double(times.last! - times.first!)
        let crossings = (1..<left.count).filter { left[$0 - 1] <= 0 && left[$0] > 0 }
        guard crossings.count >= 2 else { return false }
        let hz = Double(crossings.count - 1) * 48_000 / Double(crossings.last! - crossings.first!)
        let jitter = zip(crossings, crossings.dropFirst()).map { abs(Double($1 - $0) - 48_000 / hz) }.max()!
        let reference = Double(marks.last! - marks.first!) / (outputTime(marks.last!) - outputTime(marks.first!))
        let rateLabel = source == "AVAssetReader.timeDomain" ? "requested" : "transport"
        print("source=\(source) preserve=\(preserve) initial=\(initial) returning=\(returning) \(rateLabel)=\(position / Double(left.count)) beats=\(measured) reference=\(reference) detected=\(times.count)/\(marks.count) medianDelayFrames=\(offsets.sorted()[offsets.count/2]) maxOffsetFrames=\(offsets.map(abs).max()!) maxFWHM=\(widths.max()!) pitchHz=\(hz) maxPeriodErrorFrames=\(jitter)")
        // У микшера монотонный эталон имеет период 240, а атака занимает 25 кадров на полувысоте.
        // Один период для положения атаки, по два отсчёта для измерения периода и краёв импульса.
        if checkMixer && (jitter > 2 || offsets.contains { abs($0) > 240 } || widths.contains { !(23...27).contains($0) }) {
            return false
        }
        return times.count == marks.count && abs(measured - reference) < (preserve ? 0.009 : 0.0001)
            && abs(hz - (preserve ? 200 : 200 * initial)) < 1.0
    }
}
