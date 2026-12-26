import Foundation

// Перенос плейлиста или альбома по ссылке (docs/NEXT_PROMPT.md, этап 5; FIXES Э7 п. 1). Порт ПК: `services/import.rs`
// (чтение источника, шаги сверки, отмена) и `lib/import.ts` (сводка «Нашлось N из M», треки нового плейлиста,
// запрос «Искать вручную») — **правила менять в обоих местах** (и в Android `core/importer/PlaylistImport.kt`). Сверка пары одного трека — `PlaylistImportMatcher.swift`
// (оценка «название / исполнитель / длительность» — `TrackMatch`, порт `providers/matching.rs`).
//
// Прогресс — `AsyncStream<ImportEvent>`: сначала шапка и треки источника, потом шаг на каждый трек (в любом порядке,
// по `parallel` сразу), в конце `finished`. Остановка — отмена задачи, которая читает поток (`onTermination`).
//
// Чего нет на iPhone: Apple Music (страницу плейлиста читает только ПК, `providers/apple.rs`) — отказ строкой
// «Apple Music: перенос плейлиста по ссылке пока только на ПК», запись в docs/PLATFORMS.md.

/// Откуда переносим: шапка экрана (`ImportHead` в `services/import.rs`; Apple Music на iPhone нет).
struct ImportHead: Sendable, Equatable {
    var service: ServiceID
    var album: Bool
    var title: String
    var owner: String
    var coverURL: String?
    /// Сколько треков в источнике.
    var total: Int
    /// ref плейлиста или альбома сервиса — `sourceRef` нового плейлиста.
    var source: String
}

/// Прочитанный источник: шапка и треки по порядку.
struct ImportSource: Sendable, Equatable {
    var head: ImportHead
    var tracks: [Track]
}

/// Что вышло с треком (`StepStatus`).
enum ImportStatus: String, Sendable, Equatable {
    /// Трек сервиса, который сам играет в Sonar, — без поиска.
    case kept
    /// Нашлась пара в другом сервисе.
    case found
    /// Пары нет ни в одном подключённом сервисе.
    case missing
}

/// Шаг сверки: трек `index` источника и что с ним.
struct ImportStep: Sendable, Equatable {
    var index: Int
    var status: ImportStatus
    /// Что попадёт в плейлист: сам трек (`kept`) или найденная пара (`found`).
    var track: Track?
    /// Другие доступные треки из уже полученной выдачи. Выбор пользователя не меняет этот шаг.
    var alternatives: [Track] = []
}

/// События потока прогресса (`import:progress` на ПК).
enum ImportEvent: Sendable, Equatable {
    case head(ImportHead, [Track])
    case step(ImportStep)
    /// Источник не прочитался (текст — как есть, экран переводит его через `t`).
    case failed(String)
    /// Все треки сверены.
    case finished
}

/// Состояние экрана: шапка, треки источника и шаги (`nil` — трек ещё ищется). Меняется только копией.
struct ImportState: Sendable, Equatable {
    var head: ImportHead?
    var tracks: [Track] = []
    var steps: [ImportStep?] = []
    /// Две строки с одинаковым ref могут требовать разных версий. Новая шапка сбрасывает решения.
    private(set) var manual: [Int: Track] = [:]

    static let empty = ImportState()

    nonisolated func choosing(_ ref: String?, at index: Int) -> ImportState {
        guard steps.indices.contains(index), let step = steps[index], step.status != .kept else { return self }
        var next = self
        if let ref {
            guard let choice = step.alternatives.first(where: { $0.ref == ref && $0.available }) else { return self }
            next.manual[index] = choice
        } else {
            next.manual[index] = nil
        }
        return next
    }

    /// Строка, сводка и сохранение применяют одно и то же решение.
    nonisolated func resolvedStep(at index: Int) -> ImportStep? {
        guard steps.indices.contains(index), var step = steps[index] else { return nil }
        if let choice = manual[index] {
            step.status = .found
            step.track = choice
        }
        return step
    }

    /// Новое состояние после события (`applyProgress`).
    nonisolated func applying(_ event: ImportEvent) -> ImportState {
        switch event {
        case let .head(head, tracks):
            return ImportState(head: head, tracks: tracks, steps: Array(repeating: nil, count: tracks.count))
        case let .step(step):
            guard steps.indices.contains(step.index) else { return self }
            var next = self
            next.steps[step.index] = step
            return next
        case .failed, .finished:
            return self
        }
    }
}

/// Сводка для верха экрана (`ImportSummary`).
struct ImportSummary: Sendable, Equatable {
    /// Сколько треков уже проверено.
    var checked: Int
    /// Нашлось: свои треки играющих сервисов + найденные пары.
    var matched: Int
    /// Сколько треков прочитано из источника.
    var total: Int
    /// Номера ненайденных треков по порядку.
    var missing: [Int]
    var done: Bool
}

