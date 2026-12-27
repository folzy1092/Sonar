import Foundation

// Свои плейлисты Sonar в синке (API.md §6): `playlist` `pl_…` {name, hidden, source_ref, created_at, updated_at} и
// `playlist_item` <id элемента> {playlist_id, ref, position, added_at, track}. На ПК это строки SQLite с дробной
// `position`; на телефоне — `PlaylistStore` со списком треков, без id элементов. Id и позиции телефон берёт из
// журнала синка (что пришло или ушло раньше), новым — придумывает: id из плейлиста и ref, позицию между соседями.

/// Порядок элементов через дробную `position`, как на ПК (`add_to_playlist`, `reorder_playlist`): известные позиции
/// по возможности не меняются — остаётся самая длинная возрастающая цепочка, остальные встают между её звеньями.
/// Тогда перенос одного трека на телефоне — одна строка в синке, а не весь плейлист.
enum PlaylistOrder {
    /// Позиции для списка, где `known[i]` — прошлая позиция i-го трека (nil — новый). Строго возрастают.
    static func positions(_ known: [Double?]) -> [Double] {
        let n = known.count
        guard n > 0 else { return [] }
        let anchors = longestIncreasing(known)
        var out = [Double](repeating: 0, count: n)
        for i in anchors { out[i] = known[i] ?? 0 }
        var bounds: [Int?] = [nil]
        bounds += anchors.map { Optional($0) }
        bounds.append(nil)
        for b in 0 ..< bounds.count - 1 {
            let lower = bounds[b], upper = bounds[b + 1]
            let start = (lower ?? -1) + 1, end = upper ?? n
            guard start < end else { continue }
            switch (lower, upper) {
            case let (l?, u?):
                let lo = out[l], hi = out[u], span = Double(u - l)
                for i in start ..< end { out[i] = lo + (hi - lo) * Double(i - l) / span }
            case let (nil, u?):
                for i in start ..< end { out[i] = out[u] - Double(u - i) }
            case let (l?, nil):
                for i in start ..< end { out[i] = out[l] + Double(i - l) }
            case (nil, nil):
                for i in start ..< end { out[i] = Double(i) }
            }
        }
        // промежуток кончился (сотни переносов в одно место) — чуть выше соседа
        for i in 1 ..< n where out[i] <= out[i - 1] { out[i] = out[i - 1].nextUp }
        return out
    }

    /// Индексы самой длинной строго возрастающей подпоследовательности известных значений.
    static func longestIncreasing(_ values: [Double?]) -> [Int] {
        var tails: [Int] = []
        var prev = [Int](repeating: -1, count: values.count)
        for (i, v) in values.enumerated() {
            guard let v else { continue }
            var lo = 0, hi = tails.count
            while lo < hi {
                let mid = (lo + hi) / 2
                if values[tails[mid]]! < v { lo = mid + 1 } else { hi = mid }
            }
            if lo > 0 { prev[i] = tails[lo - 1] }
            if lo == tails.count { tails.append(i) } else { tails[lo] = i }
        }
        var out: [Int] = []
        var k = tails.last ?? -1
        while k >= 0 {
            out.append(k)
            k = prev[k]
        }
        return out.reversed()
    }

    /// Число в JSON так, чтобы оно пережило запись журнала в файл: целое — `.int` (JSONDecoder прочтёт `1.0` как 1).
    static func json(_ value: Double) -> JSONValue {
        value.rounded() == value && abs(value) < 9e15 ? .int(Int(value)) : .double(value)
    }

    /// Id элемента, добавленного на телефоне: один и тот же для пары (плейлист, трек), чтобы повторный снимок
    /// не плодил новых строк. FNV-1a, 64 бита — `hashValue` Swift от запуска к запуску другой.
    static func itemId(playlist: String, ref: String) -> String {
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in "\(playlist)|\(ref)".utf8 {
            hash ^= UInt64(byte)
            hash = hash &* 0x0000_0100_0000_01b3
        }
        return "pi_" + String(hash, radix: 16)
    }
}

