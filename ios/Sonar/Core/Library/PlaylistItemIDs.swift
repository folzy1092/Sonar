import Foundation

/// Стабильные идентификаторы вхождений для очереди, синхронизации и отмены правок.
enum PlaylistItemIDs {
    /// Для списка без синка это ключи, которые назначит первый снимок.
    static func keys(_ playlist: SonarPlaylist) -> [String] {
        if let keys = playlist.versionKeys, keys.count == playlist.tracks.count,
           Set(keys).count == keys.count, !keys.contains("") { return keys }
        var counts: [String: Int] = [:]
        return playlist.tracks.map { track in
            counts[track.ref, default: 0] += 1
            let n = counts[track.ref] ?? 1
            let base = PlaylistOrder.itemId(playlist: playlist.id, ref: track.ref)
            return n == 1 ? base : base + "_r" + String(n)
        }
    }

    /// У редактора есть точное соответствие мест. При добавлении и замене
    /// карточек сохраняем порядок вхождений каждого ref и не берём занятые ID.
    static func editing(_ old: SonarPlaylist, tracks: [Track], removing: [Int]?, order: [Int]?,
                        restoring: [Int: String] = [:]) -> [String] {
        let prior = keys(old)
        if let removing {
            let gone = Set(removing)
            let kept = order ?? prior.indices.filter { !gone.contains($0) }
            if kept.count == tracks.count, kept.allSatisfy(prior.indices.contains) { return kept.map { prior[$0] } }
        }
        var pool: [String: [String]] = [:]
        for index in prior.indices.reversed() { pool[old.tracks[index].ref, default: []].append(prior[index]) }
        var used = Set(prior).union(restoring.values)
        var counts: [String: Int] = [:]
        return tracks.enumerated().map { index, track in
            if let key = restoring[index] { return key }
            if let key = pool[track.ref]?.popLast() { return key }
            let base = PlaylistOrder.itemId(playlist: old.id, ref: track.ref)
            if used.insert(base).inserted { return base }
            var n = counts[base] ?? 2
            while !used.insert(base + "_r" + String(n)).inserted { n += 1 }
            counts[base] = n + 1
            return base + "_r" + String(n)
        }
    }
}
