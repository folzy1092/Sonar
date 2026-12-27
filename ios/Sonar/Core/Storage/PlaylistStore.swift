import Foundation
import Observation

/// Свой плейлист Sonar — смешанный (`sc:` и `ym:` вместе), как на ПК (`store/mod.rs` «плейлисты», DB.md
/// `playlists` + `playlist_items`). Треки лежат целиком, чтобы список открывался без сети.
struct SonarPlaylist: Codable, Hashable, Sendable, Identifiable {
    var id: String
    var name: String
    var tracks: [Track]
    /// Скрыт из «Все» в Медиатеке (во вкладке «Плейлисты» виден).
    var hidden: Bool
    /// Источник переноса, общей ссылки или снимка подборки (sonar:reco/v1/…).
    var sourceRef: String?
    /// Миллисекунды с 1970 — как `created_at` / `updated_at` в DB.md.
    var createdAt: Int
    var updatedAt: Int
    /// Совместный плейлист (API.md «Совместные плейлисты»): ник владельца и участников — состав ведёт сервер, приходит
    /// синком. У обычного — `nil`.
    var owner: String?
    var collaborators: [String]?

    /// Локальная привязка удаления до сканирования журнала. В снимок обмена не передаётся.
    struct RemovedSlots: Codable, Hashable, Sendable {
        let beforeCount: Int
        let indices: [Int]
        /// Позиции оставшихся строк до изменения. nil сохраняет прежний порядок.
        var order: [Int]?
        enum CodingKeys: String, CodingKey {
            case beforeCount = "before_count"
            case indices, order
        }
    }
    var removedSlots: [RemovedSlots]?
    /// ID вхождений из журнала или выбранной версии. Не входят в обмен плейлистом.
    var versionKeys: [String]?

    enum CodingKeys: String, CodingKey {
        case id, name, tracks, hidden, owner, collaborators
        case sourceRef = "source_ref"
        case removedSlots = "removed_slots"
        case versionKeys = "version_keys"
        case createdAt = "created_at"
        case updatedAt = "updated_at"
    }

    /// Совместный — есть хотя бы один участник кроме владельца.
    var isCollab: Bool { !(collaborators ?? []).isEmpty }

    /// Я владелец (или плейлист обычный — тогда тоже я).
    func owned(by me: String?) -> Bool { owner == nil || owner == me }

    var durationMs: Int { tracks.reduce(0) { $0 + $1.durationMs } }

    /// Коллаж без повторов (`Covers`): 4 разные обложки или одна первая, как на ПК.
    var covers: [String] { Self.covers(of: tracks) }

    /// Коллаж из списка треков — и для умного плейлиста.
    static func covers(of tracks: [Track]) -> [String] { Covers.collage(tracks) }
}

/// Сохранённый альбом и исполнитель, на которого подписан, — `likes` с `kind = album | artist` (DB.md).
struct SavedAlbum: Codable, Hashable, Sendable {
    var album: Album
    var addedAt: Int

    enum CodingKeys: String, CodingKey {
        case album
        case addedAt = "added_at"
    }
}

struct FollowedArtist: Codable, Hashable, Sendable {
    var artist: Artist
    var addedAt: Int

    enum CodingKeys: String, CodingKey {
        case artist
        case addedAt = "added_at"
    }
}

/// Трек на своём месте в списке: «Найти дубли» убирает копию по месту, а не все копии ref, и возвращает её обратно.
struct PlaylistSpot: Sendable, Hashable {
    let index: Int
    let track: Track
    /// В личном плейлисте отличает даже внешне одинаковые копии.
    var itemID: String?
}

/// Правила плейлистов без хранения — их гоняют тесты.
enum PlaylistMath {
    static let maxName = 100

    /// Название без пробелов по краям, не длиннее 100 знаков; пустое — nil.
    static func cleanName(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return String(trimmed.prefix(maxName))
    }

    /// Добавить треки в начало или в конец (`general.add_position`). Уже лежащие в списке и повторы внутри
    /// добавляемых пропускаются. Возвращает новый список и сколько добавилось.
    static func add(_ new: [Track], to list: [Track], atStart: Bool) -> (list: [Track], added: Int) {
        var refs = Set(list.map(\.ref))
        var fresh: [Track] = []
        for track in new where !refs.contains(track.ref) {
            refs.insert(track.ref)
            fresh.append(track)
        }
        guard !fresh.isEmpty else { return (list, 0) }
        return (atStart ? fresh + list : list + fresh, fresh.count)
    }