/// `playlist` и `playlist_item` ↔ `PlaylistStore`. Пришедшее не применяется по одному: `apply` только помечает
/// плейлист, а `finishApply` пересобирает помеченные из журнала разом (элемент может прийти раньше своего
/// плейлиста — он ждёт в журнале «чужим»). Дубль трека в одном плейлисте ПК телефон показывает один раз,
/// лишний элемент остаётся «чужим» и с ПК не удаляется.
@MainActor
final class PlaylistSyncAdapter: SyncAdapter {
    let types: Set<String> = ["playlist", "playlist_item"]
    private let store: PlaylistStore
    private let now: () -> Int64
    /// Файл плейлистов не разобрался — пустой список не правда, снимок не снимаем.
    var canScan: Bool { !store.degraded }
    private var dirty: Set<String> = []
    private var competing: [SyncKey: JSONValue] = [:]
    private var conflictIDs: Set<String> = []
    private(set) var failedApply = false

    func conflicting(_ change: SyncChange, journal: SyncJournal) {
        let key = SyncKey(change.type, change.key)
        let id = change.type == "playlist" ? change.key :
            (change.value["playlist_id"].string ?? journal.value(key)?["playlist_id"].string)
        guard let id, store.playlist(id) != nil else { return }
        conflictIDs.insert(id)
        competing[key] = change.value
    }
    /// Карточки треков в формате синка: снимок снимается на каждую правку, а кодировать 400 треков каждый раз дорого.
    private var cards: [Track: JSONValue] = [:]

    init(store: PlaylistStore, now: @escaping () -> Int64) {
        self.store = store
        self.now = now
    }

    private struct Item {
        let key: String
        let value: JSONValue
        let foreign: Bool
        let ref: String
        let original: Bool
        let repeated: Bool
        var position: Double { value["position"].number ?? 0 }

        init(key: String, value: JSONValue, foreign: Bool, ref: String, playlist: String) {
            self.key = key
            self.value = value
            self.foreign = foreign
            self.ref = ref
            let base = PlaylistOrder.itemId(playlist: playlist, ref: ref)
            original = key == base
            // Только наш префикс и десятичный номер от двух, без нулей слева.
            let prefix = base + "_r"
            let number = key.utf8.dropFirst(prefix.utf8.count)
            repeated = key.hasPrefix(prefix) && !number.isEmpty && number.first != 48
                && !(number.count == 1 && number.first == 49) && number.allSatisfy { (48...57).contains($0) }
        }
    }

    /// До первого обмена пользователь мог поменять местами две одинаковые
    /// карточки или удалить любую из них. Сохраняем присвоенные редактором ID.
    private static func newOrRemoved(_ key: String, track: Track, list: String, journal: SyncJournal) -> Bool {
        if let value = journal.value("playlist_item", key) { return value.isNull }
        let item = Item(key: key, value: .null, foreign: false, ref: track.ref, playlist: list)
        return item.original || item.repeated
    }

    /// Произвольные дубли с ПК по-прежнему не присваиваем. У намеренных повторов
    /// свои ключи, они могут прийти раньше первого вхождения и пережить его удаление.
    private static func visible(_ items: [Item]) -> [Item] {
        let sorted = items.sorted {
            ($0.position, $0.value["added_at"].int64 ?? 0, $0.key) < ($1.position, $1.value["added_at"].int64 ?? 0, $1.key)
        }
        var primary: [String: Item] = [:]
        for item in sorted where !item.repeated {
            if let old = primary[item.ref] {
                if item.foreign != old.foreign {
                    if item.foreign { continue }
                } else if old.original || !item.original { continue }
            }
            primary[item.ref] = item
        }
        return sorted.filter { $0.repeated || primary[$0.ref]?.key == $0.key }
    }

    /// В A, A, Б одинаковые карточки не подскажут, какую A убрали. Номера
    /// применимы только к тому же составу журнала, включая все промежуточные удаления.
    private func surviving(_ playlist: SonarPlaylist, in known: [Item]) -> [Item]? {
        guard let steps = playlist.removedSlots else { return nil }
        func matches(_ rows: [Item]) -> Bool {
            rows.count == playlist.tracks.count &&
                zip(rows, playlist.tracks).allSatisfy { $0.ref == $1.ref && $0.value["track"] == card($1) }
        }
        // Уже применённую перестановку не повторяем. Возможны несколько правок той же длины.
        if matches(known) { return known }
        var indexes = Array(playlist.tracks.indices)
        var count = indexes.count
        for step in steps.reversed() {
            guard step.beforeCount <= known.count, step.beforeCount >= count,
                  step.beforeCount - count == step.indices.count, !step.indices.isEmpty || step.order != nil else { return nil }
            let previous = 0..<step.beforeCount
            let gone = Set(step.indices)
            guard gone.count == step.indices.count, step.indices == step.indices.sorted(),
                  step.indices.allSatisfy(previous.contains) else { return nil }
            let order = step.order ?? previous.filter { !gone.contains($0) }
            guard order.count == count, Set(order).union(gone) == Set(previous) else { return nil }
            indexes = indexes.map { order[$0] }
            count = step.beforeCount
            if count == known.count {
                let rows = indexes.map { known[$0] }
                if matches(rows) { return rows }
            }
        }
        return nil
    }

