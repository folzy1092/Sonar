import Foundation

// Перенос плейлиста или альбома по ссылке (docs/NEXT_PROMPT.md, этап 5; FIXES Э7 п. 1). Порт ПК: `services/import.rs`
// (чтение источника, шаги сверки, отмена) и `lib/import.ts` (сводка «Нашлось N из M», треки нового плейлиста,
// запрос «Искать вручную») — **правила менять в обоих местах** (и в Android `core/importer/PlaylistImport.kt`). Сверка пары одного трека — `PlaylistImportMatcher.swift`
// (оценка «название / исполнитель / длительность» — `TrackMatch`, порт `providers/matching.rs`).
//
// Прогресс — `AsyncStream<ImportEvent>`: сначала шапка и треки источника, потом шаг на каждый трек (в любом порядке,
// по `parallel` сразу), в конце `finished`. Остановка — отмена задачи, которая читает поток (`onTermination`).
//
/// A catalogue-only source has no playable ServiceID. Older checkpoints retain their service value.
struct ImportHead: Codable, Sendable, Equatable {
    var service: ServiceID?
    var album: Bool
    var title: String
    var owner: String
    var coverURL: String?
    /// Сколько треков в источнике.
    var total: Int
    /// ref плейлиста или альбома сервиса — `sourceRef` нового плейлиста.
    var source: String
    var catalog: ExternalCatalogLink.Provider? = nil
    var partial: Bool? = nil
}

/// Прочитанный источник: шапка и треки по порядку.
struct ImportSource: Sendable, Equatable {
    var head: ImportHead
    var tracks: [Track]
}

/// Что вышло с треком (`StepStatus`).
enum ImportStatus: String, Codable, Sendable, Equatable {
    /// Трек сервиса, который сам играет в Sonar, — без поиска.
    case kept
    /// Нашлась пара в другом сервисе.
    case found
    /// Пары нет ни в одном подключённом сервисе.
    case missing
}

/// Шаг сверки: трек `index` источника и что с ним.
struct ImportStep: Codable, Sendable, Equatable {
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
        var next = self
        next.apply(event)
        return next
    }

    /// В потоке меняем только полученную позицию, без копирования всего списка на каждом шаге.
    nonisolated mutating func apply(_ event: ImportEvent) {
        switch event {
        case let .head(head, tracks):
            self = ImportState(head: head, tracks: tracks, steps: Array(repeating: nil, count: tracks.count))
        case let .step(step):
            guard steps.indices.contains(step.index) else { return }
            steps[step.index] = step
        case .failed, .finished:
            break
        }
    }
}

enum ImportRetry: Sendable {
    case missing, unchecked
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

/// Один проход после остановки, завершения или ручного выбора. В каждой группе повторов
/// запоминаем номер первого вхождения. Для плейлиста берём его же.
struct ImportReport: Sendable {
    let summary: ImportSummary
    let tracks: [Track]
    let repeats: [Int: Int]
    let ambiguous: Set<Int>
    let includingRepeats: [Track]
    let revision = UUID()

    init(_ state: ImportState) {
        var checked = 0
        var missing: [Int] = []
        var tracks: [Track] = []
        var repeats: [Int: Int] = [:]
        var ambiguous = Set<Int>()
        var includingRepeats = [Track]()
        var first: [String: Int] = [:]
        for i in state.steps.indices {
            guard let step = state.resolvedStep(at: i) else { continue }
            checked += 1
            if step.status == .missing { missing.append(i) }
            guard let track = step.track else { continue }
            if let earlier = first[track.ref] {
                repeats[i] = earlier
                guard state.tracks.indices.contains(i), state.tracks.indices.contains(earlier),
                      state.tracks[i].ref == state.tracks[earlier].ref else {
                    ambiguous.insert(i)
                    continue
                }
            } else {
                first[track.ref] = i
                tracks.append(track)
            }
            includingRepeats.append(track)
        }
        self.ambiguous = ambiguous
        self.includingRepeats = includingRepeats
        self.tracks = tracks
        self.repeats = repeats
        summary = ImportSummary(checked: checked, matched: checked - missing.count, total: state.tracks.count,
                                missing: missing, done: state.head != nil && checked == state.tracks.count)
    }

    static let pageSize = 50

    static func page(total: Int, offset: Int) -> Range<Int> {
        guard total > 0 else { return 0..<0 }
        let first = min(max(0, offset), total - 1) / pageSize * pageSize
        return first..<(first + min(pageSize, total - first))
    }