/// Где искать пары и откуда читать источник. В приложении — `CoreImportBackend` (MusicCore), в тестах — заглушка.
protocol ImportBackend: Sendable {
    /// Ссылка SoundCloud → что за ней (адрес — имя, а не id, узнать можно только у API).
    func resolve(_ raw: String) async throws -> LinkItem
    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track])
    func album(_ ref: String) async throws -> (album: Album, tracks: [Track])
    /// Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас.
    func order() async -> [ServiceID]
    /// Выдача поиска сервиса по запросу (не больше `PlaylistImport.searchLimit`).
    func search(_ query: String, in service: ServiceID) async throws -> [Track]
}

enum PlaylistImport {
    /// Сколько треков ищется одновременно: быстрее, но без лишней нагрузки на поиск сервисов.
    static let parallel = 4
    /// Сколько найденных треков сверять на каждый запрос (`SEARCH_LIMIT` в `services/fallback.rs`).
    static let searchLimit = 8
    /// Отказ для ссылок Apple Music (есть только на ПК); строка есть в словарях.
    static let appleRefusal = "Apple Music: перенос плейлиста по ссылке пока только на ПК"

    // MARK: - Что за ссылка

    /// Куда ведёт введённая строка (порт `import_source` до похода в сеть).
    enum Target: Sendable, Equatable {
        /// Готовый ref плейлиста или альбома сервиса.
        case collection(String)
        /// Ссылка SoundCloud: плейлист это или альбом, скажет API.
        case soundCloud(String)
        /// Apple Music: на iPhone не читается.
        case apple
        /// Не ссылка музыкального сервиса.
        case notLink
        /// Ссылка на трек или исполнителя.
        case notCollection
    }

    nonisolated static func target(_ raw: String) -> Target {
        let raw = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let parsed = ServiceRegistry.parse(ref: raw), isCollection(parsed.kind) { return .collection(raw) }
        guard let link = ServiceLink.parse(raw) else { return .notLink }
        switch link {
        case .apple:
            return .apple
        case let .ref(ref):
            guard let parsed = ServiceRegistry.parse(ref: ref), isCollection(parsed.kind) else { return .notCollection }
            return .collection(ref)
        case .soundCloud:
            return .soundCloud(raw)
        }
    }

    private nonisolated static func isCollection(_ kind: RefKind) -> Bool {
        kind == .playlist || kind == .album
    }

    // MARK: - Чтение источника

    /// Прочитать источник по ссылке (или по готовому ref плейлиста / альбома сервиса).
    nonisolated static func source(_ raw: String, backend: any ImportBackend) async throws -> ImportSource {
        switch target(raw) {
        case .notLink:
            throw ServiceError(message: "Это не ссылка на плейлист или альбом")
        case .notCollection:
            throw ServiceError(message: "Перенести можно только плейлист или альбом")
        case .apple:
            throw ServiceError(message: appleRefusal)
        case let .collection(ref):
            return try await collection(ref, backend: backend)
        case .soundCloud:
            switch try await backend.resolve(raw.trimmingCharacters(in: .whitespacesAndNewlines)) {
            case let .playlist(playlist): return try await collection(playlist.ref, backend: backend)
            case let .album(album): return try await collection(album.ref, backend: backend)
            case .track, .artist: throw ServiceError(message: "Перенести можно только плейлист или альбом")
            }
        }
    }

    /// Плейлист или альбом сервиса по ref.
    private nonisolated static func collection(_ ref: String, backend: any ImportBackend) async throws -> ImportSource {
        guard let parsed = ServiceRegistry.parse(ref: ref) else { throw ServiceError(message: "Неверная ссылка \(ref)") }
        let service = parsed.info.id
        switch parsed.kind {
        case .playlist:
            let page = try await backend.playlist(ref)
            let head = ImportHead(service: service, album: false, title: page.head.title, owner: page.head.owner,
                                  coverURL: page.head.coverURL, total: page.tracks.count, source: ref)
            return ImportSource(head: head, tracks: page.tracks)
        case .album:
            let page = try await backend.album(ref)
            let head = ImportHead(service: service, album: true, title: page.album.title, owner: page.album.artist,
                                  coverURL: page.album.coverURL, total: page.tracks.count, source: ref)
            return ImportSource(head: head, tracks: page.tracks)
        case .track, .artist:
            throw ServiceError(message: "Перенести можно только плейлист или альбом")
        }
    }

    // MARK: - Прогресс

