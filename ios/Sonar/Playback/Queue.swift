import Foundation

/// Повтор: выключен → весь список → один трек (как кнопка в Windows-клиенте).
enum RepeatMode: String, Codable, Sendable {
    case off, all, one

    var next: RepeatMode {
        switch self {
        case .off: .all
        case .all: .one
        case .one: .off
        }
    }
}

/// Намерение действует и после ошибок загрузки, пока пользователь не меняет его.
enum PlaybackLoadIntent {
    case play, paused

    init(autoplay: Bool) { self = autoplay ? .play : .paused }

    var autoplay: Bool { self == .play }

    enum ResumeAction { case playItem, waitForLoad, startLoad }

    /// Повторный Play меняет намерение, но не отбирает у текущего запроса право установить трек.
    mutating func requestPlay(hasItem: Bool, isLoading: Bool) -> ResumeAction {
        self = .play
        if hasItem { return .playItem }
        return isLoading ? .waitForLoad : .startLoad
    }

    func autoplayForReload(isPlaying: Bool, isLoading: Bool) -> Bool {
        autoplay && (isPlaying || isLoading)
    }
}

/// Точное вхождение в секции «Ранее»: одинаковые ref могут встретиться несколько раз.
struct QueueHistorySelection {
    let queue: Int
    let trackIndex: Int

    func target(queue currentQueue: Int, order: [Int], pos: Int) -> Int? {
        guard queue == currentQueue, order.indices.contains(pos),
              let target = order[..<pos].firstIndex(of: trackIndex) else { return nil }
        return target
    }
}

/// Пока открыт свайп, анализ может сменить следующий трек. В пределах очереди
/// индексы в tracks не переиспользуются, даже если два трека имеют одинаковый ref.
struct QueueUpcomingSelection: Hashable {
    let queue: Int
    let trackIndex: Int

    init?(queue: Int, order: [Int], pos: Int, offset: Int) {
        guard order.indices.contains(pos), offset >= 0, offset < order.count - pos - 1 else { return nil }
        self.queue = queue
        trackIndex = order[pos + 1 + offset]
    }

    /// У List и фокуса один ключ. После вставки или удаления соседей
    /// меняется только позиция, даже когда у записей одинаковые ref.
    struct Row: Identifiable {
        let id: QueueUpcomingSelection
        let offset: Int
    }

    static func rows(queue: Int, order: [Int], pos: Int) -> [Row] {
        guard order.indices.contains(pos) else { return [] }
        return (0..<(order.count - pos - 1)).compactMap { offset in
            Self(queue: queue, order: order, pos: pos, offset: offset).map { Row(id: $0, offset: offset) }
        }
    }

    func offset(queue currentQueue: Int, order: [Int], pos: Int) -> Int? {
        guard queue == currentQueue, order.indices.contains(pos),
              let at = order[(pos + 1)...].firstIndex(of: trackIndex) else { return nil }
        return at - pos - 1
    }
}

/// Очередь без побочных эффектов — порт `windows/src/player/queue.ts` (с теми же тестами).
/// Менять во всех местах: Windows (`queue.ts`), iOS (этот файл), Android (`playback/Queue.kt`).
enum QueueMath {
    /// Порядок индексов треков. При перемешивании текущий трек остаётся первым.
    static func makeOrder(length: Int, current: Int, shuffle: Bool, random: () -> Double = { Double.random(in: 0 ..< 1) }) -> [Int] {
        let order = Array(0 ..< length)
        guard shuffle, length >= 2 else { return order }
        var rest = order.filter { $0 != current }
        var i = rest.count - 1
        while i > 0 {
            let j = Int(random() * Double(i + 1))
            rest.swapAt(i, j)
            i -= 1
        }
        return [current] + rest
    }

    /// Перемешивает только оставшиеся *вхождения*, а не все треки исходного списка.
    /// При выключении возвращаем исходный порядок оставшихся индексов, сохраняя текущий.
    static func toggledOrder(_ order: [Int], pos: Int, shuffle: Bool) -> (order: [Int], pos: Int)? {
        guard order.indices.contains(pos) else { return nil }
        let current = order[pos]
        if shuffle { return ([current] + order.filter { $0 != current }.shuffled(), 0) }
        let sorted = order.sorted()
        guard let newPos = sorted.firstIndex(of: current) else { return nil }
        return (sorted, newPos)
    }