    /// Тот же CSV, что на ПК. Только номера строк, фиксированные статусы и признак ручного выбора.
    static func csv(_ state: ImportState) -> String {
        let repeats = ImportReport(state).repeats
        var output = "row,automatic,manual,repeat_of\r\n"
        for i in state.tracks.indices {
            let code = state.steps.indices.contains(i) ? state.steps[i]?.status.rawValue : nil
            let repeatOf = repeats[i].map { String($0 + 1) } ?? ""
            output += "\(i + 1),\(code ?? "unchecked"),\(state.manual[i] == nil ? 0 : 1),\(repeatOf)\r\n"
        }
        return output
    }
}

/// Где искать пары и откуда читать источник. В приложении — `CoreImportBackend` (MusicCore), в тестах — заглушка.
protocol ImportBackend: Sendable {
    /// Ссылка SoundCloud → что за ней (адрес — имя, а не id, узнать можно только у API).
    func scoped(to owner: String) -> any ImportBackend
    func catalog(_ link: ExternalCatalogLink) async throws -> ImportSource
    func resolve(_ raw: String) async throws -> LinkItem
    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track])
    func album(_ ref: String) async throws -> (album: Album, tracks: [Track])
    /// Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас.
    func order() async -> [ServiceID]
    /// Выдача поиска сервиса по запросу (не больше `PlaylistImport.searchLimit`).
    func search(_ query: String, in service: ServiceID) async throws -> [Track]
}

extension ImportBackend {
    func scoped(to owner: String) -> any ImportBackend { self }
}

enum PlaylistImport {
    /// Сколько треков ищется одновременно: быстрее, но без лишней нагрузки на поиск сервисов.
    static let parallel = 4
    /// Сколько найденных треков сверять на каждый запрос (`SEARCH_LIMIT` в `services/fallback.rs`).
    static let searchLimit = 8
    // MARK: - Что за ссылка

    /// Куда ведёт введённая строка (порт `import_source` до похода в сеть).
    enum Target: Sendable, Equatable {
        /// Готовый ref плейлиста или альбома сервиса.
        case collection(String)
        /// Ссылка SoundCloud: плейлист это или альбом, скажет API.
        case soundCloud(String)
        /// Public catalogue / external-only link; not a native player.
        case external(ExternalCatalogLink)
        /// Не ссылка музыкального сервиса.
        case notLink
        /// Ссылка на трек или исполнителя.
        case notCollection
    }

    nonisolated static func target(_ raw: String) -> Target {
        let raw = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let parsed = ServiceRegistry.parse(ref: raw), isCollection(parsed.kind) { return .collection(raw) }
        if let external = ExternalCatalogLink.parse(raw) {
            return external.provider == .apple && external.kind == "track" ? .notCollection : .external(external)
        }
        guard let link = ServiceLink.parse(raw) else { return .notLink }
        switch link {
        case .apple:
            return .notCollection // handled above
        case let .ref(ref):
            guard let parsed = ServiceRegistry.parse(ref: ref), isCollection(parsed.kind) else { return .notCollection }
            return .collection(ref)
        case .soundCloud:
            return .soundCloud(raw)
        }
    }

    nonisolated static func sameSource(_ left: String, _ right: String) -> Bool {
        if let key = ExternalCatalogLink.parse(left)?.collectionKey {
            return ExternalCatalogLink.parse(right)?.collectionKey == key
        }
        if case let .collection(ref) = target(left) { return target(right) == .collection(ref) }
        return left == right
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
        case let .external(link):
            guard link.collectionKey != nil else { throw ServiceError(message: AppleCatalogImport.unavailable) }
            return try await backend.catalog(link)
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
        events(.link(raw), backend: backend, parallel: parallel)
    }

    nonisolated static func events(_ source: ImportSource, backend: any ImportBackend, parallel: Int = PlaylistImport.parallel) -> AsyncStream<ImportEvent> {
        events(.snapshot(source), backend: backend, parallel: parallel)
    }

    /// Повтор не перечитывает меняющийся плейлист. Отправляем только номера строк его первого снимка.
    nonisolated static func retry(_ mode: ImportRetry, state: ImportState, backend: any ImportBackend) -> AsyncStream<ImportEvent>? {
        let indices = state.steps.indices.filter { index in
            guard state.manual[index] == nil else { return false }
            return mode == .missing ? state.steps[index]?.status == .missing : state.steps[index] == nil
        }
        guard !indices.isEmpty else { return nil }
        return events(.rows(state.tracks, indices), backend: backend, parallel: parallel)
    }

    private enum Work: Sendable {
        case link(String)
        case rows([Track], [Int])
        case snapshot(ImportSource)
    }

