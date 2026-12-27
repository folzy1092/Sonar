import Foundation

/// Индексы tracks принадлежат отдельным вхождениям. Положение строки
/// вычисляется в уже показанном порядке до конца текущего прохода.
enum QueuePlan {
    enum Placement { case next, album, manual }

    static func slot(_ placement: Placement, tracks: [Track], order: [Int], pos: Int, hold: Bool,
                     origin: PlaybackOrigin?, manual: Set<Int>, automatic: Set<Int>) -> Int? {
        guard order.indices.contains(pos), tracks.indices.contains(order[pos]) else { return nil }
        let first = min(order.count, pos + (hold ? 2 : 1))
        let future = order[(pos + 1)...]
        switch placement {
        case .next: return first
        case .manual:
            return future.lastIndex(where: manual.contains).map { max(first, $0 + 1) }
        case .album:
            let album = tracks[order[pos]].album?.ref ?? ""
            let fromAlbum = origin?.albumRow(order[pos]) != nil
            guard !album.isEmpty || fromAlbum else { return nil }
            var boundary = first
            for at in future.indices {
                let index = order[at]
                if manual.contains(index) { continue }
                guard !automatic.contains(index), tracks.indices.contains(index),
                      (!album.isEmpty && tracks[index].album?.ref == album) ||
                      (fromAlbum && origin?.albumRow(index) != nil) else { break }
                boundary = max(first, at + 1)
            }
            return boundary
        }
    }

    /// Детерминированный порядок совпадает с ПК. Номер копии считаем
    /// в исходных записях, независимо от последней перестановки.
    static func ranks(_ refs: [String]) -> [UInt32] {
        var seen: [String: Int] = [:]
        return refs.map { ref in
            let copy = seen[ref, default: 0]
            seen[ref] = copy + 1
            return (ref + "#" + String(copy)).utf8.reduce(UInt32(2_166_136_261)) {
                ($0 ^ UInt32($1)) &* 16_777_619
            }
        }
    }

    static func arranged(_ order: [Int], pos: Int, hold: Bool, pins: Set<Int>, refs: [String], shuffle: Bool?) -> [Int]? {
        guard order.indices.contains(pos), Set(order).count == order.count, order.allSatisfy(refs.indices.contains) else { return nil }
        let first = min(order.count, pos + (hold ? 2 : 1))
        let fixed = order[first...].filter(pins.contains)
        // Во время принятого стыка и текущий индекс, и следующий остаются
        // на своих местах вплоть до передачи. Без стыка действуют правила ПК.
        let current = order[pos]
        let anchored = hold || shuffle == nil
        let prefix = anchored ? Array(order[..<first]) : [current]
        let taken = Set(prefix + fixed)
        var rest = order.filter { !taken.contains($0) }
        if let shuffle {
            if shuffle {
                // Удалённые вхождения остаются в tracks для Undo. Их не
                // включаем в нумерацию, как и после записи снимка на диск.
                let live = order.sorted()
                let values = ranks(live.map { refs[$0] })
                let rank = Dictionary(uniqueKeysWithValues: zip(live, values))
                rest.sort { rank[$0] == rank[$1] ? $0 < $1 : (rank[$0] ?? 0) < (rank[$1] ?? 0) }
            } else {
                rest.sort()
                if !anchored {
                    let at = rest.firstIndex { $0 > current } ?? rest.count
                    rest.insert(contentsOf: prefix + fixed, at: at)
                    return rest
                }
            }
        }
        return prefix + fixed + rest
    }
}