    /// Новый порядок по ref: чего нет в order — убрано, неизвестные ref — пропущены.
    static func reorder(_ list: [Track], to order: [String]) -> [Track] {
        // Каждый элемент можно взять один раз, включая повтор с собственной подписью.
        var byRef: [String: [Track]] = [:]
        for track in list.reversed() { byRef[track.ref, default: []].append(track) }
        return order.compactMap { byRef[$0]?.popLast() }
    }

    /// Убрать треки по местам: чужие копии того же ref остаются. Место, где теперь лежит другой трек (список
    /// успел поменяться), пропускается. Возвращает новый список и реально убранное — по возрастанию места.
    nonisolated static func removing(_ spots: [PlaylistSpot], from list: [Track]) -> (list: [Track], removed: [PlaylistSpot]) {
        var seen = Set<Int>()
        let valid = spots
            .filter { list.indices.contains($0.index) && list[$0.index].ref == $0.track.ref && seen.insert($0.index).inserted }
            .sorted { $0.index < $1.index }
        guard !valid.isEmpty else { return (list, []) }
        let gone = Set(valid.map(\.index))
        let kept = list.enumerated().filter { !gone.contains($0.offset) }.map(\.element)
        return (kept, valid)
    }

    /// Вернуть убранное на прежние места (по возрастанию места — порядок списка восстанавливается точно); если
    /// список короче, чем был, трек встаёт в конец.
    nonisolated static func restoring(_ spots: [PlaylistSpot], into list: [Track]) -> [Track] {
        var out = list
        for spot in spots.sorted(by: { $0.index < $1.index }) {
            out.insert(spot.track, at: min(spot.index, out.count))
        }
        return out
    }

    /// «Новый плейлист», «Новый плейлист 2», … — первое свободное название.
    static func freeName(_ base: String, taken: [String]) -> String {
        let names = Set(taken.map { $0.lowercased() })
        guard names.contains(base.lowercased()) else { return base }
        var n = 2
        while names.contains("\(base) \(n)".lowercased()) { n += 1 }
        return "\(base) \(n)"
    }
}

/// Своя медиатека Sonar на телефоне (в синк — `PlaylistSync`): плейлисты (смешанные, перенесённые из сервисов),
/// сохранённые альбомы и исполнители с подпиской — как на ПК (W3). JSON в Application Support
/// (`Sonar/collections.json`). Плейлисты ездят синком (`PlaylistSyncAdapter`: с ПК по Wi‑Fi, потом с сервером);
/// альбомы и исполнители — строками `like` (`LikesSyncAdapter`).
@MainActor
@Observable
final class PlaylistStore {
    static let shared = PlaylistStore()

    /// Новые сверху.
    private(set) var playbackRevision: UInt64 = 0
    private(set) var playlists: [SonarPlaylist] = [] {
        didSet { playbackRevision &+= 1 }
    }
    private(set) var albums: [SavedAlbum] = []
    private(set) var artists: [FollowedArtist] = []

    private var imports: [String: ImportReceipt] = [:]
    private var history: [PlaylistVersion] = []

    private struct Snapshot: Codable {
        var playlists: [SonarPlaylist]
        var albums: [SavedAlbum]?
        var artists: [FollowedArtist]?
        var imports: [String: ImportReceipt]?
        var versions: [PlaylistVersion]?
    }

    @ObservationIgnored private let file: URL
    @ObservationIgnored private let playlistLimit: @MainActor () -> Int?
    /// Часы — тесты подставляют свои.
    @ObservationIgnored var now: () -> Int = { Int(Date().timeIntervalSince1970 * 1000) }