    private nonisolated static func events(_ work: Work, backend: any ImportBackend, parallel: Int) -> AsyncStream<ImportEvent> {
        AsyncStream { continuation in
            let task = Task {
                do {
                    let tracks: [Track]
                    let indices: [Int]?
                    switch work {
                    case let .link(raw):
                        let source = try await Self.source(raw, backend: backend)
                        guard !Task.isCancelled else { return continuation.finish() }
                        continuation.yield(.head(source.head, source.tracks))
                        tracks = source.tracks
                        indices = nil
                    case let .snapshot(snapshot):
                        guard !Task.isCancelled else { return continuation.finish() }
                        continuation.yield(.head(snapshot.head, snapshot.tracks))
                        tracks = snapshot.tracks
                        indices = nil
                    case let .rows(snapshot, selected):
                        tracks = snapshot
                        indices = selected
                    }
                    guard !Task.isCancelled else { return continuation.finish() }
                    let order = await backend.order()
                    await Self.matchAll(tracks, order: order, backend: backend, parallel: parallel, indices: indices) { step in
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
                         indices: [Int]? = nil, isolation: isolated (any Actor)? = #isolation,
                         onStep: (ImportStep) -> Void) async {
        await withTaskGroup(of: ImportStep?.self) { group in
            let count = indices?.count ?? tracks.count
            var next = 0
            while next < min(max(parallel, 1), count), !Task.isCancelled {
                let index = indices?[next] ?? next
                let track = tracks[index]
                group.addTask { await ImportMatcher.match(track, index: index, order: order, backend: backend) }
                next += 1
            }
            while let done = await group.next() {
                guard !Task.isCancelled else { group.cancelAll(); return }
                if let done { onStep(done) }
                guard next < count else { continue }
                let index = indices?[next] ?? next
                let track = tracks[index]
                group.addTask { await ImportMatcher.match(track, index: index, order: order, backend: backend) }
                next += 1
            }
        }
    }

    // MARK: - Сводка и результат (`lib/import.ts`)

    nonisolated static func summary(_ state: ImportState) -> ImportSummary {
        ImportReport(state).summary
    }

    /// Треки нового плейлиста: по порядку источника, без повторов (две строки могли найти один трек).
    nonisolated static func importTracks(_ state: ImportState) -> [Track] {
        ImportReport(state).tracks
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
    var expectedOwner: String? = nil
    func scoped(to owner: String) -> any ImportBackend { Self(expectedOwner: owner) }

    @MainActor func catalog(_ link: ExternalCatalogLink) async throws -> ImportSource {
        guard !OfflineFlag.isOn else { throw ServiceError(message: "Нет доступа к сети: включён офлайн-режим") }
        let scope = RemoteLibraryScope.ownerKey
        guard expectedOwner == nil || expectedOwner == scope else { throw CancellationError() }
        let account = AccountStore.shared
        guard account.signedIn, let base = account.apiBaseURL, let token = account.sessionToken else {
            throw ServiceError(message: AppleCatalogImport.login)
        }
        let result = try await AppleCatalogImport.read(link, client: APIClient(base: base, token: token))
        guard scope == RemoteLibraryScope.ownerKey, !OfflineFlag.isOn else { throw CancellationError() }
        return result
    }

    func resolve(_ raw: String) async throws -> LinkItem {
        try await MusicCore.shared.resolveLink(raw)
    }

    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track]) {
        try await MusicCore.shared.playlist(ref)
    }

    func album(_ ref: String) async throws -> (album: Album, tracks: [Track]) {
        try await MusicCore.shared.album(ref)
    }

    @MainActor func order() async -> [ServiceID] {
        guard !OfflineFlag.isOn, !Task.isCancelled,
              expectedOwner == nil || expectedOwner == RemoteLibraryScope.ownerKey else { return [] }
        return await MusicCore.shared.importOrder()
    }

    @MainActor func search(_ query: String, in service: ServiceID) async throws -> [Track] {
        guard !OfflineFlag.isOn, !Task.isCancelled,
              expectedOwner == nil || expectedOwner == RemoteLibraryScope.ownerKey else { throw CancellationError() }
        guard let target = Service(id: service) else { return [] }
        let tracks = try await MusicCore.shared.search(query, in: target, limit: PlaylistImport.searchLimit)
        guard !OfflineFlag.isOn, !Task.isCancelled,
              expectedOwner == nil || expectedOwner == RemoteLibraryScope.ownerKey else { throw CancellationError() }
        return tracks
    }
}
