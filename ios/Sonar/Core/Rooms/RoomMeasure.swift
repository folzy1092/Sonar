import Foundation

/// Замер синхронизации комнат до сетевой части (docs/ROOMS.md §4.1, отчёт — docs/ROOMS_MEASURE.md): телефон и ПК играют
/// один трек, раз в секунду считается расхождение «позиция телефона − где сейчас ПК». Где ПК — из его `state` по пульту
/// (`RemoteState.position(after:)`) плюс полпути связи (`rtt / 2`: `state` шёл к телефону столько же). Порог из задания:
/// стабильно больше ~500 мс — серверную часть комнат не делаем.
enum RoomMeasure {
    static let threshold: Double = 500
    static let sampleEvery: TimeInterval = 1
    static let duration: TimeInterval = 60
    /// Первые секунды после старта — догон и прогрев потока, в итог не идут.
    static let warmup: TimeInterval = 5

    struct Sample: Equatable, Sendable {
        var at: TimeInterval
        /// мс: плюс — телефон впереди ПК.
        var driftMs: Double
    }

    struct Summary: Equatable, Sendable {
        var count: Int
        /// Медиана со знаком: постоянный сдвиг (комната поправит его скоростью — `syncAction`).
        var medianMs: Double
        /// Медиана |расхождения| — по ней вердикт: скачки ±800 не схлопываются в «около нуля».
        var medianAbsMs: Double
        /// Разброс вокруг медианы, p90 |x − медиана| — дрожание, которое подстройкой не убрать.
        var spreadMs: Double
        var p90AbsMs: Double
        var maxAbsMs: Double
        /// Медиана |расхождения| ниже порога.
        var ok: Bool
    }

    /// Где ПК сейчас, с: позиция из `state` + сколько прошло с его получения + полпути связи.
    static func pcPosition(_ state: RemoteState, receivedAt: Date, now: Date, rttMs: Double?) -> Double {
        state.position(after: now.timeIntervalSince(receivedAt) + (rttMs ?? 0) / 2000)
    }

    static func drift(phone: Double, pc: Double) -> Double { (phone - pc) * 1000 }

    static func summary(_ samples: [Sample]) -> Summary? {
        let use = samples.filter { $0.at >= warmup }.map(\.driftMs)
        guard !use.isEmpty else { return nil }
        func median(_ v: [Double]) -> Double {
            let s = v.sorted()
            return s.count % 2 == 1 ? s[s.count / 2] : (s[s.count / 2 - 1] + s[s.count / 2]) / 2
        }
        func p90(_ v: [Double]) -> Double {
            let s = v.sorted()
            return s[min(s.count - 1, Int((Double(s.count) * 0.9).rounded(.up)) - 1)]
        }
        let mid = median(use)
        let abs = use.map { Swift.abs($0) }
        let medianAbs = median(abs)
        return Summary(count: use.count, medianMs: mid, medianAbsMs: medianAbs, spreadMs: p90(use.map { Swift.abs($0 - mid) }),
                       p90AbsMs: p90(abs), maxAbsMs: abs.max() ?? 0, ok: medianAbs < threshold)
    }

    /// Строка для отчёта: что за трек, откуда, числа.
    static func report(ref: String, title: String, rttMs: Double?, summary: Summary) -> String {
        let source = ref.hasPrefix("sc:") ? "SoundCloud (HLS)" : ref.hasPrefix("ym:") ? "Яндекс (mp3)" : ref
        func ms(_ v: Double) -> String { String(Int(v.rounded())) }
        // строка — для отчёта в docs/ROOMS_MEASURE.md (русский документ), поэтому без t()
        return "\(source) · «\(title)» · замеров \(summary.count) · медиана \(ms(summary.medianMs)) мс · медиана |\(ms(summary.medianAbsMs))| мс"
            + " · разброс p90 \(ms(summary.spreadMs)) мс · p90 |\(ms(summary.p90AbsMs))| мс · максимум |\(ms(summary.maxAbsMs))| мс"
            + " · RTT \(rttMs.map(ms) ?? "—") мс · \(summary.ok ? "в пределах 500 мс" : "больше 500 мс")"
    }
}
