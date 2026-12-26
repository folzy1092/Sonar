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

    init(run: UUID, owner: String, source: String, playlist: SonarPlaylist) {
        self.run = run
        self.owner = owner
        self.source = source
        created = playlist.createdAt
        removable = Set(playlist.tracks.map(\.ref))
    }

    @MainActor static var currentOwner: String? {
        let owner = ListeningOwner.current
        return owner == .guest ? "guest" : owner.accountKey
    }

    /// Удалённая и потом добавленная заново песня принадлежит пользователю.
    /// При перестановке защищаем обе стороны инверсии, но обычная вставка
    /// в начало списка не меняет принадлежность всех следующих строк.
    mutating func observe(_ before: SonarPlaylist, _ after: SonarPlaylist) {
        if before.name != after.name || before.hidden != after.hidden { edited = true }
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

    var conflicts: [Track] { playlist.tracks.filter { receipt.protected.contains($0.ref) } }
    var retained: [Track] { playlist.tracks.filter { !receipt.removable.contains($0.ref) } }
    var deletePlaylist: Bool { !receipt.edited && retained.isEmpty }
}