    enum NaturalEnd: Equatable {
        case pause(at: Int?)
        case replay
        case advance
    }

    /// «До конца трека» гасит воспроизведение даже при повторе одного; сам режим повтора не меняется.
    static func naturalEnd(pos: Int, length: Int, repeat mode: RepeatMode, sleepAtEnd: Bool) -> NaturalEnd {
        if sleepAtEnd { return .pause(at: nextPos(pos, length: length, repeat: mode, manual: false)) }
        return mode == .one ? .replay : .advance
    }

    /// Следующая позиция в порядке. manual — нажали «вперёд» (повтор трека не держит). nil — очередь кончилась.
    static func nextPos(_ pos: Int, length: Int, repeat mode: RepeatMode, manual: Bool) -> Int? {
        guard length > 0 else { return nil }
        if mode == .one, !manual { return pos }
        if pos + 1 < length { return pos + 1 }
        return mode == .off ? nil : 0
    }

    /// «Назад»: на первой позиции остаёмся на ней (трек лишь перематывается в начало) — при любом повторе;
    /// на конец очереди (там похожие автоплея) не разворачиваемся. Как `prevPos` на ПК.
    static func prevPos(_ pos: Int, length: Int, repeat mode: RepeatMode) -> Int {
        pos > 0 ? pos - 1 : 0
    }

    /// Засчитать прослушивание: дослушал хотя бы до min(30 с, половины трека) — SPEC §3.8.
    static func countsAsPlay(listenedMs: Int, durationMs: Int) -> Bool {
        listenedMs >= min(30_000, durationMs > 0 ? durationMs / 2 : 30_000)
    }

    /// Вставить трек в очередь: next — сразу после текущего, иначе в конец. Трек дописывается в конец
    /// списка; меняется только порядок.
    static func enqueue(order: [Int], pos: Int, newIndex: Int, next: Bool) -> [Int] {
        guard !order.isEmpty else { return [newIndex] }
        var out = order
        out.insert(newIndex, at: next ? min(pos + 1, out.count) : out.count)
        return out
    }

    /// Убрать из порядка трек «Далее» со смещением offset (0 — ближайший). Текущий и прошлые не трогаются.
    static func removeUpcoming(order: [Int], pos: Int, offset: Int) -> [Int] {
        let at = pos + 1 + offset
        guard offset >= 0, order.indices.contains(at) else { return order }
        var out = order
        out.remove(at: at)
        return out
    }

    /// Переставить трек «Далее» со смещением offset сразу за текущий (toEnd — в конец очереди).
    static func moveUpcoming(order: [Int], pos: Int, offset: Int, toEnd: Bool) -> [Int] {
        let at = pos + 1 + offset
        guard offset >= 0, order.indices.contains(at) else { return order }
        var out = order
        let index = out.remove(at: at)
        out.insert(index, at: toEnd ? out.count : min(pos + 1, out.count))
        return out
    }
}

/// Автоплей принадлежит вхождению в tracks. Порядок можно перемешать или
/// укоротить, но ни один из его индексов не переиспользуется в этой очереди.
enum QueueAutoplay {
    /// До появления индексов снимок хранил только ref. Не угадываем, какую из
    /// одинаковых строк добавил человек, даже если окно позже станет короче.
    static func unambiguous(refs: [String], legacy: [String]) -> Set<Int> {
        guard !legacy.isEmpty else { return [] }
        let wanted = Set(legacy)
        var first: [String: Int] = [:]
        var repeated: Set<String> = []
        for (i, ref) in refs.enumerated() where wanted.contains(ref) {
            if first.updateValue(i, forKey: ref) != nil { repeated.insert(ref) }
        }
        return Set(first.compactMap { repeated.contains($0.key) ? nil : $0.value })
    }

    static func withoutUpcoming(_ order: [Int], pos: Int, automatic: Set<Int>) -> [Int] {
        guard order.indices.contains(pos), !automatic.isEmpty else { return order }
        return Array(order[...pos]) + order[(pos + 1)...].filter { !automatic.contains($0) }
    }

    /// Под заголовком «Авто похожие» — только непрерывный хвост. После
    /// перемешивания отдельные рекомендации могут встречаться и выше.
    static func tailStart(_ order: ArraySlice<Int>, automatic: Set<Int>) -> Int {
        let lastManual = order.lastIndex { !automatic.contains($0) }
        return lastManual.map { $0 - order.startIndex + 1 } ?? 0
    }

