import Foundation

/// Копии живут только на устройстве. Привязываем к владельцу, ID списка и
/// моменту создания, чтобы совпавший заголовок не открыл чужую историю.
struct PlaylistVersion: Codable, Equatable, Identifiable, Sendable {
    enum Kind: String, Codable, Sendable {
        case manual, beforeSync, conflict, beforeRestore
    }

    let id: UUID
    let owner: String
    let kind: Kind
    let savedAt: Int
    let list: SonarPlaylist

    init(_ playlist: SonarPlaylist, owner: String, kind: Kind, savedAt: Int) {
        self.id = UUID()
        self.owner = owner
        self.kind = kind
        self.savedAt = savedAt
        var copy = playlist
        copy.removedSlots = nil
        copy.versionKeys = Self.keys(playlist)
        list = copy
    }

    func belongs(to playlist: SonarPlaylist, owner: String) -> Bool {
        self.owner == owner && list.id == playlist.id && list.createdAt == playlist.createdAt
    }

    static func same(_ a: SonarPlaylist, _ b: SonarPlaylist) -> Bool {
        a.name == b.name && a.hidden == b.hidden && a.tracks == b.tracks && keys(a) == keys(b)
    }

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

struct PlaylistRestore: Identifiable, Sendable {
    let current: SonarPlaylist
    let target: PlaylistVersion
    let session: ListeningSession
    var id: UUID { target.id }

    @MainActor var exceedsLimit: Bool {
        guard let limit = current.personalLimit(SonarDeep.myPlaylistLimit) else { return false }
        return target.list.tracks.count > max(limit, current.tracks.count)
    }

    struct Row: Identifiable {
        let id: String
        let before: Int?
        let after: Int?
        let track: Track
        let moved: Bool
        let changed: Bool
    }

    /// Длина возрастающей подпоследовательности отделяет перестановку
    /// от простого сдвига всех следующих номеров после вставки или удаления.
    func compare() -> [Row] {
        let previous = PlaylistVersion.keys(current)
        let desired = PlaylistVersion.keys(target.list)
        var indexes: [String: Int] = [:]
        for i in previous.indices { indexes[previous[i]] = i }
        let old = desired.map { indexes[$0] }
        let stable = Set(PlaylistOrder.longestIncreasing(old.map { $0.map(Double.init) }))
        var rows = desired.indices.map { index in
            let track = target.list.tracks[index]
            let before = old[index]
            return Row(id: desired[index], before: before, after: index, track: track,
                       moved: before != nil && !stable.contains(index),
                       changed: before.map { current.tracks[$0] != track } ?? false)
        }
        let remaining = Set(desired)
        for i in previous.indices where !remaining.contains(previous[i]) {
            rows.append(Row(id: previous[i], before: i, after: nil, track: current.tracks[i], moved: false, changed: false))
        }
        return rows
    }
}
