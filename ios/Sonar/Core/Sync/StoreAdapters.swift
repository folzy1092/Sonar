import Foundation

// Адаптеры синка для того, что уже есть на iPhone. Формат значений — как шлёт Windows (API.md §6):
// `like` {kind, added_at, track | album | artist} (kind — track / album / artist; договор — like-sync.fixture.json), `dislike` {artist, added_at}, `track_pref` {speed, lyrics_offset_ms},
// `setting` — значение. `DownloadStore` (офлайн-файлы) не синхронизируется: это файлы этого телефона.

/// Порядок Любимых через `added_at`: на ПК они идут по `added_at` убыванию, на iPhone их можно
/// перетаскивать. Чтобы порядок совпал везде, перетаскивание меняет `added_at` только перенесённого
/// трека (середина между соседями), остальные сохраняют свои — «самая длинная убывающая цепочка»
/// известных времён остаётся, прочие встают между ней.
enum LikeOrder {
    /// Шаг между новыми временами (мс): чтобы между соседями оставалось место для переносов.
    static let step: Int64 = 1000

    /// Времена для списка `order` (новые первыми), строго убывающие. `known` — прошлые `added_at`.
    static func addedTimes(order: [String], known: [String: Int64], now: Int64) -> [Int64] {
        let n = order.count
        guard n > 0 else { return [] }
        let anchors = longestDecreasing(order.map { known[$0] })
        var out = [Int64](repeating: 0, count: n)
        for i in anchors { out[i] = known[order[i]] ?? 0 }
        // промежутки между якорями
        var bounds: [Int?] = [nil]
        bounds += anchors.map { Optional($0) }
        bounds.append(nil)
        for b in 0 ..< bounds.count - 1 {
            let upper = bounds[b], lower = bounds[b + 1]
            let start = (upper ?? -1) + 1, end = lower ?? n
            guard start < end else { continue }
            switch (upper, lower) {
            case let (u?, l?):
                let hi = out[u], lo = out[l], span = Int64(l - u)
                for i in start ..< end { out[i] = hi - (hi - lo) * Int64(i - u) / span }
            case let (nil, l?):
                let top = max(now, out[l] + Int64(l) * step)
                for i in start ..< end { out[i] = top - Int64(i) * step }
            case let (u?, nil):
                for i in start ..< end { out[i] = out[u] - Int64(i - u) * step }
            case (nil, nil):
                for i in start ..< end { out[i] = now - Int64(i) * step }
            }
        }
        // тесные промежутки (между соседями нет места) — сдвинуть вниз
        for i in 1 ..< n where out[i] >= out[i - 1] { out[i] = out[i - 1] - 1 }
        return out
    }

