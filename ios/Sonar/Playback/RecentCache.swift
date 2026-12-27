import Foundation

/// Какие треки держит короткая память (docs/COMMUNITY.md Э8) — чистая функция без диска и состояния.
/// **Правила менять в обоих местах**: ПК — `windows/src-tauri/src/recent_cache/plan.rs`, общий пример —
/// `windows/src/lib/recent-cache.fixture.json` (тест `RecentCacheTests`).
///
/// Кольцо по числу треков, не по времени: текущий, до `back` последних сыгранных до него (только те, что ещё в
/// очереди: сменили очередь целиком — старое кольцо уходит; повторы считаются один раз) и до `ahead` следующих по
/// очереди. Лежащее сверх `limit` байт уходит: сначала самые старые сыгранные, потом дальние следующие; текущий —
/// никогда.
enum RecentCachePlan {
    /// Сыгранных до текущего.
    static let back = 2
    /// Следующих по очереди.
    static let ahead = 2
    /// Предел суммарного размера, байт.
    static let limitBytes: Int64 = 300 * 1024 * 1024

    struct Plan: Equatable, Sendable {
        /// Кого держим, по важности: текущий, сыгранные (от свежего), следующие (от ближнего).
        var ring: [String]
        /// Что из лежащего остаётся (порядок — как в `ring`).
        var keep: [String]
        /// Что удалить (порядок — как в `files`).
        var drop: [String]
    }

    struct File: Equatable, Sendable {
        var ref: String
        var bytes: Int64
    }

    /// `queue` — порядок игры, `pos` — позиция текущего, `history` — сыгранные по порядку (последний — свежий),
    /// `files` — что лежит.
    static func plan(queue: [String], pos: Int, history: [String], files: [File], limit: Int64 = limitBytes,
                     pinned: Set<String> = []) -> Plan {
        var ring: [String] = []
        var backRefs: [String] = []
        var aheadRefs: [String] = []
        if queue.indices.contains(pos) {
            let current = queue[pos]
            ring.append(current)
            let inQueue = Set(queue)
            for ref in history.reversed() {
                if backRefs.count == back { break }
                if ref == current || backRefs.contains(ref) || !inQueue.contains(ref) { continue }
                backRefs.append(ref)
            }
            ring.append(contentsOf: backRefs)
            for ref in queue.dropFirst(pos + 1).prefix(ahead) where !ring.contains(ref) {
                ring.append(ref)
                aheadRefs.append(ref)
            }
        }
        // An iOS render slot may still own a retiring file outside the normal
        // recent ring. Count its bytes against the cap, but do not evict it.
        // With no pins the shared cross-platform plan is unchanged.
        ring.append(contentsOf: pinned.sorted().filter { ref in !ring.contains(ref) && files.contains { $0.ref == ref } })
        func size(_ ref: String) -> Int64? { files.first { $0.ref == ref }?.bytes }
        var total = ring.compactMap(size).reduce(Int64(0), +)
        // вытесняем: самые старые сыгранные, затем дальние следующие
        var evicted: Set<String> = []
        let order: [String] = Array(backRefs.reversed()) + Array(aheadRefs.reversed())
        for ref in order {
            guard total > limit else { break }
            if !pinned.contains(ref), let bytes = size(ref) {
                total -= bytes
                evicted.insert(ref)
            }
        }
        let keep = ring.filter { size($0) != nil && !evicted.contains($0) }
        let drop = files.map(\.ref).filter { !keep.contains($0) }
        return Plan(ring: ring, keep: keep, drop: drop)
    }
}

/// Короткая память последних треков (docs/COMMUNITY.md Э8): «назад» не качает трек заново. Текущий трек, отыгравший
/// `fetchAfterSeconds` (пролистанные не качаются), скачивается целиком (как «Скачать»: файл, HLS SoundCloud — склейкой,
/// без обложки) во временную папку `temporaryDirectory/recent`; держится кольцо `RecentCachePlan`, вышедшее из него
/// удаляется сразу, недокачанное — обрывается. Папка пустеет при запуске. Не «скачанное»: офлайн-фильтры его не видят,
/// но файл играет, если уже лежит (`PlaybackEngine.source`). Уже есть в «Скачанных» или в кэше волны — не дублируется.
/// Качает только по правилу «Только по Wi‑Fi» и не в офлайне. Строки «Временно» в Хранилище на iPhone нет (только ПК).
@MainActor
final class RecentCache {
    static let shared: RecentCache = {
        let cache = RecentCache {
            // Пока звучит поток, на ограниченной сети оставляем полосу звуку и явной загрузке.
            NetworkStatus.shared.isOnline && (NetworkStatus.shared.isUnmetered ||
                (!PlaybackEngine.shared.isPlaying && !PlaybackEngine.shared.isLoading))
        }
        DownloadStore.Group.shared.attach(cache.store, as: .recent)
        return cache
    }()

