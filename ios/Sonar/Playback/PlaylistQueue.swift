import Foundation

/// Ключ словаря — индекс в tracks, не позиция в order. У добавленной вручную копии
/// свой queueID, даже если её добавили из того же плейлиста второй раз.
struct PlaylistQueue: Codable, Equatable, Sendable {
    struct Link: Codable, Equatable, Sendable {
        let queueID: UUID
        let playlistID: String
        let createdAt: Int
        let itemID: String
        var revision: Int
        var primary: Bool

        init(_ list: SonarPlaylist, itemID: String, primary: Bool) {
            queueID = UUID()
            playlistID = list.id
            createdAt = list.createdAt
            self.itemID = itemID
            revision = list.updatedAt
            self.primary = primary
        }
    }

    /// Запоминаем только ключи исходной выборки, не дополнительные карточки или поисковый запрос.
    struct Source: Codable, Equatable, Sendable {
        let playlistID: String
        let createdAt: Int
        let visible: Set<String>?
        var admitted: Set<String>?
        var omitted: Set<String>?
    }

    var links: [Int: Link] = [:]
    var source: Source?

    init() {}

    init?(_ list: SonarPlaylist?, visible: [PlaylistSpot], selected: [PlaylistSpot], limited: Bool) {
        guard let list, list.owner == nil, !list.isCollab, !selected.isEmpty else { return nil }
        for (index, row) in selected.enumerated() {
            guard let key = row.itemID else { return nil }
            links[index] = Link(list, itemID: key, primary: true)
        }
        source = Source(playlistID: list.id, createdAt: list.createdAt,
                        visible: visible.count == list.tracks.count ? nil : Set(visible.compactMap(\.itemID)),
                        admitted: limited ? Set(selected.compactMap(\.itemID)) : nil)
    }

    func valid(count: Int) -> Bool {
        func identifier(_ value: String) -> Bool {
            !value.isEmpty && value.utf8.count <= 512 && !value.contains("/") && !value.contains("?")
        }
        guard !links.isEmpty, links.count <= count, Set(links.values.map(\.queueID)).count == links.count,
              links.allSatisfy({ (0..<count).contains($0.key) && identifier($0.value.playlistID) && identifier($0.value.itemID) })
        else { return false }
        if let source {
            guard identifier(source.playlistID), source.visible?.allSatisfy(identifier) != false,
                  source.admitted?.allSatisfy(identifier) != false, source.omitted?.allSatisfy(identifier) != false else { return false }
        }
        return links.values.allSatisfy { !$0.primary || ($0.playlistID == source?.playlistID && $0.createdAt == source?.createdAt) }
    }

    func remapped(_ indices: [Int: Int], single: Bool = false) -> PlaylistQueue? {
        var result = PlaylistQueue()
        for (old, new) in indices {
            guard let link = links[old] else { continue }
            result.links[new] = link
        }
        guard !result.links.isEmpty else { return nil }
        if let first = result.links.values.first(where: \.primary) {
            result.source = single ? Source(playlistID: first.playlistID, createdAt: first.createdAt,
                                            visible: [first.itemID], admitted: nil) : source
        }
        return result
    }

    mutating func edited(_ slots: Set<Int>, removed: Bool) {
        guard var root = source else { return }
        var omitted = root.omitted ?? []
        for slot in slots {
            guard let link = links[slot], link.primary else { continue }
            if removed { omitted.insert(link.itemID) } else { omitted.remove(link.itemID) }
        }
        root.omitted = omitted.isEmpty ? nil : omitted
        source = root
    }

    struct Update {
        var order: [Int]
        var pos: Int
        var moved: Bool
        var finishing: Int?
        var invalidated: Bool
    }

    /// Удалённое вхождение возвращаем только в тот же список и только в доступные строки.
    /// Список в 2 000 строк индексируется один раз даже при отмене полной очистки.
    func restorable(_ slots: Set<Int>, tracks: [Track], limit: Int?,
                    playlist: (String) -> SonarPlaylist?) -> Set<Int> {
        var result = Set<Int>()
        for (id, group) in Dictionary(grouping: slots, by: { links[$0]?.playlistID }) {
            guard let id else { result.formUnion(group); continue }
            guard let list = playlist(id) else { continue }
            let keys = PlaylistVersion.keys(list)
            let allowed = list.personalLimit(limit) == PlaylistCompare.freeRows ? PlaylistCompare.freeRows : keys.count
            guard keys.count == list.tracks.count, Set(keys).count == keys.count else { continue }
            let rows = Dictionary(uniqueKeysWithValues: keys.prefix(allowed).enumerated().map { ($1, $0) })
            for slot in group {
                guard let link = links[slot], link.createdAt == list.createdAt, let row = rows[link.itemID],
                      tracks.indices.contains(slot), list.tracks[row].ref == tracks[slot].ref,
                      list.tracks[row].available else { continue }
                result.insert(slot)
            }
        }
        return result
    }

