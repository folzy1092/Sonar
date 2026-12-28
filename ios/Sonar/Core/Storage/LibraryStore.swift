import Foundation
import Observation

/// Медиатека на устройстве: Любимые (новые сверху, порядок можно менять),
/// 👎 «Не интересно» (`wave_dislikes`: трек не попадёт в подборки, волну и «Авто похожие») и
/// звук трека «Для этого трека» (`track_prefs.sound_json`, `TrackSound`). Хранится в SQLite по DB.md (`LibraryDB`,
/// `library.sqlite` рядом с прежним файлом); старый `library.json` при первом запуске переезжает в базу и остаётся
/// копией `library.json.migrated`. Базу не открыть — работаем по-старому, на JSON.
/// Зеркало на Android — `android/.../core/storage/LibraryStore.kt` / `LibraryDB.kt`; схема — `docs/DB.md`, менять во всех местах.
@MainActor
@Observable
final class LibraryStore {
    static let shared = LibraryStore()

    private(set) var liked: [Track] = []
    private(set) var likedRefs: Set<String> = []
    /// ref → звук трека («Для этого трека» в листе скорости). Остальные треки — по общим настройкам.
    private(set) var sounds: [String: TrackSound] = [:]
    /// ref → «Играть из» (`TrackSourcePlan`): сервис, закреплённый за треком. Нет записи — «Авто».
    private(set) var sources: [String: ServiceID] = [:]
    /// ref → свои теги настроения (`TrackMoods`): «Бег», «Ночь»… Волна и умные плейлисты верят им сильнее жанра.
    private(set) var moods: [String: [String]] = [:]
    /// 👎 — ref треков «Не интересно».
    private(set) var disliked: Set<String> = []
    /// ref → когда лайкнут (мс с 1970) — для умных плейлистов («Новое в Любимых»). Перетаскивание его не
    /// меняет; лайкнутые до появления поля даты не имеют (условие «добавлен за N дней» их не берёт).
    private(set) var likedAt: [String: Int] = [:]

    /// Прежний формат (`library.json`) — читается для переезда и как запасной путь без SQLite.
    private struct Snapshot: Codable {
        var liked: [Track]
        /// Старый файл: только «Запомнить скорость» — переносится в `sounds` (скорость, тон сохраняется).
        var speeds: [String: Float]?
        var sounds: [String: TrackSound]?
        /// ref → ключ сервиса «Играть из»; нет в старом файле — пусто.
        var sources: [String: String]?
        var moods: [String: [String]]?
        /// Нет в старом файле — пусто.
        var disliked: [String]?
        var likedAt: [String: Int]?
        /// true — файл написан этой сборкой без базы (может быть неполным): при открытии базы он только дописывает
        /// новое. Нет поля — файл старой сборки, он полный и заменяет базу (откат и снова обновление).
        var degraded: Bool?

        var rows: LibraryDB.Rows {
            var sounds = (speeds ?? [:]).compactMapValues { TrackSound(rate: Double($0)) }
            for (ref, sound) in self.sounds ?? [:] { sounds[ref] = sound }
            return LibraryDB.Rows(liked: liked, likedAt: likedAt ?? [:], sounds: sounds,
                                  sources: sources ?? [:], moods: moods ?? [:], disliked: disliked ?? [])
        }
    }

    @ObservationIgnored private let file: URL
    @ObservationIgnored private let db: LibraryDB?
    /// Базу открыть не удалось — медиатека живёт в JSON (`library.json`, а если его уже нет — `.migrated`).
    /// Такая медиатека может быть неполной, поэтому синк её снимок не снимает (`canScan` адаптеров), иначе пустая
    /// медиатека разослала бы удаление всех Любимых. То же, если база открылась, но не дочиталась (`loadFailed`).
    var degraded: Bool { db == nil || loadFailed }
    /// База открылась, но картина неполная: запрос чтения не дошёл до конца (ошибка шага посреди списка, защита данных до
    /// первой разблокировки…), слияние со старым JSON не записалось или треки пришлось собрать из столбцов (нет artists,
    /// album, url, tags — как правка они затёрли бы полные данные на сервере). В памяти — то, что есть. Пока флаг стоит, `save()` базу не трогает
    /// (она заменяется снимком целиком и стёрла бы недочитанное) — пишет JSON с `degraded`, его при следующем
    /// запуске с живой базой `merge` только допишет. До перезапуска не снимается.
    @ObservationIgnored private(set) var loadFailed = false
    /// Часы — тесты подставляют свои.
    @ObservationIgnored var now: () -> Int = { Int(Date().timeIntervalSince1970 * 1000) }

