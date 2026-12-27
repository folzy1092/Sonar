import Foundation

// Сет-билдер (docs/PACK_2.md §1) — порт `windows/src/player/blend/set-builder.ts`: алгоритм и веса менять в обоих
// местах, общий пример — `windows/src/player/blend/set-builder.fixture.json` (порядок обязан совпасть).
// Порядок выбранных треков для DJ-сета: сравнение двух цепочек с локальными перестановками, стоимость перехода = расстояние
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

/// Три ручные точки на 0, 50 и 100 % сета. Переход в редактор только показывает
/// такую форму. До первого изменения действуют старые пресеты, в том числе среднее у «Ровно».
struct SetEnergy: Hashable, Sendable {
    let warmup: Int
    let peak: Int
    let finish: Int

    init(_ warmup: Int, _ peak: Int, _ finish: Int) {
        func level(_ value: Int) -> Int { (min(max(0, value), 100) + 2) / 5 * 5 }
        self.warmup = level(warmup)
        self.peak = level(peak)
        self.finish = level(finish)
    }

    init(_ curve: SetCurve) {
        switch curve {
        case .flat: self.init(50, 50, 50)
        case .rise: self.init(0, 50, 100)
        case .wave: self.init(0, 100, 0)
        case .fall: self.init(100, 50, 0)
        }
    }

    func target(_ position: Int, count: Int, lo: Double, hi: Double) -> Double {
        let t = min(1, Double(position) / Double(max(1, count - 1)))
        let level = t <= 0.5
            ? Double(warmup) + 2 * t * Double(peak - warmup)
            : Double(peak) + (2 * t - 1) * Double(finish - peak)
        return lo + (hi - lo) * level / 100
    }

    /// Все промежутки используют одну шкалу и одну длину, включая закреплённые треки.
    struct Profile: Sendable {
        let points: SetEnergy
        let count: Int
        let lo: Double
        let hi: Double

        init?(_ points: SetEnergy?, input: [SetInput], count: Int) {
            guard let points else { return nil }
            let values = input.compactMap { item -> Double? in
                guard let bpm = item.bpm, let loudness = item.loudness else { return nil }
                return BlendParty.trackEnergy(loudness: loudness, bpm: bpm)
            }
            guard let lo = values.min(), let hi = values.max() else { return nil }
            self.points = points
            self.count = count
            self.lo = lo
            self.hi = hi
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
    /// Позиция в исходном списке сборщика. Сам алгоритм ранжирования G04 обходит ref один раз.
    var slot: Int? = nil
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
        isJump(bpmA: a.bpm, keyA: a.key, bpmB: b.bpm, keyB: b.key)
    }

    static func isJump(bpmA: Double, keyA: Int?, bpmB: Double, keyB: Int?) -> Bool {
        if let d = camelotDistance(keyA, keyB), d >= jumpKey { return true }
        return bpmDiffPct(bpmA, bpmB) > jumpBpmPct
    }

    enum Ranking { case greedy, twoStep, chain }

    /// Сравниваем весь сет. Меньшая цена лучше, скачки считаем по тем же правилам, что и в строке плеера.
    private struct Cost {
        var worst = 0.0
        var sum = 0.0
        var jumps = 0

        mutating func add(_ cost: Double, _ jump: Bool) {
            worst = max(worst, cost)
            sum += cost
            if jump { jumps += 1 }
        }

        func noWorse(than other: Self) -> Bool {
            worst <= other.worst + eps && sum <= other.sum + eps && jumps <= other.jumps
        }

        func preferred(to other: Self) -> Bool {
            if abs(worst - other.worst) > eps { return worst < other.worst }
            if jumps != other.jumps { return jumps < other.jumps }
            return sum < other.sum - eps
        }
    }

    private static func cost(_ order: [Item], _ targets: [Double]) -> Cost {
        var total = Cost()
        for i in 1..<order.count {
            total.add(stepCost(order[i - 1], order[i], targets[i]), isJump(order[i - 1], order[i]))
        }
        return total
    }

