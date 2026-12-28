import Foundation

enum PlaylistAccess {
    static let freeRows = 500
}

/// Идентификаторы из PlaylistItemIDs.keys до фильтрации. Действие относится только к этой версии списка.
struct PlaylistAccess: Sendable {
    static func fits(_ count: Int, limit: Int?) -> Bool {
        limit.map { count <= $0 } ?? true
    }

    let remaining: Int?
    private let playable: Set<String>?

    init(ids: [String], limit: Int?) {
        remaining = limit.map { max(0, $0 - ids.count) }
        // Для прежних списков Deep свыше 2000, как на сервере, ограничено только добавление.
        playable = limit == PlaylistAccess.freeRows && ids.count > PlaylistAccess.freeRows ? Set(ids.prefix(PlaylistAccess.freeRows)) : nil
    }

    func allows(_ id: String) -> Bool { playable?.contains(id) ?? true }
}

extension SonarPlaylist {
    func personalLimit(_ limit: Int?) -> Int? {
        owner == nil && !isCollab ? limit : nil
    }

    func allowedIndices(limit: Int?) -> Set<Int>? {
        guard personalLimit(limit) == PlaylistAccess.freeRows, tracks.count > PlaylistAccess.freeRows else { return nil }
        let keys = PlaylistItemIDs.keys(self)
        let policy = PlaylistAccess(ids: keys, limit: limit)
        return Set(keys.indices.filter { policy.allows(keys[$0]) })
    }
}

/// Меню и жест помнят место в исходной коллекции, а не позицию на экране.
struct PlaylistOccurrence: Sendable {
    let playlistID: String
    let createdAt: Int
    let itemID: String
    let ref: String
    let session: ListeningSession

    init?(_ playlist: SonarPlaylist?, _ spot: PlaylistSpot, session: ListeningSession) {
        guard let playlist, let key = spot.itemID else { return nil }
        playlistID = playlist.id
        createdAt = playlist.createdAt
        itemID = key
        ref = spot.track.ref
        self.session = session
    }

    @MainActor
    func resolve(in store: PlaylistStore, limit: Int?, available: (String) -> Bool) -> PlaylistSpot? {
        guard session == .current, let list = store.playlist(playlistID), list.createdAt == createdAt else { return nil }
        let keys = PlaylistItemIDs.keys(list)
        guard let index = keys.firstIndex(of: itemID), list.tracks[index].ref == ref,
              PlaylistAccess(ids: keys, limit: list.personalLimit(limit)).allows(itemID),
              available(ref) else { return nil }
        return PlaylistSpot(index: index, track: list.tracks[index], itemID: itemID)
    }
}