    /// Строка в исходном порядке до фильтров. Дописанный вручную дубль общей очереди не считается источником.
    func resumeRow(slot: Int, ref: String, list: SonarPlaylist, hidden: Bool, limit: Int?) -> Int? {
        guard !hidden, !list.hidden, list.owner == nil, !list.isCollab,
              let source, list.id == source.playlistID, list.createdAt == source.createdAt,
              let link = links[slot], link.primary, link.playlistID == list.id, link.createdAt == list.createdAt,
              let row = PlaylistVersion.keys(list).firstIndex(of: link.itemID), list.tracks[row].ref == ref,
              list.tracks[row].available, list.personalLimit(limit) != PlaylistCompare.freeRows || row < PlaylistCompare.freeRows
        else { return nil }
        return row
    }

    /// Переоценка не запускает транспорт. Удаляем из порядка только привязанные места.
    /// Уже зазвучавшая текущая запись может дойти до конца одного непрерывного прохода.
    mutating func refresh(tracks: inout [Track], order: [Int], pos: Int, limit: Int?,
                          continuous: Bool, shuffle: Bool, ownerChanged: Bool,
                          playlist: (String) -> SonarPlaylist?, local: (String) -> Bool) -> Update {
        var result = Update(order: order, pos: pos, moved: false, finishing: nil, invalidated: false)
        guard order.indices.contains(pos), !links.isEmpty else { return result }
        let current = order[pos]
        var lists = [String: SonarPlaylist]()
        var keys = [String: [String]]()
        var ranks = [String: [String: Int]]()
        if !ownerChanged {
            for id in Set(links.values.map(\.playlistID)) {
                guard let value = playlist(id) else { continue }
                let ids = PlaylistVersion.keys(value)
                lists[id] = value
                keys[id] = ids
                ranks[id] = Dictionary(uniqueKeysWithValues: ids.enumerated().map { ($0.element, $0.offset) })
            }
        }
        var kept = [Int]()
        for slot in order {
            guard var link = links[slot] else { kept.append(slot); continue }
            guard let list = lists[link.playlistID], list.createdAt == link.createdAt,
                  let index = ranks[link.playlistID]?[link.itemID], tracks.indices.contains(slot),
                  list.tracks[index].ref == tracks[slot].ref else {
                result.invalidated = true
                continue
            }
            if list.updatedAt != link.revision {
                link.revision = list.updatedAt
                links[slot] = link
                result.invalidated = true
            }
            if list.personalLimit(limit) == PlaylistCompare.freeRows && index >= PlaylistCompare.freeRows {
                result.invalidated = true
                guard slot == current && continuous else { continue }
                result.finishing = current
            }
            kept.append(slot)
        }

        // Новый №500 дополняет лишь исходный хвост. Позиции вручную удалённых треков
        // не восстанавливаем из всей медиатеки. В shuffle уже сыгранное не перемешивается.
        if var root = source, let list = lists[root.playlistID], list.createdAt == root.createdAt,
           let ids = keys[root.playlistID] {
            let limited = list.personalLimit(limit) == PlaylistCompare.freeRows
            let admitted = ids.indices.filter {
                (!limited || $0 < PlaylistCompare.freeRows) && root.visible?.contains(ids[$0]) != false
            }
            if let before = root.admitted,
               let last = kept.lastIndex(where: { links[$0]?.primary == true }),
               let start = kept.firstIndex(of: current), start <= last {
                let existing = Set(kept.compactMap { links[$0]?.primary == true ? links[$0]?.itemID : nil })
                let reusable = Dictionary(links.compactMap { slot, link in
                    link.primary ? (link.itemID, slot) : nil
                }, uniquingKeysWith: { a, _ in a })
                var newSlots = [Int]()
                for i in admitted where !before.contains(ids[i]) && !existing.contains(ids[i]) &&
                    root.omitted?.contains(ids[i]) != true && local(list.tracks[i].ref) {
                    if let slot = reusable[ids[i]], tracks.indices.contains(slot), tracks[slot].ref == list.tracks[i].ref {
                        links[slot]?.revision = list.updatedAt
                        newSlots.append(slot)
                    } else {
                        let slot = tracks.count
                        links[slot] = Link(list, itemID: ids[i], primary: true)
                        tracks.append(list.tracks[i])
                        newSlots.append(slot)
                    }
                }
                if !newSlots.isEmpty {
                    if shuffle { newSlots.shuffle() }
                    kept.insert(contentsOf: newSlots, at: last + 1)
                    result.invalidated = true
                }
            }
            root.admitted = limited ? Set(admitted.map { ids[$0] }) : nil
            source = root
        }
        if let same = kept.firstIndex(of: current) {
            result.pos = same
        } else {
            let available = Set(kept)
            let next = order.dropFirst(pos + 1).first(where: available.contains)
            result.pos = next.flatMap { kept.firstIndex(of: $0) } ?? max(0, kept.count - 1)
            result.moved = true
        }
        result.order = kept
        return result
    }
}
