import Foundation

/// «Набор в дорогу» (Хранилище): скачать заранее несколько часов музыки — через один Sonar Mix и Любимые.
/// Зеркало ПК `windows/src/lib/travel-set.ts` — **правила менять в обоих местах**.
enum TravelSet {
    static let hours = [1, 2, 4, 8]
    /// Длина неизвестна — считаем как средний трек, 3,5 минуты.
    static let fallbackMs = 210_000
    /// Сколько треков волны просить на набор (как ПК `min(120, часы × 10)`).
    static func waveWanted(_ hours: Int) -> Int { min(120, hours * 10) }

    /// Чередует волну и Любимые, пока не наберётся `hours` часов. Недоступные, уже скачанные и повторы — мимо;
    /// кончился один источник — добирает из другого.
    static func pick(wave: [Track], liked: [Track], hours: Double, have: Set<String>) -> [Track] {
        let goal = hours * 3_600_000
        let ok: (Track) -> Bool = { $0.available && !have.contains($0.ref) }
        let pools = [wave.filter(ok), liked.filter(ok)]
        var idx = [0, 0]
        var seen: Set<String> = []
        var out: [Track] = []
        var total = 0.0
        var turn = 0
        while total < goal, idx[0] < pools[0].count || idx[1] < pools[1].count {
            let p = turn % 2
            turn += 1
            let pool = pools[p].count > idx[p] ? p : 1 - p
            let track = pools[pool][idx[pool]]
            idx[pool] += 1
            guard seen.insert(track.ref).inserted else { continue }
            out.append(track)
            total += Double(duration(track))
        }
        return out
    }

    /// Сколько часов в наборе, с точностью до десятой.
    static func hoursOf(_ list: [Track]) -> Double {
        let ms = list.reduce(0) { $0 + duration($1) }
        return (Double(ms) / 3_600_000 * 10).rounded() / 10
    }

    /// «1.5», «2» — как число в JS на ПК.
    static func hoursText(_ hours: Double) -> String {
        hours == hours.rounded() ? String(Int(hours)) : String(format: "%.1f", hours)
    }

    private static func duration(_ track: Track) -> Int { track.durationMs > 0 ? track.durationMs : fallbackMs }
}
