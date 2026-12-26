import Foundation

/// У каждого вхождения свой номер в сохранённом списке, до поиска и фильтра офлайна.
@MainActor
struct PlaylistRows {
    private let original: [Track]
    let visible: [PlaylistSpot]

    init(_ tracks: [Track], where included: (Track) -> Bool) {
        original = tracks
        visible = tracks.enumerated().compactMap { index, track in
            included(track) ? PlaylistSpot(index: index, track: track) : nil
        }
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