    private func previous(_ playlist: SonarPlaylist, in known: [Item]) -> [Item?] {
        let tracks = playlist.tracks
        if let keys = playlist.versionKeys, keys.count == tracks.count, Set(keys).count == keys.count {
            let byID = Dictionary(uniqueKeysWithValues: known.map { ($0.key, $0) })
            return tracks.indices.map { i in
                guard let item = byID[keys[i]], item.ref == tracks[i].ref else { return nil }
                return item
            }
        }
        // Удаление из A, Б, A первого A должно оставить Б и вторую A. У соседних
        // повторов могут различаться подписи, поэтому сравниваем ещё и карточки.
        if tracks.count <= known.count && !known.contains(where: { $0.foreign }) {
            if let rows = surviving(playlist, in: known) { return rows.map { Optional($0) } }
        }
        if tracks.count < known.count && !known.contains(where: { $0.foreign }) {
            var cursor = 0
            var keep: [Item?] = []
            for track in tracks {
                while cursor < known.count {
                    let item = known[cursor]
                    cursor += 1
                    guard item.ref == track.ref, item.value["track"] == card(track) else { continue }
                    keep.append(item)
                    break
                }
            }
            if keep.count == tracks.count { return keep }
        }
        var byRef: [String: [Item]] = [:]
        for item in known.reversed() where item.foreign { byRef[item.ref, default: []].append(item) }
        for item in known.reversed() where !item.foreign { byRef[item.ref, default: []].append(item) }
        return tracks.map { byRef[$0.ref]?.popLast() }
    }

    /// Живые элементы журнала по плейлистам.
    private static func items(_ journal: SyncJournal) -> [String: [Item]] {
        var out: [String: [Item]] = [:]
        for (key, row) in journal.rows where key.type == "playlist_item" && !row.value.isNull {
            guard let playlist = row.value["playlist_id"].string, let ref = row.value["ref"].string else { continue }
            out[playlist, default: []].append(Item(key: key.key, value: row.value, foreign: row.foreign, ref: ref, playlist: playlist))
        }
        return out
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        let items = Self.items(journal)
        var out: [SyncKey: JSONValue] = [:]
        for playlist in store.playlists {
            out[SyncKey("playlist", playlist.id)] = .object([
                "name": .string(playlist.name),
                "hidden": .bool(playlist.hidden),
                "source_ref": playlist.sourceRef.map { JSONValue.string($0) } ?? .null,
                "created_at": .int(playlist.createdAt),
                "updated_at": .int(playlist.updatedAt),
                // состав совместного плейлиста ведёт сервер, но в снимке журнала он нужен: иначе следующий пересбор
                // по одному `playlist_item` возьмёт строку без него и плейлист «станет обычным» (ревью этапа 5)
                "owner": playlist.owner.map { JSONValue.object(["username": .string($0)]) } ?? .null,
                "collaborators": .array((playlist.collaborators ?? []).map { .object(["username": .string($0)]) }),
            ])
            let known = previous(playlist, in: Self.visible(items[playlist.id] ?? []))
            let positions = PlaylistOrder.positions(known.map { $0?.position })
            var nextNumber: [String: Int] = [:]
            for (index, track) in playlist.tracks.enumerated() {
                let position = positions[index]
                let prev = known[index]
                let id: String
                var number = nextNumber[track.ref] ?? 1
                if let prev {
                    id = prev.key
                } else if let keys = playlist.versionKeys, keys.count == playlist.tracks.count,
                          Self.newOrRemoved(keys[index], track: track, list: playlist.id, journal: journal) {
                    // При восстановлении копии оживляем именно её прежний ключ.
                    id = keys[index]
                } else {
                    let base = PlaylistOrder.itemId(playlist: playlist.id, ref: track.ref)
                    if number == 1 {
                        id = base
                    } else {
                        // Не занимать номера ранее удалённых или ещё не принятых повторов.
                        while journal.value("playlist_item", base + "_r" + String(number)) != nil { number += 1 }
                        id = base + "_r" + String(number)
                        number += 1
                    }
                }
                nextNumber[track.ref] = max(2, number)
                let at = prev?.value["added_at"].int64 ?? journal.value("playlist_item", id)?["added_at"].int64 ?? now()
                out[SyncKey("playlist_item", id)] = .object([
                    "playlist_id": .string(playlist.id),
                    "ref": .string(track.ref),
                    "position": PlaylistOrder.json(position),
                    "added_at": .int(Int(at)),
                    "track": card(track),
                ])
            }
        }
        return out
    }

