/// Меняем только строки, которые были при открытии редактора. Индексы указывают на свежий список.
struct PlaylistEditPlan {
    let indexes: [Int]
    let removedRefs: Set<String>
    let removedIndices: [Int]
    var removedCount: Int { removedIndices.count }

    // Legacy lists can contain multiple occurrences of one ref. Never collapse them on Done.
    private struct Slot: Hashable { let ref: String; let ordinal: Int }
    private static func slots(_ refs: [String]) -> [Slot] {
        var counts: [String: Int] = [:]
        return refs.map { ref in
            let ordinal = counts[ref, default: 0]
            counts[ref] = ordinal + 1
            return Slot(ref: ref, ordinal: ordinal)
        }
    }

    static func merge(base: [String], draft: [String], current: [String]) -> PlaylistEditPlan? {
        guard draft != base else { return nil }
        return resolve(original: slots(base), edited: slots(draft), live: slots(current))
    }

    /// Нумерация по одному ref после удаления теряет, какую копию выбрали.
    /// В черновике сохраняем исходный номер каждой строки до нажатия «Готово».
    static func merge(base: [Track], order: [Int], current: [Track]) -> PlaylistEditPlan? {
        guard !order.elementsEqual(base.indices), order.allSatisfy(base.indices.contains),
              Set(order).count == order.count else { return nil }
        let original = base.indices.map { Slot(ref: base[$0].ref, ordinal: $0) }
        let edited = order.map { original[$0] }
        guard base != current else { return resolve(original: original, edited: edited, live: original) }

        // Синк мог принести перестановку, новые карточки и новые вхождения. Среди
        // повторов сначала сопоставляем целые карточки, оставшиеся — только один к одному.
        var live = current.indices.map { Slot(ref: current[$0].ref, ordinal: -1 - $0) }
        let before = Dictionary(grouping: base.indices, by: { base[$0].ref })
        let now = Dictionary(grouping: current.indices, by: { current[$0].ref })
        let retained = Set(order)
        for (ref, old) in before {
            guard let fresh = now[ref] else { continue }
            if old.count == 1, fresh.count == 1 {
                live[fresh[0]] = original[old[0]]
                continue
            }
            var exact = [Track: [Int]]()
            for i in old.reversed() { exact[base[i], default: []].append(i) }
            if old.count > fresh.count {
                // При одновременном удалении внешне одинаковых строк не удаляем
                // оставшуюся копию второй раз.
                for (track, ids) in exact where ids.count > 1 {
                    exact[track] = ids.filter { !retained.contains($0) } + ids.filter(retained.contains)
                }
            }
            var used = Set<Int>(), unmatched = [Int]()
            for i in fresh {
                if let match = exact[current[i]]?.popLast() {
                    used.insert(match)
                    live[i] = original[match]
                } else {
                    unmatched.append(i)
                }
            }
            let rest = old.filter { !used.contains($0) }
            if unmatched.count == rest.count {
                for (i, match) in zip(unmatched, rest) { live[i] = original[match] }
            }
        }
        return resolve(original: original, edited: edited, live: live)
    }

    private static func resolve(original: [Slot], edited: [Slot], live: [Slot]) -> PlaylistEditPlan? {
        let originalSet = Set(original), editedSet = Set(edited), liveSet = Set(live)
        let deleted = originalSet.subtracting(editedSet)
        let surviving = originalSet.intersection(editedSet).intersection(liveSet)
        let wanted = edited.filter(surviving.contains)
        // A deletion on this device must not undo an independent reorder on the other one.
        let reordered = original.filter(surviving.contains) != wanted
        let liveIndex = Dictionary(uniqueKeysWithValues: live.enumerated().map { ($0.element, $0.offset) })
        var next = wanted.makeIterator()
        let indexes = live.enumerated().compactMap { i, key -> Int? in
            if deleted.contains(key) { return nil }
            // A deliberate local reorder wins only in the surviving original tracks’ slots.
            if reordered, surviving.contains(key), let slot = next.next() { return liveIndex[slot] }
            return i
        }
        guard !indexes.elementsEqual(live.indices) else { return nil }
        return PlaylistEditPlan(indexes: indexes,
                                removedRefs: Set(live.map(\.ref)).subtracting(indexes.map { live[$0].ref }),
                                removedIndices: live.indices.filter { deleted.contains(live[$0]) })
    }
}