    /// Два прохода, перестановки в пределах восьми позиций. Старт и хвост без анализа не двигаются.
    /// При обмене двух строк меняются только ссылки на соседей, общую границу учитываем один раз.
    private static func refine(_ seed: [Item], _ targets: [Double], refs: [String] = [],
                               preserveLast: Bool = false, budget: Double = 0) -> [Item] {
        let n = seed.count, last = n - (preserveLast ? 2 : 1)
        guard last > 1 else { return seed }
        let repeats = !refs.isEmpty
        let base = repeats ? cost(seed, targets) : Cost()
        let limit = max(base.sum, budget)
        var order = seed, sum = base.sum
        for _ in 0..<2 {
            var changed = false
            for i in 1..<last {
                for j in (i + 1)...min(last, i + lookaheadWidth) {
                    var before = Cost(), after = Cost(), removed = 0
                    func swapped(_ k: Int) -> Item { order[k == i ? j : (k == j ? i : k)] }
                    func edge(_ k: Int) {
                        let a = order[k - 1], b = order[k]
                        let x = swapped(k - 1), y = swapped(k)
                        if repeats {
                            if refs[a.index] == refs[b.index] { removed += 1 }
                            if refs[x.index] == refs[y.index] { removed -= 1 }
                        }
                        before.add(stepCost(a, b, targets[k]), isJump(a, b))
                        after.add(stepCost(x, y, targets[k]), isJump(x, y))
                    }
                    edge(i)
                    edge(i + 1)
                    if j > i + 1 { edge(j) }
                    if j + 1 < n { edge(j + 1) }
                    if repeats {
                        let delta = after.sum - before.sum
                        guard removed > 0, after.worst <= base.worst + eps, after.jumps <= before.jumps,
                              sum + delta <= limit + eps else { continue }
                        sum += delta
                    } else {
                        guard after.noWorse(than: before), after.preferred(to: before) else { continue }
                    }
                    order.swapAt(i, j)
                    changed = true
                }
            }
            if !changed { break }
        }
        return order
    }

    /// Не ухудшаем прежнюю цепочку ни по одному критерию. По возможности сохраняем и
    /// границы жадного порядка. При равенстве не переставляем строки ради другого старта.
    private static func rank(_ initial: [Item], greedy: [Item], targets: [Double]) -> [Item] {
        let baseline = cost(initial, targets)
        let current = refine(initial, targets)
        let left = cost(current, targets)
        let candidate = refine(greedy, targets)
        let right = cost(candidate, targets)
        if right.noWorse(than: baseline), right.preferred(to: left) || !left.noWorse(than: cost(greedy, targets)) {
            return candidate
        }
        return left.noWorse(than: baseline) ? current : initial
    }

    /// Внутренний ref — номер вхождения. Исходный ref нужен лишь для выявления
    /// повторов. Не меняем границы у закреплений и худший стык выбранной цепочки.
    private static func separateRepeats(_ seed: [Item], _ initial: [Item], _ greedy: [Item],
                                        _ targets: [Double], originals: [String: String],
                                        preserveLast: Bool) -> [Item] {
        let n = seed.count, last = n - (preserveLast ? 2 : 1)
        guard last > 1, !originals.isEmpty else { return seed }
        var refs = Array(repeating: "", count: n)
        for item in seed { refs[item.index] = originals[item.ref] ?? item.ref }
        guard Set(refs).count < n else { return seed }
        let budget = min(cost(initial, targets).sum, cost(greedy, targets).sum)
        return refine(seed, targets, refs: refs, preserveLast: preserveLast, budget: budget)
    }

    /// Порядок сета. Вход — в порядке списка на экране; одинаковые ref — один раз.
    static func build(_ input: [SetInput], curve: SetCurve, ranking: Ranking = .chain,
                      profile: SetEnergy.Profile? = nil, offset: Int = 0,
                      originals: [String: String] = [:], preserveLast: Bool = false) -> SetResult {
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
        let targets = (0..<n).map { i -> Double in
            if let profile {
                return profile.points.target(offset + i, count: profile.count, lo: profile.lo, hi: profile.hi)
            }
            return curveTarget(curve, i, n, lo: lo, hi: hi, mean: mean)
        }
        func target(_ i: Int) -> Double { targets[i] }

        // старт — ближе всех к кривой в начале
        var first = items[0]
        for it in items {
            if abs(it.energy - target(0)) < abs(first.energy - target(0)) - eps { first = it }
        }
        var order: [Item] = [first]
        if ranking != .greedy {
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
        }
        if ranking != .twoStep {
            var greedy = [first]
            var pool = items.filter { $0.index != first.index }
            for j in 1..<n {
                let cur = greedy[j - 1]
                var best = 0, price = Double.infinity
                for i in pool.indices {
                    let candidate = stepCost(cur, pool[i], target(j))
                    if candidate < price {
                        price = candidate
                        best = i
                    }
                }
                greedy.append(pool.remove(at: best))
            }
            if ranking == .greedy {
                order = greedy
            } else {
                let best = rank(order, greedy: greedy, targets: targets)
                order = separateRepeats(best, order, greedy, targets, originals: originals, preserveLast: preserveLast)
            }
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
