import Foundation

/// У каждого вхождения свой номер в сохранённом списке, до поиска и фильтра офлайна.
@MainActor
struct PlaylistRows {
    private let original: [Track]
    let visible: [PlaylistSpot]

    let playable: [Track]
    private let positions: [Int: Int]

    init(_ tracks: [Track], allowed: Set<Int>? = nil, where included: (Track) -> Bool) {
        original = tracks
        var shown: [PlaylistSpot] = []
        var queue: [Track] = []
        var indices: [Int: Int] = [:]
        for (index, track) in tracks.enumerated() where included(track) {
            shown.append(PlaylistSpot(index: index, track: track))
            if allowed?.contains(index) != false {
                indices[index] = queue.count
                queue.append(track)
            }
        }
        visible = shown
        playable = queue
        positions = indices
    }

    func position(of spot: PlaylistSpot) -> Int? {
        guard let i = positions[spot.index], playable[i] == spot.track else { return nil }
        return i
    }

    /// Меню может пережить приход синка. Даже соседние одинаковые ref нельзя
    /// отличить по одному месту, если список уже изменился.
    func remove(_ spot: PlaylistSpot, from id: String, in store: PlaylistStore,
                stillCurrent: @escaping @MainActor () -> Bool) -> (@MainActor () -> Int)? {
        guard stillCurrent(), store.playlist(id)?.tracks == original, visible.contains(spot) else { return nil }
        let removed = store.removeAt([spot], from: id)
        guard !removed.isEmpty, let after = store.playlist(id)?.tracks else { return nil }
        return {
            guard stillCurrent(), store.playlist(id)?.tracks == after else { return 0 }
            return store.restore(removed, to: id)
        }
    }
}
