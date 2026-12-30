import Foundation

/// Только в локальном снимке PlaylistStore. Данные операции не попадают в
/// плейлист для синка, а отмена не зависит от имени или ссылки на источник.
struct ImportReceipt: Codable, Equatable, Sendable {
    let run: UUID
    let owner: String
    let source: String
    let created: Int
    private(set) var removable: Set<String>
    private(set) var protected: Set<String> = []
    private(set) var edited = false
    // У старых квитанций нет ключей вхождений. Для них остаётся проверка по ref.
    private(set) var entries: Set<String>?

    init(run: UUID, owner: String, source: String, playlist: SonarPlaylist) {
        self.run = run
        self.owner = owner
        self.source = source
        created = playlist.createdAt
        removable = Set(playlist.tracks.map(\.ref))
        entries = Set(PlaylistItemIDs.keys(playlist))
    }

    static func ownerKey(_ owner: ListeningOwner) -> String? {
        owner == .guest ? "guest" : owner.accountKey
    }

    @MainActor static var currentOwner: String? { ownerKey(.current) }

    /// Удалённая и потом добавленная заново песня принадлежит пользователю.
    /// При перестановке защищаем обе стороны инверсии, но обычная вставка
    /// в начало списка не меняет принадлежность всех следующих строк.
    mutating func observe(_ before: SonarPlaylist, _ after: SonarPlaylist) {
        if before.name != after.name || before.hidden != after.hidden { edited = true }
        if let entries {
            let previous = PlaylistItemIDs.keys(before)
            let current = PlaylistItemIDs.keys(after)
            guard before.tracks != after.tracks || previous != current else { return }
            edited = true
            let positions = Dictionary(uniqueKeysWithValues: previous.enumerated().map { ($1, $0) })
            var unchanged = Set<String>()
            var highest = -1
            for (i, key) in current.enumerated() {
                guard let old = positions[key], entries.contains(key) else { continue }
                if old > highest, before.tracks[old] == after.tracks[i] { unchanged.insert(key) }
                highest = max(highest, old)
            }
            var lowest = previous.count
            for key in current.reversed() {
                guard let old = positions[key], entries.contains(key) else { continue }
                if old > lowest { unchanged.remove(key) }
                lowest = min(lowest, old)
            }
            self.entries = unchanged
            return
        }
        guard before.tracks != after.tracks else { return }
        edited = true
        let old = Dictionary(grouping: before.tracks.indices, by: { before.tracks[$0].ref })
        let new = Dictionary(grouping: after.tracks.indices, by: { after.tracks[$0].ref })
        var conflicts = Set<String>()
        for ref in removable {
            guard let prev = old[ref], prev.count == 1, let next = new[ref], next.count == 1,
                  before.tracks[prev[0]] == after.tracks[next[0]] else {
                conflicts.insert(ref)
                continue
            }
        }
        var highest = -1
        for track in after.tracks {
            guard let i = old[track.ref]?.first else { continue }
            if i < highest { conflicts.insert(track.ref) }
            highest = max(highest, i)
        }
        var lowest = before.tracks.count
        for track in after.tracks.reversed() {
            guard let i = old[track.ref]?.last else { continue }
            if i > lowest { conflicts.insert(track.ref) }
            lowest = min(lowest, i)
        }
        protected.formUnion(removable.intersection(conflicts))
        removable.subtract(conflicts)
    }
}

struct ImportUndo: Equatable, Sendable {
    let receipt: ImportReceipt
    let playlist: SonarPlaylist

    var retainedIndices: [Int] {
        let keys = PlaylistItemIDs.keys(playlist)
        return playlist.tracks.indices.filter { i in
            if let entries = receipt.entries { return !entries.contains(keys[i]) }
            return !receipt.removable.contains(playlist.tracks[i].ref)
        }
    }
    var conflicts: [Track] {
        if receipt.entries != nil { return retained.filter { receipt.removable.contains($0.ref) } }
        return playlist.tracks.filter { receipt.protected.contains($0.ref) }
    }
    var retained: [Track] { retainedIndices.map { playlist.tracks[$0] } }
    var deletePlaylist: Bool { !receipt.edited && retained.isEmpty }
}
