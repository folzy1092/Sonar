import Foundation

// Сет-билдер (docs/PACK_2.md §1) — порт `windows/src/player/blend/set-builder.ts`: алгоритм и веса менять в обоих
// местах, общий пример — `windows/src/player/blend/set-builder.fixture.json` (порядок обязан совпасть).
// Порядок выбранных треков для DJ-сета: жадный поиск с просмотром на 2 шага, стоимость перехода = расстояние
// Camelot + разница темпа в % (с учётом ×2 / ×0,5) + отклонение энергии от кривой. Без анализа — в конец, как были.

enum SetCurve: String, CaseIterable, Hashable, Sendable {
    case flat, rise, wave, fall

    /// Ключ перевода.
    var title: String {
        switch self {
        case .flat: "Ровно"
        case .rise: "Разгон"
        case .wave: "Волна"
        case .fall: "На спад"
        }
    }
}

struct SetInput: Hashable, Sendable, Decodable {
    let ref: String
    /// nil — анализа нет.
    let bpm: Double?
    /// 0…11 мажор, 12…23 минор, nil — не знаем.
    let key: Int?
    /// ~LUFS; nil — анализа нет.
    let loudness: Double?
}

struct SetRow: Hashable, Sendable {
    let ref: String
    let bpm: Double?
    let key: Int?
    let analyzed: Bool
    /// Переход в этот трек из предыдущего — скачок по тональности или темпу.
    let jump: Bool
}

struct SetResult: Hashable, Sendable {
    let rows: [SetRow]
    let jumps: Int
    let analyzed: Int
}

enum SetBuilder {
    /// Больше стольких треков сет не собирает: анализ качает каждый трек (как ПК `SET_MAX`).
    static let maxTracks = 100
    /// Цена шага по кругу Camelot.
    static let wKey = 1.0
    /// Цена 1 % разницы темпа.
    static let wBpm = 0.25
    /// Цена отклонения энергии от кривой на всю шкалу 0…1.
    static let wEnergy = 10.0
    /// Тональность одного из треков неизвестна — как два шага по кругу.
    static let unknownKeyCost = 2
    /// Сколько лучших по первому шагу кандидатов смотрим на второй шаг.
    static let lookaheadWidth = 8
    /// Скачок: тональности дальше стольких шагов по кругу…
    static let jumpKey = 2
    /// …или темп разошёлся больше чем на столько процентов.
    static let jumpBpmPct = 8.0
    /// Равные стоимости — по порядку во входе.
    private static let eps = 1e-9

    private struct Item {
        let ref: String
        let index: Int
        let bpm: Double
        let key: Int?
        let energy: Double
    }

    /// Та же клетка и параллельная — 0, ±1 — 1, дальше — шагов по кругу (+1, если буква другая). nil — не знаем.
    static func camelotDistance(_ a: Int?, _ b: Int?) -> Int? {
        guard let a, let b else { return nil }
        let ca = BlendCamelot.camelot(a)
        let cb = BlendCamelot.camelot(b)
        let step = BlendMath.mod(cb.num - ca.num, 12)
        let d = min(step, 12 - step)
        if d == 0 { return 0 }
        return ca.minor == cb.minor ? d : d + 1
    }

    /// Разница темпа в %: половинный и двойной — один и тот же темп.
    static func bpmDiffPct(_ a: Double, _ b: Double) -> Double {
        guard a > 0, b > 0 else { return 0 }
        var best = Double.infinity
        for f in [1.0, 2.0, 0.5] {
            let x = a * f
            let pct = (abs(b - x) / x) * 100
            if pct < best { best = pct }
        }
        return best
    }

    /// Целевая энергия трека на месте i из n. lo / hi / mean — по энергиям треков сета.
    static func curveTarget(_ curve: SetCurve, _ i: Int, _ n: Int, lo: Double, hi: Double, mean: Double) -> Double {
        let t = n > 1 ? Double(i) / Double(n - 1) : 0
        switch curve {
        case .flat: return mean
        case .rise: return lo + (hi - lo) * t
        case .fall: return hi - (hi - lo) * t
        // треугольник: с низа к пику на середине и обратно (без cos — одинаково до бита на ПК и iPhone)
        case .wave: return lo + (hi - lo) * (t <= 0.5 ? 2 * t : 2 - 2 * t)
        }
    }

    private static func keyCost(_ a: Item, _ b: Item) -> Int {
        camelotDistance(a.key, b.key) ?? unknownKeyCost
    }

    private static func stepCost(_ a: Item, _ b: Item, _ target: Double) -> Double {
        wKey * Double(keyCost(a, b)) + wBpm * bpmDiffPct(a.bpm, b.bpm) + wEnergy * abs(b.energy - target)
    }

    private static func isJump(_ a: Item, _ b: Item) -> Bool {
        if let d = camelotDistance(a.key, b.key), d >= jumpKey { return true }
        return bpmDiffPct(a.bpm, b.bpm) > jumpBpmPct
    }

    /// Порядок сета. Вход — в порядке списка на экране; одинаковые ref — один раз.
    static func build(_ input: [SetInput], curve: SetCurve) -> SetResult {
        var seen = Set<String>()
        var items: [Item] = []
        var without: [SetRow] = []
        for x in input {
            guard seen.insert(x.ref).inserted else { continue }
            guard let bpm = x.bpm, let loudness = x.loudness else {
                without.append(SetRow(ref: x.ref, bpm: nil, key: nil, analyzed: false, jump: false))
                continue
            }
            items.append(Item(ref: x.ref, index: items.count, bpm: bpm, key: x.key,
                              energy: BlendParty.trackEnergy(loudness: loudness, bpm: bpm)))
        }
        let n = items.count
        guard n > 0 else { return SetResult(rows: without, jumps: 0, analyzed: 0) }

        var lo = Double.infinity
        var hi = -Double.infinity
        var sum = 0.0
        for it in items {
            lo = min(lo, it.energy)
            hi = max(hi, it.energy)
            sum += it.energy
        }
        let mean = sum / Double(n)
        let target = { (i: Int) in curveTarget(curve, i, n, lo: lo, hi: hi, mean: mean) }

        // старт — ближе всех к кривой в начале
        var first = items[0]
        for it in items {
            if abs(it.energy - target(0)) < abs(first.energy - target(0)) - eps { first = it }
        }
        var order: [Item] = [first]
        var rest = items.filter { $0.index != first.index }

        for j in 1..<n {
            let cur = order[order.count - 1]
            let scored = rest
                .map { (c: $0, s: stepCost(cur, $0, target(j))) }
                .sorted { $0.s != $1.s ? $0.s < $1.s : $0.c.index < $1.c.index }
                .prefix(lookaheadWidth)
            var best = scored[scored.startIndex].c
            var bestTotal = Double.infinity
            for (c, s) in scored {
                var ahead = 0.0
                if rest.count > 1 {
                    ahead = .infinity
                    for d in rest where d.index != c.index {
                        ahead = min(ahead, stepCost(c, d, target(j + 1)))
                    }
                }
                let total = s + ahead
                if total < bestTotal - eps {
                    best = c
                    bestTotal = total
                }
            }
            order.append(best)
            rest = rest.filter { $0.index != best.index }
        }

        var jumps = 0
        var rows: [SetRow] = []
        for (i, it) in order.enumerated() {
            let jump = i > 0 && isJump(order[i - 1], it)
            if jump { jumps += 1 }
            rows.append(SetRow(ref: it.ref, bpm: it.bpm, key: it.key, analyzed: true, jump: jump))
        }
        return SetResult(rows: rows + without, jumps: jumps, analyzed: n)
    }
}