/// Выбор, движение и удаление относятся к вхождениям, даже при полном совпадении карточек.
struct PlaylistDraft {
    private let original: [Track]
    private var snapshot: SonarPlaylist?
    private var originalKeys: [String]?
    private(set) var rows: [PlaylistSpot]
    private(set) var selected = Set<Int>()

    init(_ tracks: [Track] = []) {
        original = tracks
        rows = tracks.enumerated().map { PlaylistSpot(index: $0.offset, track: $0.element) }
    }

    init(_ playlist: SonarPlaylist) {
        self.init(playlist.tracks)
        snapshot = playlist
        let keys = PlaylistVersion.keys(playlist)
        originalKeys = keys
        rows = playlist.tracks.indices.map { PlaylistSpot(index: $0, track: playlist.tracks[$0], itemID: keys[$0]) }
    }

    private func matches(_ live: SonarPlaylist) -> Bool {
        snapshot?.id == live.id && snapshot?.createdAt == live.createdAt
    }

    /// Исходные индексы используются только в редакторе. Допуск проверяется по свежему ID до офлайн-фильтра.
    func selection(in live: SonarPlaylist?, limit: Int?, available: (String) -> Bool) -> (queue: [PlaylistSpot], locked: Set<Int>) {
        guard snapshot != nil else {
            return (rows.filter { selected.contains($0.index) && available($0.track.ref) }, [])
        }
        guard let live, matches(live) else { return ([], []) }
        let ids = PlaylistVersion.keys(live)
        let policy = PlaylistAccess(ids: ids, limit: live.personalLimit(limit))
        let indices = Dictionary(uniqueKeysWithValues: ids.enumerated().map { ($0.element, $0.offset) })
        var queue = [PlaylistSpot](), locked = Set<Int>()
        for row in rows {
            guard let id = row.itemID, let index = indices[id], live.tracks[index].ref == row.track.ref else { continue }
            if !policy.allows(id) { locked.insert(row.index); continue }
            guard selected.contains(row.index), available(row.track.ref) else { continue }
            queue.append(PlaylistSpot(index: index, track: live.tracks[index], itemID: id))
        }
        return (queue, locked)
    }

    func merge(current live: SonarPlaylist) -> PlaylistEditPlan? {
        guard matches(live), let originalKeys else { return nil }
        let ids = PlaylistVersion.keys(live)
        guard let plan = PlaylistEditPlan.merge(base: originalKeys, draft: rows.compactMap(\.itemID), current: ids) else { return nil }
        let removed = Set(live.tracks.map(\.ref)).subtracting(plan.indexes.map { live.tracks[$0].ref })
        return PlaylistEditPlan(indexes: plan.indexes, removedRefs: removed, removedIndices: plan.removedIndices)
    }

    var chosen: [Track] { rows.compactMap { selected.contains($0.index) ? $0.track : nil } }

    mutating func toggle(_ index: Int) {
        guard rows.contains(where: { $0.index == index }) else { return }
        if !selected.insert(index).inserted { selected.remove(index) }
    }

    mutating func toggleAll() {
        selected = selected.count == rows.count ? [] : Set(rows.map(\.index))
    }

    mutating func removeSelection() {
        remove(selected)
    }

    mutating func remove(_ indices: Set<Int>) {
        rows.removeAll { indices.contains($0.index) }
        selected.subtract(indices)
    }

    mutating func move(_ index: Int, by distance: Int) -> Int {
        guard let from = rows.firstIndex(where: { $0.index == index }) else { return 0 }
        let to = from + min(max(distance, -from), rows.count - 1 - from)
        guard to != from else { return 0 }
        let item = rows.remove(at: from)
        rows.insert(item, at: to)
        return to - from
    }

    func merge(current: [Track]) -> PlaylistEditPlan? {
        PlaylistEditPlan.merge(base: original, order: rows.map(\.index), current: current)
    }
}
