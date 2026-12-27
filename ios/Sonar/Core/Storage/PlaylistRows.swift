import Foundation

extension PlaylistSpot {
    /// Удаление соседа меняет индекс, но не точку прокрутки и не выбранную копию.
    enum Anchor: Hashable, Sendable {
        case item(String)
        case position(Int, Track)
    }

    var anchor: Anchor { itemID.map(Anchor.item) ?? .position(index, track) }
}

/// У каждого вхождения свой номер в сохранённом списке, до поиска и фильтра офлайна.
@MainActor
struct PlaylistRows {
    private let original: [Track]
    private let snapshot: SonarPlaylist?
    private let keys: [String]?
    let visible: [PlaylistSpot]

    let playable: [Track]
    private let positions: [PlaylistSpot.Anchor: Int]

    init(_ tracks: [Track], allowed: Set<Int>? = nil, playlist: SonarPlaylist? = nil, where included: (Track) -> Bool) {
        original = tracks
        snapshot = playlist
        let ids = playlist.map(PlaylistVersion.keys)
        keys = ids
        var shown: [PlaylistSpot] = []
        var queue: [Track] = []
        var indices: [PlaylistSpot.Anchor: Int] = [:]
        for (index, track) in tracks.enumerated() where included(track) {
            let key = ids.flatMap { $0.indices.contains(index) ? $0[index] : nil }
            let spot = PlaylistSpot(index: index, track: track, itemID: key)
            shown.append(spot)
            if allowed?.contains(index) != false, playlist == nil || key != nil {
                indices[spot.anchor] = queue.count
                queue.append(track)
            }
        }
        visible = shown
        playable = queue
        positions = indices
    }

    func provenance(limited: Bool) -> PlaylistQueue? {
        guard snapshot != nil else { return nil }
        return PlaylistQueue(snapshot, visible: visible, selected: visible.filter { position(of: $0) != nil }, limited: limited)
    }

    func position(of spot: PlaylistSpot) -> Int? {
        guard let i = positions[spot.anchor], playable[i].ref == spot.track.ref else { return nil }
        return i
    }

    /// Меню может пережить приход синка. Даже соседние одинаковые ref нельзя
    /// отличить по одному месту, если список уже изменился.
    func remove(_ spot: PlaylistSpot, from id: String, in store: PlaylistStore,
                stillCurrent: @escaping @MainActor () -> Bool) -> (@MainActor () -> Int)? {
        guard stillCurrent(), let current = store.playlist(id), current.tracks == original,
              snapshot == nil || (snapshot?.id == id && snapshot?.createdAt == current.createdAt && keys == PlaylistVersion.keys(current)),
              visible.contains(spot) else { return nil }
        let removed = store.removeAt([spot], from: id)
        guard !removed.isEmpty, let after = store.playlist(id) else { return nil }
        return {
            guard stillCurrent(), let current = store.playlist(id), after.createdAt == current.createdAt,
                  after.tracks == current.tracks, PlaylistVersion.keys(after) == PlaylistVersion.keys(current) else { return 0 }
            return store.restore(removed, to: id)
        }
    }
}