    static func playedBoundary(_ order: ArraySlice<Int>, automatic: Set<Int>) -> Int? {
        let first = tailStart(order, automatic: automatic)
        return first > 0 && first < order.count ? first : nil
    }
}

/// Правка меняет только будущие вхождения. Номер строки в tracks различает дубли одного ref.
struct QueueBatchEdit {
    enum Action {
        case remove, first, last
        case before(Int)
    }

    let queue: Int
    let anchor: Int
    let original: [Int]
    let updated: [Int]
    let deleted: Set<Int>
    var moved = Set<Int>()
    var priorManual = Set<Int>()
    var priorAutomatic = Set<Int>()
    var priorWave = Set<Int>()

    init?(queue: Int, order: [Int], pos: Int, hold: Bool, selected: Set<Int>, action: Action) {
        guard order.indices.contains(pos), !selected.isEmpty else { return nil }
        let start = pos + (hold ? 2 : 1)
        let tail = Array(order.dropFirst(start))
        let moving = tail.filter(selected.contains)
        guard moving.count == selected.count else { return nil }
        var next = tail.filter { !selected.contains($0) }
        switch action {
        case .remove:
            deleted = selected
        case .first, .last, .before:
            let at: Int
            switch action {
            case .first: at = 0
            case .before(let target):
                guard let index = next.firstIndex(of: target) else { return nil }
                at = index
            default: at = next.count
            }
            next.insert(contentsOf: moving, at: at)
            deleted = []
        }
        guard tail != next else { return nil }
        self.queue = queue
        anchor = order[pos]
        original = tail
        updated = Array(order.prefix(start)) + next
    }

    func undo(queue: Int, order: [Int], pos: Int, hold: Bool, available: (Int) -> Bool) -> [Int]? {
        guard self.queue == queue, order.indices.contains(pos), order.prefix(pos + 1).contains(anchor) else { return nil }
        let start = pos + (hold ? 2 : 1)
        let prefix = Array(order.prefix(start))
        let fixed = Set(prefix)
        let live = Set(order.dropFirst(start))
        let prior = Set(original)
        // Не перетирать новый порядок после перемешивания или отдельной правки.
        let common = prior.intersection(live)
        guard updated.filter(common.contains) == order.dropFirst(start).filter(common.contains) else { return nil }
        var additions = [Int]()
        var before = [Int: [Int]]()
        for item in order.dropFirst(start) {
            if !prior.contains(item) { additions.append(item) }
            else if !additions.isEmpty {
                before[item] = additions
                additions = []
            }
        }
        var result = prefix
        for item in original where !fixed.contains(item) {
            if live.contains(item) {
                if let extra = before[item] { result += extra }
                result.append(item)
            } else if deleted.contains(item), available(item) {
                result.append(item)
            }
        }
        return result + additions
    }
}

/// Смещения List относятся к видимому кадру. Переносим только его вхождения и его границу.
enum QueueGroupDrag {
    static func range(in rows: [QueueUpcomingSelection], from start: QueueUpcomingSelection?,
                      through end: QueueUpcomingSelection) -> Set<QueueUpcomingSelection>? {
        guard let start, let a = rows.firstIndex(of: start), let b = rows.firstIndex(of: end),
              start.queue == end.queue, a != b else { return nil }
        return Set(rows[min(a,b)...max(a,b)])
    }

    static func move(rows: [QueueUpcomingSelection], selected: Set<QueueUpcomingSelection>,
                     offsets: IndexSet, destination: Int, hold: Bool)
    -> (group: Set<QueueUpcomingSelection>, action: QueueBatchEdit.Action)? {
        let first = hold ? 1 : 0
        guard let low = offsets.first, low >= first, let high = offsets.last, high < rows.count,
              destination >= first, destination <= rows.count else { return nil }
        let dragged = Set(offsets.map { rows[$0] })
        let group = dragged.isDisjoint(with: selected) ? dragged : selected.union(dragged)
        guard group.isSubset(of: rows.dropFirst(first)) else { return nil }
        let target = rows.dropFirst(destination).first { !group.contains($0) }
        return (group, target.map { .before($0.trackIndex) } ?? .last)
    }
}