    init(file: URL? = nil, playlistLimit: @escaping @MainActor () -> Int? = { SonarDeep.myPlaylistLimit }) {
        self.playlistLimit = playlistLimit
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.file = file ?? base.appendingPathComponent("Sonar/collections.json")
        if let data = try? Data(contentsOf: self.file), let snapshot = try? JSONDecoder().decode(Snapshot.self, from: data) {
            playlists = snapshot.playlists
            albums = snapshot.albums ?? []
            artists = snapshot.artists ?? []
            imports = snapshot.imports ?? [:]
            history = snapshot.versions ?? []
        } else if FileManager.default.fileExists(atPath: self.file.path) {
            // файл есть, а прочитать не вышло: пустые списки — не правда, синк не должен слать из них удаления
            degraded = true
        }
    }

    /// Файл медиатеки есть, но не разобрался: списки пусты не по-настоящему (`canScan` адаптеров синка гасит снимок).
    @ObservationIgnored private(set) var degraded = false

    // MARK: - Плейлисты

    func playlist(_ id: String) -> SonarPlaylist? {
        playlists.first { $0.id == id }
    }

    /// Перенесённый из сервиса (`scpl:…` / `ympl:…`), если он уже есть.
    func playlist(source ref: String) -> SonarPlaylist? {
        playlists.first { $0.sourceRef == ref }
    }

    /// Только связанная с этим снимком личная копия, не старый плейлист с похожим названием.
    func recommendationPlaylist(source: String, me: String?) -> SonarPlaylist? {
        guard source.hasPrefix("sonar:reco/v1/") else { return nil }
        return playlists.first { $0.sourceRef == source && $0.owner == nil && !$0.isCollab && $0.owned(by: me) }
    }

    /// MainActor serializes the existence check and creation.
    @discardableResult
    func saveRecommendation(name: String, tracks: [Track], source: String, me: String?) -> String? {
        guard !tracks.isEmpty, source.hasPrefix("sonar:reco/v1/"), !degraded else { return nil }
        if let existing = recommendationPlaylist(source: source, me: me) { return existing.id }
        return create(name: name, tracks: tracks, sourceRef: source)
    }

    /// После подтверждения удаляем ровно тот связанный список, который был показан пользователю.
    @discardableResult
    func removeRecommendation(id: String, source: String, me: String?) -> Bool {
        guard source.hasPrefix("sonar:reco/v1/"), !degraded, let existing = playlist(id),
              existing.sourceRef == source, existing.owner == nil, !existing.isCollab, existing.owned(by: me) else { return false }
        delete(id)
        return true
    }

    func contains(_ ref: String, in id: String) -> Bool {
        playlist(id)?.tracks.contains { $0.ref == ref } ?? false
    }

