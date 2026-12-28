import Foundation

/// Состав исходного списка при открытии сборщика, включая идентичность повторов.
struct SetSource: Equatable, Sendable {
    let key: String
    let rows: [Row]

    init(key: String, tracks: [Track], itemIds: [String]? = nil) {
        self.key = key
        rows = tracks.prefix(SetBuilder.maxTracks).enumerated().map { index, track in
            Row(track, itemId: itemIds.flatMap { $0.indices.contains(index) ? $0[index] : nil })
        }
    }
    struct Row: Equatable, Sendable {
        let itemId: String?
        let ref: String
        let title: String
        let artist: String
        let durationMs: Int
        let available: Bool

        init(_ track: Track, itemId: String? = nil) {
            self.itemId = itemId
            ref = track.ref
            title = track.title
            artist = track.artist
            durationMs = track.durationMs
            available = track.available
        }
    }

}