    /// Сколько секунд трек должен отыграть, чтобы лечь в память.
    static let fetchAfterSeconds: Double = 12

    private let store: DownloadStore
    /// Сыгранные по порядку (последний — текущий).
    private var history: [String] = []
    /// Сколько сыгранных помнить: кольцу нужно 2 разных, повторы одного трека съедают места.
    private static let historyLimit = 32
    /// Текущий трек, который ляжет в память, когда отыграет `fetchAfterSeconds`.
    private var pending: Track?
    /// Уже пробовали в эту сессию: не скачался (HLS без файла, ошибка) — ссылку повторно не дёргаем.
    private var attempted: Set<String> = []
    private var renderPins: Set<String> = []
    private var lastRetention: (queue: [String], pos: Int)?

    nonisolated static var storageDirectory: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("recent", isDirectory: true)
    }

    init(directory: URL = RecentCache.storageDirectory,
         fetcher: DownloadFetcher = CoreDownloadFetcher(),
         canFetch: @escaping @MainActor () -> Bool = { true }) {
        // прошлая сессия ушла — её треки не нужны
        try? FileManager.default.removeItem(at: directory)
        store = DownloadStore(fetcher: fetcher, directory: directory) {
            canFetch() && (!SettingsStore.shared.bool(DownloadStore.wifiOnlyKey) || NetworkStatus.shared.isUnmetered)
        }
        store.waitForDisk = false
        store.scheduling = { (!NetworkStatus.shared.isUnmetered, nil) }
        store.fetchesCovers = false
    }

    var renderRefs: Set<String> { Set(store.downloaded.map(\.ref)) }

    func setRenderFiles(_ files: [DownloadStore.SingleOutputAuthorization]) {
        let next = Set(files.compactMap { file in store.localURL(file.ref) == file.url ? file.ref : nil })
        guard next != renderPins else { return }
        let released = !renderPins.subtracting(next).isEmpty
        renderPins = next
        if released, let lastRetention { prune(queue: lastRetention.queue, pos: lastRetention.pos) }
    }

    func renderFile(_ ref: String) -> DownloadStore.SingleOutputAuthorization? {
        store.singleOutputAuthorization(ref: ref)
    }

    func retainsRenderAuthorization(_ file: DownloadStore.SingleOutputAuthorization) -> Bool {
        store.retainsRenderAuthorization(file)
    }

    func localURL(_ ref: String) -> URL? {
        store.localURL(ref)
    }

    func quality(_ ref: String) -> String? {
        store.quality(ref)
    }

    /// Wi‑Fi вернулся — ждущая загрузка продолжает.
    func suspendForOffline() { store.suspendForOffline() }

    func audioWaiting(_ waiting: Bool) { store.audioWaiting(waiting) }

    func resume() {
        store.resume()
    }

    /// Плеер сменил трек (или очередь): лишнее — вон, текущий ждёт `fetchAfterSeconds`, чтобы лечь в память.
    func update(queue: [Track], pos: Int) {
        let current = queue.indices.contains(pos) ? queue[pos] : nil
        if let current, history.last != current.ref {
            history.append(current.ref)
            if history.count > Self.historyLimit { history.removeFirst(history.count - Self.historyLimit) }
        }
        let refs = queue.map(\.ref)
        lastRetention = (refs, pos)
        prune(queue: refs, pos: pos)
        if pending?.ref != current?.ref { pending = current }
    }

    private func prune(queue: [String], pos: Int) {
        let files = store.downloaded.compactMap { track -> RecentCachePlan.File? in
            guard let url = store.localURL(track.ref) else { return nil }
            let bytes = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
            return RecentCachePlan.File(ref: track.ref, bytes: bytes)
        }
        let plan = RecentCachePlan.plan(queue: queue, pos: pos, history: history, files: files, pinned: renderPins)
        for ref in plan.drop { store.remove(ref) }
        // качается то, что из кольца уже выпало, — оборвать (вернётся в кольцо — можно снова)
        for ref in Array(store.progress.keys) where !plan.ring.contains(ref) {
            store.remove(ref)
            attempted.remove(ref)
        }
    }

    /// Плеер копит прослушанное текущего трека: отыграл `fetchAfterSeconds` — в память (один раз).
    func listened(_ track: Track, seconds: Double) {
        guard seconds >= Self.fetchAfterSeconds, pending?.ref == track.ref else { return }
        pending = nil
        guard Self.shouldFetch(track.ref), !attempted.contains(track.ref) else { return }
        attempted.insert(track.ref)
        store.download(track)
    }

    /// Качать ли: не в офлайне и только если трека ещё нет на телефоне в другом месте.
    private static func shouldFetch(_ ref: String) -> Bool {
        !OfflineFlag.isOn && DownloadStore.shared.localURL(ref) == nil && WaveCache.shared.localURL(ref) == nil
            && TrackCache.shared.localURL(ref) == nil
    }
}
