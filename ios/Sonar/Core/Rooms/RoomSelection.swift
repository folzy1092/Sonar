import Foundation

/// Карточка существует только в памяти и только для одного подтверждённого выхода.
/// Сведения об участниках, времени и предложениях ей не нужны.
struct RoomSelection {
    struct Access: Equatable {
        let username: String
        var session: Int
        var server, privacy, visibility, offline: UInt64
    }

    struct Song: Equatable {
        let ref, title, artist: String
        init(_ track: Track) {
            ref = track.ref
            title = track.title
            artist = track.artist
        }
    }

    struct Preview: Identifiable {
        let id = UUID()
        let songs: [Song]
        let changed: Bool
    }

    static func visible(room: String, playing: String) -> Bool {
        let permitted = ["friends", "everyone"]
        return permitted.contains(room) && permitted.contains(playing)
    }

    private struct Pending {
        let revision: Int
        let entries: [String: String]
    }

    private let access: Access?
    private let roomID: String?
    private var pending: Pending?
    private var preview: Preview?

    init(roomID: String? = nil, access: Access? = nil) {
        self.roomID = roomID
        self.access = access
    }

    func shown(_ current: Access?) -> Preview? {
        access != nil && access == current ? preview : nil
    }

    func stale(_ snapshot: Room) -> Bool {
        guard let pending, snapshot.id == roomID else { return false }
        return snapshot.rev <= pending.revision
    }

    mutating func leaving(_ before: Room?, current: Access?) {
        guard let access, access == current, let before, before.id == roomID, !before.closed,
              before.isMember(access.username) else { self = .init(); return }
        var entries: [String: String] = [:]
        for row in before.queue {
            guard let id = row.entryID, !id.isEmpty, RoomSeed.catalogRef(row.ref) else { continue }
            guard entries.updateValue(row.ref, forKey: id) == nil else { self = .init(); return }
        }
        pending = Pending(revision: before.rev, entries: entries)
    }

    /// Старый снимок не подтверждает выход. После исключения без явной просьбы ничего не предлагаем.
    mutating func finish(_ final: Room, requested: Bool, cards: [String: Track], current: Access?) {
        guard final.id == roomID, let pending, final.rev > pending.revision else { return }
        guard let access, access == current, final.isMember(access.username) ? final.closed : requested else {
            self = .init()
            return
        }
        self.pending = nil
        var seen = Set<String>()
        let songs = final.queue.compactMap { row -> Song? in
            guard let id = row.entryID, pending.entries[id] == row.ref, seen.insert(row.ref).inserted,
                  let track = Self.eligible(row.ref, cards: cards) else { return nil }
            return Song(track)
        }
        guard !songs.isEmpty else { self = .init(); return }
        preview = Preview(songs: songs, changed: false)
    }

    private static func eligible(_ ref: String, cards: [String: Track]) -> Track? {
        guard let card = cards[ref], card.ref == ref, RoomSeed.shareable(card),
              !card.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return card
    }

    mutating func reviewed(_ id: UUID, cards: [String: Track], current: Access?) -> [Track]? {
        guard let shown = shown(current), shown.id == id else { return nil }
        let tracks = shown.songs.compactMap { Self.eligible($0.ref, cards: cards) }
        guard !tracks.isEmpty else { self = .init(); return nil }
        let songs = tracks.map(Song.init)
        guard shown.songs == songs else {
            preview = Preview(songs: songs, changed: true)
            return nil
        }
        return tracks
    }
}