    /// Индексы самой длинной строго убывающей подпоследовательности известных значений.
    static func longestDecreasing(_ values: [Int64?]) -> [Int] {
        // LIS по −value: tails[k] — индекс конца цепочки длины k+1 с наибольшим концом
        var tails: [Int] = []
        var prev = [Int](repeating: -1, count: values.count)
        for (i, v) in values.enumerated() {
            guard let v else { continue }
            var lo = 0, hi = tails.count
            while lo < hi {
                let mid = (lo + hi) / 2
                if values[tails[mid]]! > v { lo = mid + 1 } else { hi = mid }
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

    /// Куда вставить пришедший лайк со временем `t` в список с временами `times` (новые первыми).
    static func insertIndex(_ t: Int64, times: [Int64]) -> Int {
        times.firstIndex { $0 < t } ?? times.count
    }
}

/// Любимые треки, сохранённые альбомы и подписки на исполнителей (`like`, `kind` track / album / artist).
/// `playlists` — где лежат альбомы и исполнители; без него (nil) они остаются «чужими» строками журнала.
@MainActor
final class LikesSyncAdapter: SyncAdapter {
    let types: Set<String> = ["like"]
    private let library: LibraryStore
    private let playlists: PlaylistStore?
    var canScan: Bool { !library.degraded }
    private let now: () -> Int64

    init(library: LibraryStore, playlists: PlaylistStore? = nil, now: @escaping () -> Int64) {
        self.library = library
        self.playlists = playlists
        self.now = now
    }

    private func times(journal: SyncJournal) -> [Int64] {
        var known: [String: Int64] = [:]
        for track in library.liked {
            if let t = journal.value("like", track.ref)?["added_at"].int64 { known[track.ref] = t }
        }
        return LikeOrder.addedTimes(order: library.liked.map(\.ref), known: known, now: now())
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        var out: [SyncKey: JSONValue] = [:]
        for (track, at) in zip(library.liked, times(journal: journal)) {
            out[SyncKey("like", track.ref)] = .object(["kind": .string("track"), "added_at": .int(Int(at)), "track": .encode(track)])
        }
        // сохранённые альбомы и подписки на исполнителей
        if let playlists, playlists.degraded {
            // файл медиатеки не разобрался — пустые списки не правда: оставляем строки журнала как есть, без «удалений»
            for (key, row) in journal.rows where key.type == "like" && !row.foreign && !row.value.isNull {
                let kind = row.value["kind"].string
                if kind == "album" || kind == "artist" { out[key] = row.value }
            }
            return out
        }
        for item in playlists?.albums ?? [] {
            out[SyncKey("like", item.album.ref)] = .object(["kind": .string("album"), "added_at": .int(item.addedAt),
                                                             "album": .encode(item.album)])
        }
        for item in playlists?.artists ?? [] {
            out[SyncKey("like", item.artist.ref)] = .object(["kind": .string("artist"), "added_at": .int(item.addedAt),
                                                             "artist": .encode(item.artist)])
        }
        return out
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        if change.value.isNull {
            // ключ может быть треком, альбомом или исполнителем — ищем везде
            if library.likedRefs.contains(change.key) {
                library.applySynced(liked: library.liked.filter { $0.ref != change.key })
            }
            playlists?.applySynced(removeAlbums: [change.key], removeArtists: [change.key])
            return true
        }
        let kind = change.value["kind"].string ?? "track"
        if kind == "album" || kind == "artist" { return applyCollection(change, kind: kind) }
        guard kind == "track" else { return false }
        let existing = library.liked.first { $0.ref == change.key }
        guard let track = change.value["track"].decode(Track.self) ?? existing else { return false }
        var list = library.liked.filter { $0.ref != change.key }
        var known: [String: Int64] = [:]
        for item in list {
            if let t = journal.value("like", item.ref)?["added_at"].int64 { known[item.ref] = t }
        }
        let current = LikeOrder.addedTimes(order: list.map(\.ref), known: known, now: now())
        let at = change.value["added_at"].int64 ?? now()
        list.insert(track, at: LikeOrder.insertIndex(at, times: current))
        if list != library.liked {
            library.applySynced(liked: list, likedAt: existing == nil ? [track.ref: Int(at)] : [:])
        }
        return true
    }

    /// Пачка живых строк разом: треки встают в Любимые одним `applySynced` (одна запись базы), как их ставил бы `apply`
    /// по одному. Альбомы, исполнители и всё прочее идут поштучным путём — их мало.
    func applyBatch(_ changes: [SyncChange], journal: SyncJournal) -> Int {
        var tracks: [(change: SyncChange, track: Track?)] = []
        var restored = 0
        for change in changes {
            let kind = change.value["kind"].string ?? "track"
            if change.value.isNull || kind != "track" {
                if apply(change, journal: journal) { restored += 1 }
            } else {
                tracks.append((change, change.value["track"].decode(Track.self)))
            }
        }
        let before = Dictionary(library.liked.map { ($0.ref, $0) }, uniquingKeysWith: { first, _ in first })
        // без карточки и без своей копии трек не применить — как у `apply`, такой остаётся как есть
        var usable: [(SyncChange, Track)] = []
        for item in tracks {
            if let track = item.track ?? before[item.change.key] { usable.append((item.change, track)) }
        }
        guard !usable.isEmpty else { return restored }
        let refs = Set(usable.map { $0.0.key })
        var list = library.liked.filter { !refs.contains($0.ref) }
        var known: [String: Int64] = [:]
        for item in list {
            if let t = journal.value("like", item.ref)?["added_at"].int64 { known[item.ref] = t }
        }
        var times = LikeOrder.addedTimes(order: list.map(\.ref), known: known, now: now())
        var newDates: [String: Int] = [:]
        for (change, track) in usable {
            let at = change.value["added_at"].int64 ?? now()
            let index = LikeOrder.insertIndex(at, times: times)
            list.insert(track, at: index)
            times.insert(at, at: index)
            if before[change.key] == nil { newDates[track.ref] = Int(at) }
            restored += 1
        }
        if list != library.liked { library.applySynced(liked: list, likedAt: newDates) }
        return restored
    }

    /// Альбом или исполнитель из `like`. Нет карточки и нет своей записи — false (как трек без карточки).
    private func applyCollection(_ change: SyncChange, kind: String) -> Bool {
        guard let playlists else { return false }
        let at = Int(change.value["added_at"].int64 ?? now())
        if kind == "album" {
            let existing = playlists.albums.first { $0.album.ref == change.key }
            // карточка с чужим ref не ложится под этот ключ: берём свою запись, нет её — отказ
            var card = change.value["album"].decode(Album.self)
            if let c = card, c.ref != change.key { card = nil }
            guard let album = card ?? existing?.album else { return false }
            playlists.applySynced(albums: [SavedAlbum(album: album, addedAt: at)])
        } else {
            let existing = playlists.artists.first { $0.artist.ref == change.key }
            var card = change.value["artist"].decode(Artist.self)
            if let c = card, c.ref != change.key { card = nil }
            guard let artist = card ?? existing?.artist else { return false }
            playlists.applySynced(artists: [FollowedArtist(artist: artist, addedAt: at)])
        }
        return true
    }
}

/// 👎 «Не интересно» (`dislike`). Артиста телефон не хранит — берём из прошлого значения или из трека.
@MainActor
final class DislikesSyncAdapter: SyncAdapter {
    let types: Set<String> = ["dislike"]
    private let library: LibraryStore
    var canScan: Bool { !library.degraded }
    private let artist: (String) -> String?
    private let now: () -> Int64

    init(library: LibraryStore, artist: @escaping (String) -> String?, now: @escaping () -> Int64) {
        self.library = library
        self.artist = artist
        self.now = now
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        var out: [SyncKey: JSONValue] = [:]
        for ref in library.disliked {
            let prev = journal.value("dislike", ref)
            let name = prev?["artist"].string ?? artist(ref) ?? ""
            let at = prev?["added_at"].int64 ?? now()
            out[SyncKey("dislike", ref)] = .object(["artist": .string(name), "added_at": .int(Int(at))])
        }
        return out
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        var set = library.disliked
        if change.value.isNull { set.remove(change.key) } else { set.insert(change.key) }
        if set != library.disliked { library.applySynced(disliked: set) }
        return true
    }
}

/// Настройки трека (`track_pref`): звук трека (`LibraryStore.sounds`, `sound` + `speed` для старых клиентов), «Играть из»
/// (`LibraryStore.sources`, `source` — ключ сервиса или null), свои теги настроения (`LibraryStore.moods`, `moods` —
/// массив ключей или null) и
/// сдвиг текста (`LyricsStore.offsets`, мс). Изменённая на другом устройстве строка приходит с новым `rev` —
/// сверять хэши не нужно.
@MainActor
final class TrackPrefsSyncAdapter: SyncAdapter {
    let types: Set<String> = ["track_pref"]
    private let library: LibraryStore
    var canScan: Bool { !library.degraded }
    private let offsets: () -> [String: Int]
    private let setOffset: (String, Int?) -> Void

    init(library: LibraryStore, offsets: @escaping () -> [String: Int], setOffset: @escaping (String, Int?) -> Void) {
        self.library = library
        self.offsets = offsets
        self.setOffset = setOffset
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        let offsets = offsets().filter { $0.value != 0 }
        let refs = Set(library.sounds.keys).union(offsets.keys).union(library.sources.keys)
            .union(library.moods.keys)
        var out: [SyncKey: JSONValue] = [:]
        for ref in refs {
            let sound = library.sounds[ref]
            out[SyncKey("track_pref", ref)] = .object([
                "speed": sound.map { .double($0.rate) } ?? .null,
                "lyrics_offset_ms": offsets[ref].map { .int($0) } ?? .null,
                "sound": sound?.json ?? .null,
                "source": library.sources[ref].map { .string($0.rawValue) } ?? .null,
                "moods": TrackMoods.toSync(library.moods(for: ref)),
            ])
        }
        return out
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        var sounds = library.sounds
        sounds[change.key] = TrackSound.fromSync(change.value)
        if sounds != library.sounds { library.applySynced(sounds: sounds) }
        // «Играть из»: неизвестный сервис — «Авто»
        var sources = library.sources
        sources[change.key] = TrackSourcePlan.pin(change.value["source"].string)
        if sources != library.sources { library.applySynced(sources: sources) }
        var moods = library.moods
        let tags = TrackMoods.fromSync(change.value["moods"])
        moods[change.key] = tags.isEmpty ? nil : tags
        if moods != library.moods { library.applySynced(moods: moods) }
        let ms = change.value["lyrics_offset_ms"].int
        if offsets()[change.key] != ms { setOffset(change.key, ms) }
        return true
    }
}

extension ReleaseMemory {
    /// Пришедшая память + локальная: сначала пришедшие, затем локальные, которых там нет, без повторов, в конце не
    /// больше `limit` (выпадают самые ранние). Локально [a, b], пришло [c, a] → [c, a, b]. Тот же порядок и лимит —
    /// на ПК (`store/sync.rs`); чистая функция, без изоляции.
    static func merge(incoming: [String], local: [String]) -> [String] {
        ReleaseMath.remember(local, in: incoming, limit: limit)
    }
}

/// Настройки (`setting`) — только синхронизируемые ключи (`SyncPolicy`). Значения-объекты ПК
/// (`player.tempo` и т.п.) телефон не хранит — они остаются «чужими» строками журнала. Исключение —
/// `wave.artist_prefs` (объект), `appearance.custom_styles`, `notify.releases_seen` / `_toasted` и `privacy.hidden_playlists` (массивы): у телефона
/// это тот же JSON строкой, здесь он переводится туда и обратно. `audio.fallback_order` на ПК — массив id, у телефона
/// строка через запятую (`FallbackPlan`).
@MainActor
final class SettingsSyncAdapter: SyncAdapter {
    let types: Set<String> = ["setting"]
    private let settings: SettingsStore
    private let folderOwner: String

    init(settings: SettingsStore) {
        self.settings = settings
        folderOwner = settings.folderOwner
    }

    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool {
        RetiredAudioSettings.keys.contains(key.key)
    }

    static func json(_ value: SettingValue) -> JSONValue {
        switch value {
        case let .bool(v): .bool(v)
        case let .int(v): .int(v)
        case let .double(v): .double(v)
        case let .string(v): .string(v)
        }
    }

    static func setting(_ json: JSONValue) -> SettingValue? {
        switch json {
        case let .bool(v): .bool(v)
        case let .int(v): .int(v)
        case let .double(v): .double(v)
        case let .string(v): .string(v)
        default: nil
        }
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        var out: [SyncKey: JSONValue] = [:]
        if settings.folderOwner == folderOwner {
            for (key, value) in settings.folderRows { out[SyncKey("setting", key)] = .string(value) }
        }
        for (key, value) in settings.storedValues where SyncPolicy.settingSyncs(key) {
            // Прежний клиент мог принять незнакомый ключ без привязки к учётной записи.
            if key.hasPrefix(LibraryFolders.prefix) { continue }
            // вкус по артистам на ПК — объект JSON, у телефона он строкой (`ArtistPrefs`)
            if key == ArtistPrefs.key, case let .string(raw) = value {
                out[SyncKey("setting", key)] = ArtistPrefs.json(ArtistPrefs.decode(raw))
                continue
            }
            // свои стили на ПК — массив объектов, у телефона он строкой (`CustomStyles`)
            if key == CustomStyles.key, case let .string(raw) = value {
                out[SyncKey("setting", key)] = CustomStyles.json(CustomStyles.decode(raw))
                continue
            }
            // память «Новинок» на ПК — массив строк, у телефона он строкой (`ReleaseMemory`)
            if ReleaseMemory.keys.contains(key), case let .string(raw) = value {
                out[SyncKey("setting", key)] = ReleaseMemory.json(ReleaseMemory.decode(raw))
                continue
            }
            // скрытые от других плейлисты на ПК — массив id, у телефона он строкой (`HiddenPlaylists`)
            if key == HiddenPlaylists.key, case let .string(raw) = value {
                out[SyncKey("setting", key)] = HiddenPlaylists.json(HiddenPlaylists.decode(raw))
                continue
            }
            if key == FallbackPlan.orderKey, case let .string(raw) = value {
                out[SyncKey("setting", key)] = FallbackPlan.json(raw)
                continue
            }
            out[SyncKey("setting", key)] = Self.json(value)
        }
        return out
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        guard SyncPolicy.settingSyncs(change.key) else { return false }
        if change.key.hasPrefix(LibraryFolders.prefix) {
            switch change.value {
            case .null: return settings.applyFolderSync(change.key, value: nil, owner: folderOwner)
            case let .string(value): return settings.applyFolderSync(change.key, value: value, owner: folderOwner)
            default: return false
            }
        }
        if change.value.isNull {
            settings.remove(change.key)
            return true
        }
        if change.key == ArtistPrefs.key {
            let value = SettingValue.string(ArtistPrefs.encode(ArtistPrefs.parse(change.value)))
            if settings.storedValues[change.key] != value { settings.set(change.key, value, fromSync: true) }
            return true
        }
        if change.key == CustomStyles.key {
            let value = SettingValue.string(CustomStyles.encode(CustomStyles.parse(change.value)))
            if settings.storedValues[change.key] != value { settings.set(change.key, value, fromSync: true) }
            return true
        }
        if change.key == HiddenPlaylists.key {
            // только массив (ПК) или строка (телефон); число и объект — мусор, не применяем (как Android)
            switch change.value {
            case .array, .string: break
            default: return false
            }
            // список целиком (последняя правка побеждает, как на ПК): убранный id не должен вернуться слиянием
            let value = SettingValue.string(HiddenPlaylists.encode(HiddenPlaylists.parse(change.value)))
            if settings.storedValues[change.key] != value { settings.set(change.key, value, fromSync: true) }
            return true
        }
        if ReleaseMemory.keys.contains(change.key) {
            // пришедшая память не затирает локальную: объединяем (порядок и лимит как на ПК), иначе то, что
            // телефон успел запомнить сам, пропало бы, и «Новинки» всплыли бы повторно
            var local: [String] = []
            if case let .string(raw)? = settings.storedValues[change.key] { local = ReleaseMemory.decode(raw) }
            let merged = ReleaseMemory.merge(incoming: ReleaseMemory.parse(change.value), local: local)
            let value = SettingValue.string(ReleaseMemory.encode(merged))
            if settings.storedValues[change.key] != value { settings.set(change.key, value, fromSync: true) }
            return true
        }
        if change.key == FallbackPlan.orderKey {
            guard let raw = FallbackPlan.parse(change.value) else { return false }
            if settings.storedValues[change.key] != .string(raw) { settings.set(change.key, .string(raw), fromSync: true) }
            return true
        }
        guard let value = Self.setting(change.value) else { return false }
        if settings.storedValues[change.key] != value { settings.set(change.key, value, fromSync: true) }
        return true
    }
}

extension PlayUpload {
    /// Прослушивания журнала «Статистики» (`PlayLog`) после метки `since` (мс). Последнее, ещё
    /// идущее (моложе часа), не отправляется: его длительность допишется при смене трека.
    @MainActor
    static func from(_ rows: [PlayRow], since: Int64, now: Date) -> [PlayUpload] {
        let ms = { (d: Date) in Int64(d.timeIntervalSince1970 * 1000) }
        var out = rows.filter { ms($0.at) > since }.sorted { $0.at < $1.at }
        if let last = out.last, last.at == rows.map(\.at).max(), now.timeIntervalSince(last.at) < 3600 {
            out.removeLast()
        }
        return out.map { PlayUpload(ref: $0.ref, playedAt: ms($0.at), listenedMs: $0.ms, context: nil) }
    }
}