    /// `file` — прежний `library.json`; база — `library.sqlite` в той же папке.
    init(file: URL? = nil) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let file = file ?? base.appendingPathComponent("Sonar/library.json")
        self.file = file
        db = LibraryDB(url: Self.databaseURL(for: file))
        let legacy = Self.readJSON(file)
        guard let db else {
            if let rows = (legacy ?? Self.readJSON(Self.migratedURL(for: file)))?.rows { apply(rows) }
            return
        }
        var loaded = db.load()
        if let legacy {
            // JSON запуска без базы может быть неполным — он только дописывает новое; JSON старой сборки — полный
            let rows = legacy.degraded == true ? Self.merge(loaded.rows, legacy.rows) : legacy.rows
            if loaded.complete, db.save(rows) {
                Self.retire(file)
                let reread = db.load()
                // повторное чтение оборвалось — в памяти полное слияние, а не обрезанный список
                loaded = reread.complete ? reread : LibraryDB.Loaded(rows: rows, complete: false, rebuilt: reread.rebuilt)
            } else {
                // база не дочиталась или слияние в неё не записалось: файл не убираем — он единственная копия нового,
                // в памяти полное слияние, а не неполные строки базы; неполная картина — синк на паузе
                loaded = LibraryDB.Loaded(rows: rows, complete: false, rebuilt: loaded.rebuilt)
            }
        }
        // трек, собранный из столбцов, урезан (нет artists, album, url, tags): такая медиатека — тоже неполная
        if !loaded.complete || loaded.rebuilt > 0 {
            loadFailed = true
            CrashLog.warn("Медиатека: база не дочитана или с битыми треками (из столбцов собрано \(loaded.rebuilt)) — синк медиатеки на паузе до перезапуска")
        }
        apply(loaded.rows)
    }

    private static func readJSON(_ url: URL) -> Snapshot? {
        (try? Data(contentsOf: url)).flatMap { try? JSONDecoder().decode(Snapshot.self, from: $0) }
    }

    /// База побеждает, из JSON — только то, чего в базе нет (лайки — в конец, в порядке JSON).
    static func merge(_ stored: LibraryDB.Rows, _ legacy: LibraryDB.Rows) -> LibraryDB.Rows {
        let known = Set(stored.liked.map(\.ref))
        let disliked = Set(stored.disliked)
        return LibraryDB.Rows(
            liked: stored.liked + legacy.liked.filter { !known.contains($0.ref) },
            likedAt: stored.likedAt.merging(legacy.likedAt) { a, _ in a },
            sounds: stored.sounds.merging(legacy.sounds) { a, _ in a },
            sources: stored.sources.merging(legacy.sources) { a, _ in a },
            moods: stored.moods.merging(legacy.moods) { a, _ in a },
            disliked: stored.disliked + legacy.disliked.filter { !disliked.contains($0) })
    }

    static func databaseURL(for file: URL) -> URL {
        file.deletingPathExtension().appendingPathExtension("sqlite")
    }

    static func migratedURL(for file: URL) -> URL {
        file.appendingPathExtension("migrated")
    }

    /// JSON переехал в базу — убрать с дороги, но оставить копию (откат на старую сборку, разбор жалоб).
    private static func retire(_ file: URL) {
        let backup = migratedURL(for: file)
        try? FileManager.default.removeItem(at: backup)
        try? FileManager.default.moveItem(at: file, to: backup)
    }

    private func apply(_ rows: LibraryDB.Rows) {
        liked = rows.liked
        likedRefs = Set(rows.liked.map(\.ref))
        sounds = rows.sounds.compactMapValues { $0.normalized() }
        sources = rows.sources.compactMapValues { TrackSourcePlan.pin($0) }
        moods = Self.cleanMoods(rows.moods)
        disliked = Set(rows.disliked)
        likedAt = rows.likedAt.filter { likedRefs.contains($0.key) }
    }

    func isLiked(_ track: Track) -> Bool {
        likedRefs.contains(track.ref)
    }

    /// Только локальный «Тест Free». Повторный импорт снимка и отмена удаления остаются доступны.
    @ObservationIgnored var testingFree: () -> Bool = { false }
    @ObservationIgnored var likesFull: () -> Void = {}

    private func roomForLikes(_ count: Int) -> Bool {
        guard testingFree(), likedRefs.count + count > 500 else { return true }
        likesFull()
        return false
    }

    /// Сохраняем выборку целиком. Повторный ref не переключает первое вхождение обратно.
    func addLikes(_ tracks: [Track]) -> Int? {
        var known = likedRefs
        let adding = tracks.filter { known.insert($0.ref).inserted }
        guard !adding.isEmpty else { return 0 }
        guard roomForLikes(adding.count) else { return nil }
        for track in adding.reversed() { likedAt[track.ref] = now() }
        liked = adding + liked
        likedRefs = known
        save()
        return adding.count
    }

    func toggleLike(_ track: Track) {
        if likedRefs.contains(track.ref) {
            liked.removeAll { $0.ref == track.ref }
            likedRefs.remove(track.ref)
            likedAt[track.ref] = nil
        } else {
            guard roomForLikes(1) else { return }
            liked.insert(track, at: 0)
            likedRefs.insert(track.ref)
            likedAt[track.ref] = now()
        }
        save()
    }

    /// Убрать из Любимых сразу несколько (режим редактирования).
    func removeLiked(_ refs: Set<String>) {
        guard !refs.isEmpty else { return }
        liked.removeAll { refs.contains($0.ref) }
        likedRefs.subtract(refs)
        likedAt = likedAt.filter { !refs.contains($0.key) }
        save()
    }

    /// One edit-save, including reordering: keep the current rows and dates of every surviving like.
    func applyEditedLikes(_ rows: [Track], removedRefs: Set<String>) {
        guard rows != liked else { return }
        liked = rows
        likedRefs.subtract(removedRefs)
        for ref in removedRefs { likedAt.removeValue(forKey: ref) }
        save()
    }

    /// Что ушло из Любимых целиком (ни одной копии не осталось) при последнем `removeLikedAt`, и когда это было
    /// лайкнуто — чтобы «Отменить» вернула прежнюю дату, а не новую.
    @ObservationIgnored private var undoGone: Set<String> = []
    @ObservationIgnored private var undoDates: [String: Int] = [:]

    /// «Найти дубли» в Любимых: убрать треки по местам (`PlaylistMath.removing`) — другие копии того же ref остаются.
    /// Возвращает убранное; с ним `restoreLiked` вернёт треки на те же места.
    @discardableResult
    func removeLikedAt(_ spots: [PlaylistSpot]) -> [PlaylistSpot] {
        let result = PlaylistMath.removing(spots, from: liked)
        guard !result.removed.isEmpty else { return [] }
        liked = result.list
        likedRefs = Set(result.list.map(\.ref))
        let gone = Set(result.removed.map(\.track.ref)).subtracting(likedRefs)
        undoGone = gone
        undoDates = likedAt.filter { gone.contains($0.key) }
        likedAt = likedAt.filter { likedRefs.contains($0.key) }
        save()
        return result.removed
    }

    /// «Отменить» после `removeLikedAt`: треки встают на прежние места, дата лайка — прежняя. Трек, который тем
    /// временем снова лайкнули, второй раз не добавляется. Возвращает, сколько вернулось.
    @discardableResult
    func restoreLiked(_ spots: [PlaylistSpot]) -> Int {
        let again = likedRefs.intersection(undoGone)
        let fresh = spots.filter { !again.contains($0.track.ref) }
        guard !fresh.isEmpty else { return 0 }
        liked = PlaylistMath.restoring(fresh, into: liked)
        likedRefs = Set(liked.map(\.ref))
        for spot in fresh {
            if let date = undoDates[spot.track.ref], likedAt[spot.track.ref] == nil { likedAt[spot.track.ref] = date }
        }
        undoGone.subtract(fresh.map(\.track.ref))
        for spot in fresh { undoDates[spot.track.ref] = nil }
        save()
        return fresh.count
    }

    /// Перетаскивание в Любимых — те же правила, что у SwiftUI `onMove`.
    func moveLiked(fromOffsets: IndexSet, toOffset: Int) {
        let moved = ListMath.move(liked, fromOffsets: fromOffsets, toOffset: toOffset)
        guard moved != liked else { return }
        liked = moved
        save()
    }

    func isDisliked(_ ref: String) -> Bool {
        disliked.contains(ref)
    }

    /// 👎 «Не интересно»; повторно — вернуть. Из Любимых трек не убирается: это разные списки.
    func toggleDislike(_ track: Track) {
        if disliked.contains(track.ref) {
            disliked.remove(track.ref)
        } else {
            disliked.insert(track.ref)
        }
        save()
    }

    func sound(for ref: String) -> TrackSound? {
        sounds[ref]
    }

    /// Запомнить звук для трека; nil — забыть (трек снова по общим настройкам).
    func rememberSound(_ sound: TrackSound?, for ref: String) {
        let sound = sound?.normalized()
        guard sounds[ref] != sound else { return }
        sounds[ref] = sound
        save()
    }

    func source(for ref: String) -> ServiceID? {
        sources[ref]
    }

    /// «Играть из»: закрепить сервис за треком; nil — «Авто». Сервис без потока не закрепляется.
    func rememberSource(_ service: ServiceID?, for ref: String) {
        let service = TrackSourcePlan.pin(service?.rawValue)
        guard sources[ref] != service else { return }
        sources[ref] = service
        save()
        // в кэше лежит звук прежнего сервиса — убрать копию, следующий запуск возьмёт из выбранного
        Task { await TrackCache.shared.remove(ref) }
    }

    func moods(for ref: String) -> [String] {
        moods[ref] ?? []
    }

    /// Свои теги настроения трека; пустой список — снять все.
    func rememberMoods(_ keys: [String], for ref: String) {
        let keys = TrackMoods.normalize(keys)
        guard moods(for: ref) != keys else { return }
        moods[ref] = keys.isEmpty ? nil : keys
        save()
    }

    private static func cleanMoods(_ raw: [String: [String]]) -> [String: [String]] {
        raw.mapValues(TrackMoods.normalize).filter { !$0.value.isEmpty }
    }

    /// Добитые обложка и длина (`TrackBackfill`): только у треков, что ещё в Любимых; уходит синком как обычная правка.
    func fillMeta(_ tracks: [Track]) {
        let fresh = Dictionary(tracks.map { ($0.ref, $0) }, uniquingKeysWith: { first, _ in first })
        let updated = liked.map { old in fresh[old.ref].map { TrackBackfill.merge(old, $0) } ?? old }
        guard updated != liked else { return }
        liked = updated
        save()
    }

    private func save() {
        let rows = LibraryDB.Rows(liked: liked, likedAt: likedAt, sounds: sounds, sources: sources.mapValues(\.rawValue),
                                  moods: moods, disliked: disliked.sorted())
        if let db, !loadFailed {
            db.save(rows)
        } else {
            saveJSON(rows)
        }
        onChange?()
    }

    private func saveJSON(_ rows: LibraryDB.Rows) {
        let snapshot = Snapshot(liked: rows.liked, speeds: nil, sounds: rows.sounds, sources: rows.sources,
                                moods: rows.moods, disliked: rows.disliked, likedAt: rows.likedAt, degraded: true)
        guard let data = try? JSONEncoder().encode(snapshot) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }

    // MARK: - Синк (`Core/Sync/StoreAdapters.swift`)

    /// Любое изменение медиатеки — журнал синка сверяет снимок (`SyncService.noteLocalChange`).
    @ObservationIgnored var onChange: (@MainActor () -> Void)?

    /// Пришло с другого устройства: заменить списки целиком (nil — не трогать). `likedAt` — даты новых лайков;
    /// у оставшихся в Любимых даты сохраняются.
    func applySynced(liked: [Track]? = nil, disliked: Set<String>? = nil, sounds: [String: TrackSound]? = nil,
                     sources: [String: ServiceID]? = nil, moods: [String: [String]]? = nil,
                     likedAt: [String: Int] = [:]) {
        if let liked {
            self.liked = liked
            likedRefs = Set(liked.map(\.ref))
        }
        self.likedAt = self.likedAt.merging(likedAt) { _, new in new }.filter { likedRefs.contains($0.key) }
        if let disliked { self.disliked = disliked }
        if let sounds { self.sounds = sounds }
        if let sources {
            // в автокэше лежит звук прежнего сервиса — убрать копии треков, у которых «Играть из» поменялось (в т.ч. сняли)
            let changed = Set(self.sources.keys).union(sources.keys).filter { self.sources[$0] != sources[$0] }
            self.sources = sources
            for ref in changed { Task { await TrackCache.shared.remove(ref) } }
        }
        if let moods { self.moods = Self.cleanMoods(moods) }
        save()
    }
}

