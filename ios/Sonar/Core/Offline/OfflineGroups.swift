import Foundation

// Android — core/offline/OfflineGroups.kt, менять в обоих местах (только комментарий, код не менялся).
// Альбомы и исполнители в офлайне (`docs/OFFLINE.md` §6.3): не каталог сервисов, а группы из того, что играет без
// сети. Порт ПК `windows/src/lib/offline-groups.ts` — **менять в обоих местах** (ключи, порядок, адрес группы,
// тесты `OfflineGroupsTests` и `offline-groups.test.ts`). Ключ — по именам в нижнем регистре: один и тот же
// альбом из SoundCloud и Яндекса — одна группа.

enum OfflineGroupKind: String, Sendable {
    case album
    case artist
}

struct OfflineGroup: Sendable, Identifiable, Equatable {
    var kind: OfflineGroupKind
    var key: String
    var title: String
    /// Альбом — исполнитель; исполнитель — пусто.
    var subtitle: String
    var cover: String?
    var tracks: [Track]

    var id: String { OfflineGroups.id(kind, key) }
}

enum OfflineGroups {
    private static let idPrefix = "offline:"

    private nonisolated static func norm(_ s: String) -> String {
        s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    /// Главный исполнитель трека: первый из `artists`, иначе строка `artist`.
    private nonisolated static func mainArtist(_ t: Track) -> String {
        (t.artists.first?.name ?? t.artist).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Исполнители трека по имени (без пустых и повторов).
    private nonisolated static func trackArtists(_ t: Track) -> [(name: String, avatar: String?)] {
        let list: [(name: String, avatar: String?)] = t.artists.isEmpty
            ? [(t.artist.trimmingCharacters(in: .whitespacesAndNewlines), nil)]
            : t.artists.map { ($0.name.trimmingCharacters(in: .whitespacesAndNewlines), $0.avatarURL) }
        var seen = Set<String>()
        return list.filter { !$0.name.isEmpty && seen.insert(norm($0.name)).inserted }
    }

    private struct Key {
        var key: String
        var title: String
        var subtitle: String
        var cover: String?
    }

    /// Больше треков — выше; поровну — по названию (русская сортировка), дальше — порядок появления.
    private nonisolated static func collect(_ kind: OfflineGroupKind, _ tracks: [Track], keysOf: (Track) -> [Key]) -> [OfflineGroup] {
        var groups: [String: OfflineGroup] = [:]
        var order: [String] = []
        for track in tracks {
            for g in keysOf(track) {
                if var prev = groups[g.key] {
                    prev.cover = prev.cover ?? g.cover
                    prev.tracks.append(track)
                    groups[g.key] = prev
                } else {
                    order.append(g.key)
                    groups[g.key] = OfflineGroup(kind: kind, key: g.key, title: g.title, subtitle: g.subtitle,
                                                 cover: g.cover, tracks: [track])
                }
            }
        }
        let ru = Locale(identifier: "ru")
        return order.enumerated()
            .compactMap { index, key in groups[key].map { (index: index, group: $0) } }
            .sorted { a, b in
                if a.group.tracks.count != b.group.tracks.count { return a.group.tracks.count > b.group.tracks.count }
                let byTitle = a.group.title.compare(b.group.title, options: [], range: nil, locale: ru)
                return byTitle == .orderedSame ? a.index < b.index : byTitle == .orderedAscending
            }
            .map { $0.group }
    }

    /// Альбомы, у которых есть хоть один доступный трек. Трек без альбома ни в какой не попадает.
    nonisolated static func albums(_ tracks: [Track]) -> [OfflineGroup] {
        collect(.album, tracks) { t in
            let title = (t.album?.title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if title.isEmpty { return [] }
            let artist = mainArtist(t)
            return [Key(key: "\(norm(artist))|\(norm(title))", title: title, subtitle: artist, cover: t.coverURL)]
        }
    }

    /// Исполнители доступных треков (у фита — у каждого свой). Картинка — аватар, иначе обложка трека.
    nonisolated static func artists(_ tracks: [Track]) -> [OfflineGroup] {
        collect(.artist, tracks) { t in
            trackArtists(t).map { Key(key: norm($0.name), title: $0.name, subtitle: "", cover: $0.avatar ?? t.coverURL) }
        }
    }

    /// Адрес группы: `offline:album:<ключ>`.
    nonisolated static func id(_ kind: OfflineGroupKind, _ key: String) -> String {
        "\(idPrefix)\(kind.rawValue):\(key)"
    }

    /// Обратно из адреса; чужой адрес — nil.
    nonisolated static func parse(_ id: String) -> (kind: OfflineGroupKind, key: String)? {
        guard id.hasPrefix(idPrefix) else { return nil }
        let rest = id.dropFirst(idPrefix.count)
        guard let colon = rest.firstIndex(of: ":"), let kind = OfflineGroupKind(rawValue: String(rest[..<colon])) else { return nil }
        return (kind, String(rest[rest.index(after: colon)...]))
    }

    /// Группа по адресу среди доступных треков; её больше нет (трек вытеснен из кэша) — nil.
    nonisolated static func find(_ tracks: [Track], id: String) -> OfflineGroup? {
        guard let parsed = parse(id) else { return nil }
        let groups = parsed.kind == .album ? albums(tracks) : artists(tracks)
        return groups.first { $0.key == parsed.key }
    }
}