    /// Читает источник, потом ищет пары (по `parallel` сразу) и сообщает о каждом шаге. Закрыли поток или отменили
    /// читающую задачу — остальные треки не ищутся (`cancel` на ПК).
    nonisolated static func events(_ raw: String, backend: any ImportBackend, parallel: Int = PlaylistImport.parallel) -> AsyncStream<ImportEvent> {
        AsyncStream { continuation in
            let task = Task {
                do {
                    let source = try await Self.source(raw, backend: backend)
                    guard !Task.isCancelled else { return continuation.finish() }
                    continuation.yield(.head(source.head, source.tracks))
                    let order = await backend.order()
                    await Self.matchAll(source.tracks, order: order, backend: backend, parallel: parallel) { step in
                        continuation.yield(.step(step))
                    }
                    if !Task.isCancelled { continuation.yield(.finished) }
                } catch {
                    if !Task.isCancelled { continuation.yield(.failed(error.localizedDescription)) }
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    /// Сверить все треки по `parallel` сразу, каждый шаг — в `onStep` по мере готовности. Отменённая задача больше
    /// не ищет: готовые шаги уже отданы.
    /// `isolation` — изоляция вызывающего: группа и `onStep` живут в ней, поэтому `onStep` не обязан быть `@Sendable`.
    static func matchAll(_ tracks: [Track], order: [ServiceID], backend: any ImportBackend, parallel: Int,
                                     isolation: isolated (any Actor)? = #isolation,
                                     onStep: (ImportStep) -> Void) async {
        await withTaskGroup(of: ImportStep?.self) { group in
            var next = 0
            while next < min(max(parallel, 1), tracks.count) {
                let (index, track) = (next, tracks[next])
                group.addTask { await ImportMatcher.match(track, index: index, order: order, backend: backend) }
                next += 1
            }
            while let done = await group.next() {
                if let done { onStep(done) }
                guard next < tracks.count, !Task.isCancelled else { continue }
                let (index, track) = (next, tracks[next])
                group.addTask { await ImportMatcher.match(track, index: index, order: order, backend: backend) }
                next += 1
            }
        }
    }

    // MARK: - Сводка и результат (`lib/import.ts`)

    nonisolated static func summary(_ state: ImportState) -> ImportSummary {
        let steps = state.steps.indices.compactMap { state.resolvedStep(at: $0) }
        let missing = steps.filter { $0.status == .missing }.map(\.index).sorted()
        return ImportSummary(checked: steps.count, matched: steps.count - missing.count, total: state.tracks.count,
                             missing: missing, done: state.head != nil && steps.count == state.tracks.count)
    }

    /// Треки нового плейлиста: по порядку источника, без повторов (две строки могли найти один трек).
    nonisolated static func importTracks(_ state: ImportState) -> [Track] {
        var seen = Set<String>()
        return state.steps.indices.compactMap { state.resolvedStep(at: $0)?.track }.filter { seen.insert($0.ref).inserted }
    }

    /// Источник отдал не все треки: сколько не прочиталось (на iPhone источники отдают всё — обычно 0).
    nonisolated static func unreadCount(_ state: ImportState) -> Int {
        state.head.map { max(0, $0.total - state.tracks.count) } ?? 0
    }

    /// Запрос «Искать вручную»: «исполнитель название» без лишних пробелов (`servicesQuery`).
    nonisolated static func manualQuery(_ track: Track) -> String {
        "\(track.artist) \(track.title)".split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    /// Доля проверенного для полоски прогресса, 0…1.
    nonisolated static func progressShare(_ summary: ImportSummary) -> Double {
        summary.total > 0 ? Double(summary.checked) / Double(summary.total) : (summary.done ? 1 : 0)
    }

    /// В строке показать пару другого сервиса: найдена и это не тот же трек (`pairOf` в `ImportPage.svelte`).
    nonisolated static func pair(_ step: ImportStep?, for source: Track) -> Track? {
        guard let step, step.status == .found, let track = step.track, track.ref != source.ref else { return nil }
        return track
    }
}

// MARK: - MusicCore

extension MusicCore {
    /// Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас (`import_order`).
    func importOrder() -> [ServiceID] {
        fallback.order.filter { canSearch($0) }
    }
}

/// Источник и поиск импорта — настоящие сервисы телефона (`MusicCore`, их клиенты ходят через `Net.configuration`).
struct CoreImportBackend: ImportBackend {
    func resolve(_ raw: String) async throws -> LinkItem {
        try await MusicCore.shared.resolveLink(raw)
    }

    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track]) {
        try await MusicCore.shared.playlist(ref)
    }

    func album(_ ref: String) async throws -> (album: Album, tracks: [Track]) {
        try await MusicCore.shared.album(ref)
    }

    func order() async -> [ServiceID] {
        await MusicCore.shared.importOrder()
    }

    func search(_ query: String, in service: ServiceID) async throws -> [Track] {
        guard let target = Service(id: service) else { return [] }
        return try await MusicCore.shared.search(query, in: target, limit: PlaylistImport.searchLimit)
    }
}