/// Списки без SwiftUI (`Array.move(fromOffsets:toOffset:)` есть только в нём, а ядро гоняется и на Linux).
enum ListMath {
    /// Как `MutableCollection.move` из SwiftUI: элементы с позиций `offsets` встают перед элементом,
    /// который до переноса стоял на `destination` (`count` — в конец), сохраняя свой порядок.
    static func move<T>(_ array: [T], fromOffsets offsets: IndexSet, toOffset destination: Int) -> [T] {
        let valid: [Int] = offsets.filter { array.indices.contains($0) }
        guard !valid.isEmpty else { return array }
        let skip = Set(valid)
        let picked = valid.map { array[$0] }
        let before = valid.filter { $0 < destination }.count
        var rest = array.enumerated().filter { !skip.contains($0.offset) }.map(\.element)
        let at = max(0, min(destination - before, rest.count))
        rest.insert(contentsOf: picked, at: at)
        return rest
    }
}

extension LibraryStore {
    /// Одна транзакция на все проверенные изменения. При отказе база и память остаются в прежнем состоянии.
    func applyBatch(_ rows: [LibraryBatch.Row]) -> Bool {
        guard let db, !loadFailed else { return false }
        var tags = moods
        var pins = sources
        var changedSources = [String]()
        for row in rows {
            guard row.state == .ready else { return false }
            switch (row.before, row.after) {
            case let (.moods(old), .moods(new)):
                guard moods(for: row.id) == old, TrackMoods.normalize(new) == new else { return false }
                tags[row.id] = new.isEmpty ? nil : new
            case let (.pin(old), .pin(new)):
                guard source(for: row.id) == old, TrackSourcePlan.pin(new?.rawValue) == new else { return false }
                pins[row.id] = new
                changedSources.append(row.id)
            default: return false
            }
        }
        let data = LibraryDB.Rows(liked: liked, likedAt: likedAt, sounds: sounds, sources: pins.mapValues(\.rawValue),
                                  moods: tags, disliked: disliked.sorted())
        guard db.save(data) else { return false }
        moods = tags
        sources = pins
        onChange?()
        if !changedSources.isEmpty {
            Task { for ref in changedSources { await TrackCache.shared.remove(ref) } }
        }
        return true
    }
}