    /// Новый плейлист; пустое название — nil. Возвращает id.
    @discardableResult
    func create(name: String, tracks: [Track] = [], sourceRef: String? = nil,
                preserveOccurrences: Bool = false, importRun: UUID? = nil, canCommit: @MainActor () -> Bool = { true }) -> String? {
        guard let clean = PlaylistMath.cleanName(name) else { return nil }
        // Sonar Deep: без подписки при включённых пределах (и в тесте Free) — до 5 своих; имеющиеся не трогаем
        guard SonarDeep.roomForPlaylist(count: playlists.count) else { return nil }
        let stamp = now()
        let id = "pl_" + String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).lowercased()
        let list = preserveOccurrences ? tracks : PlaylistMath.add(tracks, to: [], atStart: false).list
        guard PlaylistAccess.fits(list.count, limit: playlistLimit()) else { return nil }
        let playlist = SonarPlaylist(id: id, name: clean, tracks: list, hidden: false, sourceRef: sourceRef,
                                     createdAt: stamp, updatedAt: stamp)
        if let importRun {
            guard !degraded, let sourceRef, let owner = ImportReceipt.currentOwner else { return nil }
            var receipts = imports
            receipts[id] = ImportReceipt(run: importRun, owner: owner, source: sourceRef, playlist: playlist)
            return commitImport([playlist] + playlists, receipts, canCommit: canCommit) ? id : nil
        }
        // Последняя проверка владельца импорта непосредственно перед изменением списка.
        // Вставка, атомарная запись и уведомление синка синхронны на главном акторе.
        guard canCommit() else { return nil }
        playlists.insert(playlist, at: 0)
        save()
        return id
    }

    /// Скрываем новый идентификатор до того, как список станет виден наблюдателям и синхронизации.
    func createPrivate(name: String, tracks: [Track], settings: SettingsStore = .shared,
                       canCommit: @MainActor () -> Bool) -> String? {
        guard !degraded, canCommit(), !tracks.isEmpty, let clean = PlaylistMath.cleanName(name),
              SonarDeep.roomForPlaylist(count: playlists.count),
              PlaylistAccess.fits(tracks.count, limit: playlistLimit()) else { return nil }
        let id = "pl_" + String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).lowercased()
        let stamp = now()
        let list = SonarPlaylist(id: id, name: clean, tracks: tracks, hidden: false, sourceRef: nil,
                                 createdAt: stamp, updatedAt: stamp)
        guard !HiddenPlaylists.isHidden(id, in: settings), HiddenPlaylists.toggle(id, in: settings),
              HiddenPlaylists.isHidden(id, in: settings) else { return nil }
        if commitImport([list] + playlists, imports, canCommit: canCommit) { return id }
        if canCommit(), HiddenPlaylists.isHidden(id, in: settings) { HiddenPlaylists.toggle(id, in: settings) }
        return nil
    }

    func importUndo(_ id: String) -> ImportUndo? {
        guard !degraded, let receipt = imports[id], receipt.owner == ImportReceipt.currentOwner,
              let list = playlist(id), list.owner == nil, !list.isCollab,
              list.createdAt == receipt.created, list.sourceRef == receipt.source else { return nil }
        return ImportUndo(receipt: receipt, playlist: list)
    }

    /// После подтверждения сверяем и сам запуск, и версию показанного списка.
    func undoImport(_ plan: ImportUndo) -> Bool {
        let id = plan.playlist.id
        guard importUndo(id) == plan, let index = playlists.firstIndex(where: { $0.id == id }) else { return false }
        var next = playlists
        var receipts = imports
        receipts[id] = nil
        let delete = plan.deletePlaylist
        if delete {
            next.remove(at: index)
        } else {
            next[index].tracks = plan.retained
            let originalKeys = PlaylistVersion.keys(plan.playlist)
            next[index].versionKeys = plan.retainedIndices.map { originalKeys[$0] }
            next[index].removedSlots = nil
            next[index].updatedAt = now()
            next[index].sourceRef = nil
        }
        guard commitImport(next, receipts, canCommit: { self.importUndo(id) == plan }) else { return false }
        if delete { ListShareLive.shared.forget(id) } else { ListShareLive.shared.edited(id) }
        return true
    }

    private func commitImport(_ next: [SonarPlaylist], _ receipts: [String: ImportReceipt],
                              canCommit: @MainActor () -> Bool) -> Bool {
        let snapshot = Snapshot(playlists: next, albums: albums, artists: artists, imports: receipts, versions: history)
        guard !degraded, canCommit(), write(snapshot) else { return false }
        imports = receipts
        playlists = next
        onChange?()
        return true
    }

    func rename(_ id: String, to name: String) {
        guard let clean = PlaylistMath.cleanName(name) else { return }
        edit(id) { $0.name = clean }
    }

    func setHidden(_ id: String, _ hidden: Bool) {
        edit(id, live: false) { $0.hidden = hidden }
    }

    func delete(_ id: String) {
        guard playlists.contains(where: { $0.id == id }) else { return }
        imports[id] = nil
        playlists.removeAll { $0.id == id }
        save()
        ListShareLive.shared.forget(id)
    }

    /// Добавить треки; возвращает, сколько добавилось (уже лежащие пропускаются).
    @discardableResult
    func add(_ tracks: [Track], to id: String, atStart: Bool) -> Int {
        guard let current = playlist(id) else { return 0 }
        let result = PlaylistMath.add(tracks, to: current.tracks, atStart: atStart)
        guard result.added > 0,
              PlaylistAccess.fits(result.list.count, limit: current.personalLimit(playlistLimit())) else { return 0 }
        edit(id) { $0.tracks = result.list }
        return result.added
    }

    func remove(_ refs: Set<String>, from id: String) {
        guard !refs.isEmpty, let current = playlist(id) else { return }
        let indices = current.tracks.indices.filter { refs.contains(current.tracks[$0].ref) }
        guard !indices.isEmpty else { return }
        edit(id, removing: indices) { playlist in playlist.tracks.removeAll { track in refs.contains(track.ref) } }
    }

    /// Убрать треки по местам (`PlaylistMath.removing`): остальные копии того же ref остаются. Возвращает убранное —
    /// с ним `restore` вернёт треки на те же места.
    @discardableResult
    func removeAt(_ spots: [PlaylistSpot], from id: String) -> [PlaylistSpot] {
        guard let current = playlist(id) else { return [] }
        let keys = PlaylistVersion.keys(current)
        guard spots.allSatisfy({ spot in
            guard let key = spot.itemID else { return true }
            return keys.indices.contains(spot.index) && keys[spot.index] == key
        }) else { return [] }
        let result = PlaylistMath.removing(spots, from: current.tracks)
        guard !result.removed.isEmpty else { return [] }
        edit(id, removing: result.removed.map(\.index)) { $0.tracks = result.list }
        return result.removed.map { PlaylistSpot(index: $0.index, track: current.tracks[$0.index], itemID: keys[$0.index]) }
    }

    /// «Отменить» после `removeAt`: треки встают на прежние места. Возвращает, сколько вернулось.
    @discardableResult
    func restore(_ spots: [PlaylistSpot], to id: String) -> Int {
        guard !spots.isEmpty, let current = playlist(id) else { return 0 }
        let keys = spots.compactMap(\.itemID)
        guard keys.count == spots.count, Set(keys).count == keys.count,
              Set(keys).isDisjoint(with: PlaylistVersion.keys(current)),
              Set(spots.map(\.index)).count == spots.count,
              spots.sorted(by: { $0.index < $1.index }).enumerated().allSatisfy({
                  (0...current.tracks.count + $0.offset).contains($0.element.index)
              }) else { return 0 }
        let list = PlaylistMath.restoring(spots, into: current.tracks)
        let restored = Dictionary(uniqueKeysWithValues: zip(spots.map(\.index), keys))
        edit(id, restoring: restored) { playlist in
            playlist.tracks = list
            // Отмена последнего удаления не отменяет выбор более ранних копий.
            if var steps = current.removedSlots, let last = steps.last, last.order == nil,
               last.indices == spots.map(\.index).sorted(), last.beforeCount == list.count {
                steps.removeLast()
                playlist.removedSlots = steps.isEmpty ? nil : steps
            }
        }
        return spots.count
    }

    /// Новый порядок (режим выбора): чего нет в order — убрано.
    func setOrder(_ order: [String], in id: String) {
        guard let current = playlist(id) else { return }
        let list = PlaylistMath.reorder(current.tracks, to: order)
        guard list != current.tracks else { return }
        edit(id) { $0.tracks = list }
    }

    /// План от открытого редактора указывает на места в свежем списке.
    @discardableResult
    func applyEditedTracks(_ plan: PlaylistEditPlan, in id: String) -> (@MainActor () -> Int)? {
        guard let current = playlist(id), plan.indexes.count + plan.removedCount == current.tracks.count,
              Set(plan.indexes + plan.removedIndices) == Set(current.tracks.indices),
              !plan.indexes.elementsEqual(current.tracks.indices) else { return nil }
        let list = plan.indexes.map { current.tracks[$0] }
        let order = plan.indexes == plan.indexes.sorted() ? nil : plan.indexes
        let owner = ListeningSession.current
        edit(id, removing: plan.removedIndices, order: order) { $0.tracks = list }
        guard plan.removedCount > 0, let after = playlist(id) else { return nil }
        // Возвращаем весь результат одного нажатия ✓, включая перестановку. Внешняя правка отменяет Undo.
        return { [weak self] in
            guard let self, owner == .current, let live = self.playlist(id),
                  live.createdAt == after.createdAt, live.tracks == after.tracks,
                  PlaylistVersion.keys(live) == PlaylistVersion.keys(after) else { return 0 }
            let original = Dictionary(uniqueKeysWithValues: PlaylistVersion.keys(current).enumerated().map { ($0.offset, $0.element) })
            self.edit(id, restoring: original) { playlist in
                playlist.tracks = current.tracks
                playlist.removedSlots = live.removedSlots == after.removedSlots ? current.removedSlots : nil
            }
            return plan.removedCount
        }
    }

    func applyEditedTracks(_ tracks: [Track], in id: String) {
        guard let current = playlist(id), current.tracks != tracks,
              tracks.count <= current.tracks.count || PlaylistAccess.fits(tracks.count, limit: current.personalLimit(playlistLimit())) else { return }
        edit(id) { $0.tracks = tracks }
    }

    /// `live: false` — правка, которой нет в снимке «Поделиться» (скрытие в Медиатеке): живая ссылка не переотправляется.
    private func edit(_ id: String, live: Bool = true, removing: [Int]? = nil, order: [Int]? = nil,
                      restoring: [Int: String] = [:], _ change: (inout SonarPlaylist) -> Void) {
        guard let index = playlists.firstIndex(where: { $0.id == id }) else { return }
        let original = playlists[index]
        let before = original.tracks
        let previous = playlists[index].removedSlots
        change(&playlists[index])
        if before != playlists[index].tracks || order != nil, playlists[index].removedSlots == previous {
            if let indices = removing, !playlists[index].tracks.isEmpty,
               playlists[index].removedSlots != nil || Set(before.map(\.ref)).count < before.count {
                let step = SonarPlaylist.RemovedSlots(beforeCount: before.count, indices: indices, order: order)
                playlists[index].removedSlots = (playlists[index].removedSlots ?? []) + [step]
            } else {
                playlists[index].removedSlots = nil
            }
        }
        if before != playlists[index].tracks || order != nil {
            playlists[index].versionKeys = PlaylistVersion.editing(original, tracks: playlists[index].tracks,
                                                                   removing: removing, order: order, restoring: restoring)
        }
        imports[id]?.observe(original, playlists[index])
        playlists[index].updatedAt = now()
        save()
        if live { ListShareLive.shared.edited(id) }
    }

    // MARK: - Локальные версии

    func versions(of id: String) -> [PlaylistVersion] {
        guard let list = playlist(id), let owner = ImportReceipt.currentOwner else { return [] }
        return history.filter { $0.belongs(to: list, owner: owner) }
    }

    private func addingVersions(_ versions: [PlaylistVersion]) -> [PlaylistVersion] {
        var out = history
        for item in versions {
            if let first = out.first(where: { $0.belongs(to: item.list, owner: item.owner) }),
               item.kind == first.kind, PlaylistVersion.same(item.list, first.list) { continue }
            out.insert(item, at: 0)
        }
        // Ограничение объёма применяется независимо для каждого владельца.
        var rows: [String: Int] = [:]
        var counts: [String: Int] = [:]
        return out.filter { version in
            let key = version.owner + ":" + version.list.id
            let total = rows[version.owner, default: 0]
            guard counts[key, default: 0] < 20,
                  total == 0 || total + version.list.tracks.count <= 64_000 else { return false }
            rows[version.owner] = total + max(1, version.list.tracks.count)
            counts[key, default: 0] += 1
            return true
        }
    }

    func saveVersion(_ id: String, session: ListeningSession) -> Bool {
        guard session == .current, !degraded, let list = playlist(id), list.owner == nil, !list.isCollab,
              let owner = ImportReceipt.currentOwner else { return false }
        let item = PlaylistVersion(list, owner: owner, kind: .manual, savedAt: now())
        guard session == .current, playlist(id) == list else { return false }
        return saveLocalVersions([item])
    }

    /// Эта запись не меняет очередь синка. При отказе остаются прежняя
    /// библиотека, подтверждённая версия и все локальные правки.
    func saveLocalVersions(_ versions: [PlaylistVersion]) -> Bool {
        guard !versions.isEmpty else { return true }
        guard !degraded else { return false }
        let next = addingVersions(versions)
        guard next != history else { return true }
        guard write(Snapshot(playlists: playlists, albums: albums, artists: artists, imports: imports, versions: next)) else {
            return false
        }
        history = next
        return true
    }

    func restoreVersion(_ plan: PlaylistRestore) -> Bool {
        let previous = plan.current
        let target = plan.target.list
        guard !degraded, !plan.exceedsLimit, plan.session == .current, let owner = ImportReceipt.currentOwner,
              previous.owner == nil, !previous.isCollab, target.owner == nil, !target.isCollab,
              plan.target.belongs(to: previous, owner: owner), history.contains(plan.target),
              let index = playlists.firstIndex(where: { $0.id == previous.id }), playlists[index] == previous,
              !PlaylistVersion.same(previous, target) else { return false }
        let stamp = now()
        guard plan.session == .current, playlist(previous.id) == previous else { return false }
        var restored = previous
        restored.name = target.name
        restored.hidden = target.hidden
        restored.tracks = target.tracks
        restored.versionKeys = PlaylistVersion.keys(target)
        restored.removedSlots = nil
        restored.updatedAt = stamp
        var next = playlists
        next[index] = restored
        var receipts = imports
        receipts[previous.id]?.observe(previous, restored)
        let backup = PlaylistVersion(previous, owner: owner, kind: .beforeRestore, savedAt: stamp)
        let versions = addingVersions([backup])
        let snapshot = Snapshot(playlists: next, albums: albums, artists: artists, imports: receipts, versions: versions)
        guard write(snapshot) else { return false }
        history = versions
        imports = receipts
        playlists = next
        onChange?()
        ListShareLive.shared.edited(previous.id)
        return true
    }

    // MARK: - Альбомы и исполнители

    func isSaved(album ref: String) -> Bool {
        albums.contains { $0.album.ref == ref }
    }

    /// «Сохранить в медиатеку» / «Убрать из медиатеки». Возвращает, сохранён ли теперь.
    @discardableResult
    func toggleSave(_ album: Album) -> Bool {
        if isSaved(album: album.ref) {
            albums.removeAll { $0.album.ref == album.ref }
            save()
            return false
        }
        albums.insert(SavedAlbum(album: album, addedAt: now()), at: 0)
        save()
        return true
    }

    func isFollowed(artist ref: String) -> Bool {
        artists.contains { $0.artist.ref == ref }
    }

    /// «Подписаться» / «Вы подписаны». Возвращает, подписан ли теперь.
    @discardableResult
    func toggleFollow(_ artist: Artist) -> Bool {
        if isFollowed(artist: artist.ref) {
            artists.removeAll { $0.artist.ref == artist.ref }
            save()
            return false
        }
        artists.insert(FollowedArtist(artist: artist, addedAt: now()), at: 0)
        save()
        return true
    }

    // MARK: - Файл

    private func save() {
        // файл не разобрался — не затираем его пустыми списками: правки живут в памяти до перезапуска
        guard !degraded else {
            CrashLog.warn("плейлисты: файл collections.json не разобран, запись пропущена, синк плейлистов отключён")
            return
        }
        let snapshot = Snapshot(playlists: playlists, albums: albums, artists: artists, imports: imports, versions: history)
        if write(snapshot) { onChange?() }
    }

    private func write(_ snapshot: Snapshot) -> Bool {
        do {
            let data = try JSONEncoder().encode(snapshot)
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            return true
        } catch {
            CrashLog.warn("Не удалось записать плейлисты")
            return false
        }
    }

    // MARK: - Синк (`Core/Sync/PlaylistSync.swift`)

    /// Любое изменение — журнал синка сверяет снимок (`SyncService.noteLocalChange`).
    @ObservationIgnored var onChange: (@MainActor () -> Void)?

    /// Пришло с другого устройства: заменить плейлисты `upsert` целиком (новые встают по `createdAt`, новые
    /// сверху), убрать `remove`. Одна запись файла на всю пачку — 400 треков с ПК не пишутся 400 раз.
    @discardableResult
    func applySynced(upsert: [SonarPlaylist], remove: Set<String> = [], conflicts: [SonarPlaylist] = []) -> Bool {
        guard !upsert.isEmpty || !remove.isEmpty || !conflicts.isEmpty else { return true }
        guard !degraded else { return false }
        let session = ListeningSession.current
        var backups: [PlaylistVersion] = []
        var receipts = imports
        let owner = ImportReceipt.currentOwner
        let stamp = now()
        for id in remove {
            receipts[id] = nil
            if let owner, let current = playlist(id), current.owner == nil, !current.isCollab {
                backups.append(.init(current, owner: owner, kind: .beforeSync, savedAt: stamp))
            }
        }
        var list = playlists.filter { !remove.contains($0.id) }
        for var playlist in upsert {
            playlist.removedSlots = nil
            if let index = list.firstIndex(where: { $0.id == playlist.id }) {
                let old = list[index]
                if let owner, old.owner == nil, !old.isCollab, !PlaylistVersion.same(old, playlist) {
                    backups.append(.init(old, owner: owner, kind: .beforeSync, savedAt: stamp))
                }
                if playlist.isCollab || playlist.owner != nil || playlist.sourceRef != list[index].sourceRef ||
                    playlist.createdAt != list[index].createdAt {
                    receipts[playlist.id] = nil
                } else {
                    receipts[playlist.id]?.observe(list[index], playlist)
                }
                list[index] = playlist
            } else {
                let at = list.firstIndex { $0.createdAt < playlist.createdAt } ?? list.count
                list.insert(playlist, at: at)
            }
        }
        for remote in conflicts {
            guard let owner, let current = playlist(remote.id), current.owner == nil, !current.isCollab,
                  remote.owner == nil, !remote.isCollab, remote.createdAt == current.createdAt,
                  !PlaylistVersion.same(current, remote) else { continue }
            backups.append(.init(remote, owner: owner, kind: .conflict, savedAt: stamp))
        }
        let versions = addingVersions(backups)
        guard session == .current else { return false }
        guard list != playlists || versions != history || receipts != imports else {
            ListShareLive.shared.flushPending()
            return true
        }
        let snapshot = Snapshot(playlists: list, albums: albums, artists: artists, imports: receipts, versions: versions)
        guard write(snapshot) else { return false }
        history = versions
        imports = receipts
        if list != playlists {
            playlists = list
            onChange?()
        }
        // правка с другого устройства обновляет живую ссылку (для нерасшаренных `edited` ничего не делает);
        // синк пришёл — значит, сеть вернулась: пропущенное раньше уходит
        for id in remove { ListShareLive.shared.forget(id) }
        for playlist in upsert { ListShareLive.shared.edited(playlist.id) }
        ListShareLive.shared.flushPending()
        return true
    }

    /// Пришло с другого устройства (`like` с `kind` album / artist): вставить или обновить, убрать по ключу.
    /// Порядок — по `addedAt` убыванию. Одна запись файла на пачку; ничего не поменялось — файл не пишется.
    /// Чего нет в пачке, не удаляется: удаляет только явный `remove*`.
    func applySynced(albums upsertAlbums: [SavedAlbum] = [], removeAlbums: Set<String> = [],
                     artists upsertArtists: [FollowedArtist] = [], removeArtists: Set<String> = []) {
        var newAlbums = albums.filter { !removeAlbums.contains($0.album.ref) }
        for item in upsertAlbums {
            // существующую убираем и ставим заново: новое `addedAt` меняет место в списке
            newAlbums.removeAll { $0.album.ref == item.album.ref }
            let at = newAlbums.firstIndex { $0.addedAt < item.addedAt } ?? newAlbums.count
            newAlbums.insert(item, at: at)
        }
        var newArtists = artists.filter { !removeArtists.contains($0.artist.ref) }
        for item in upsertArtists {
            newArtists.removeAll { $0.artist.ref == item.artist.ref }
            let at = newArtists.firstIndex { $0.addedAt < item.addedAt } ?? newArtists.count
            newArtists.insert(item, at: at)
        }
        guard newAlbums != albums || newArtists != artists else { return }
        albums = newAlbums
        artists = newArtists
        save()
    }
}

/// Длительность списка, как `durationText` на ПК (`lib/format.ts`): «51 мин», «6 часов 51 мин».
enum PlaylistDuration {
    /// Часы и минуты из миллисекунд (минуты округлены).
    static func parts(ms: Int) -> (hours: Int, minutes: Int) {
        let total = Int((Double(max(0, ms)) / 60_000).rounded())
        return (total / 60, total % 60)
    }

    @MainActor
    static func text(ms: Int) -> String {
        let (h, m) = parts(ms: ms)
        let minutes = t("{m} мин", ["m": String(m)])
        guard h > 0 else { return minutes }
        let hours = "\(h) " + tn(h, "час", "часа", "часов")
        return m > 0 ? hours + " " + minutes : hours
    }
}