    private func card(_ track: Track) -> JSONValue {
        if let hit = cards[track] { return hit }
        if cards.count > 20000 { cards.removeAll() }
        let value = JSONValue.encode(track)
        cards[track] = value
        return value
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        switch change.type {
        case "playlist":
            dirty.insert(change.key)
        default:
            if let playlist = change.value["playlist_id"].string {
                dirty.insert(playlist)
            } else {
                // удалённый элемент: в журнале уже `.null`, из какого он плейлиста — не узнать. Пересобрать все —
                // безвредно (снимок уже в журнале), запись файла всё равно одна
                dirty.formUnion(store.playlists.map(\.id))
            }
        }
        return false // применится в `finishApply`
    }

    func finishApply(journal: SyncJournal) -> Set<SyncKey> {
        failedApply = false
        guard !dirty.isEmpty || !competing.isEmpty else { return [] }
        defer {
            dirty.removeAll()
            competing.removeAll()
            conflictIDs.removeAll()
        }
        var conflicts: [SonarPlaylist] = []
        if !competing.isEmpty {
            var other = journal
            for (key, value) in competing { other.store(key, value: value, foreign: false, now: now()) }
            conflicts = materialize(conflictIDs, journal: other).upsert
        }
        let changes = materialize(dirty, journal: journal)
        guard store.applySynced(upsert: changes.upsert, remove: changes.remove, conflicts: conflicts) else {
            failedApply = true
            return []
        }
        return changes.adopted
    }

    private func materialize(_ ids: Set<String>, journal: SyncJournal)
        -> (upsert: [SonarPlaylist], remove: Set<String>, adopted: Set<SyncKey>) {
        guard !ids.isEmpty else { return ([], [], []) }
        let items = Self.items(journal)
        var upsert: [SonarPlaylist] = []
        var remove: Set<String> = []
        var adopted: Set<SyncKey> = []
        for id in ids.sorted() {
            let key = SyncKey("playlist", id)
            guard let value = journal.value(key) else {
                // элементы есть, а самого плейлиста ещё нет — ждём его, элементы остаются «чужими»
                continue
            }
            adopted.insert(key)
            if value.isNull {
                if store.playlist(id) != nil { remove.insert(id) }
                continue
            }
            let existing = store.playlist(id)
            let known = Dictionary((existing?.tracks ?? []).map { ($0.ref, $0) }, uniquingKeysWith: { a, _ in a })
            var tracks: [Track] = []
            var itemKeys: [String] = []
            var cards: [String: Track] = [:]
            let usable = (items[id] ?? []).filter { item in
                if let card = item.value["track"].decode(Track.self), card.ref == item.ref {
                    cards[item.key] = card
                } else {
                    cards[item.key] = known[item.ref]
                }
                return cards[item.key] != nil
            }
            for item in Self.visible(usable) {
                guard let track = cards[item.key] else { continue }
                tracks.append(track)
                itemKeys.append(item.key)
                adopted.insert(SyncKey("playlist_item", item.key))
            }
            let stamp = Int(now())
            upsert.append(SonarPlaylist(
                id: id,
                name: value["name"].string.flatMap(PlaylistMath.cleanName) ?? existing?.name ?? "Плейлист",
                tracks: tracks,
                hidden: value["hidden"].bool ?? existing?.hidden ?? false,
                sourceRef: value["source_ref"].string,
                createdAt: value["created_at"].int ?? existing?.createdAt ?? stamp,
                updatedAt: value["updated_at"].int ?? existing?.updatedAt ?? stamp,
                owner: value["owner"]["username"].string,
                collaborators: value["collaborators"].array?.compactMap { $0["username"].string },
                versionKeys: itemKeys))
        }
        // удалённые элементы — тоже приняты (их уже нет в пересобранном списке)
        for (key, row) in journal.rows where key.type == "playlist_item" && row.value.isNull && row.foreign {
            adopted.insert(key)
        }
        return (upsert, remove, adopted)
    }
}
