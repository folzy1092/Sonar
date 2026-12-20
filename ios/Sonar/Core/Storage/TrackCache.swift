import Foundation

/// Файл кэша прослушанного: ключ (имя без расширения), размер и «время последнего использования».
struct TrackCacheFile: Equatable, Sendable {
    var key: String
    var bytes: Int64
    var accessed: Date
}

/// Что занято кэшем — для «Хранилища».
struct TrackCacheUsage: Equatable, Sendable {
    var count = 0
    var bytes: Int64 = 0
}

/// Чистые правила кэша прослушанных треков (`storage.cache_tracks`). **Менять в обоих местах** с ПК
/// `windows/src-tauri/src/track_cache.rs` (`evict_in`, `configure`): лимит по размеру, вытесняются давно не игравшие
/// (время изменения файла обновляется при чтении), «Скачанное» лежит в другой папке и не вытесняется.
enum TrackCachePlan {
    static let enabledKey = "storage.cache_tracks"
    static let limitKey = "storage.cache_limit_mb"
    /// Как в настройке ПК: 512 МБ … 10 ГБ.
    static let limitOptions = [512, 1024, 2048, 5120, 10240]
    static let defaultLimitMB = 2048
    /// Меньше лимит не бывает (ПК: `limit_mb.max(64)`).
    static let minLimitMB = 64
    /// Сколько трека надо реально прослушать (перемотка не считается), чтобы он лёг в кэш: у ПК кэш пишется,
    /// только если поток прочитан с начала до конца.
    static let heardShare = 0.9

    static func limitBytes(mb: Int) -> Int64 {
        Int64(max(minLimitMB, mb)) * 1_048_576
    }

    /// Имя файла по ref: только буквы, цифры, «-» и «_» (те же правила, что `DownloadStore.fileName`).
    static func key(_ ref: String) -> String {
        String(ref.unicodeScalars.map { scalar -> Character in
            scalar.isASCII && (CharacterSet.alphanumerics.contains(scalar) || scalar == "-" || scalar == "_") ? Character(scalar) : "_"
        })
    }

    /// Трек дослушан почти целиком (длительность неизвестна — нет).
    static func heardFully(listenedMs: Int, durationMs: Int) -> Bool {
        durationMs > 0 && Double(listenedMs) >= Double(durationMs) * heardShare
    }

    /// Что вытеснить из кэша (ключи, в порядке удаления). Сначала копии того, что уже скачано руками (`downloaded` —
    /// ключи «Скачанного»: лишняя копия), потом давно не игравшие, пока остаток больше `limit`. `keep` (играет
    /// сейчас) не трогается. Скачанное в `files` не участвует вообще — оно лежит в другой папке, — и в сумму лимита
    /// не входит.
    static func victims(files: [TrackCacheFile], limit: Int64, downloaded: Set<String> = [], keep: Set<String> = []) -> [String] {
        var out: [String] = []
        var rest: [TrackCacheFile] = []
        for file in files {
            if downloaded.contains(file.key), !keep.contains(file.key) {
                out.append(file.key)
            } else {
                rest.append(file)
            }
        }
        var total = rest.reduce(Int64(0)) { $0 + $1.bytes }
        // старые первыми; при равном времени — по ключу, чтобы порядок не зависел от обхода папки
        for file in rest.sorted(by: { ($0.accessed, $0.key) < ($1.accessed, $1.key) }) {
            if total <= limit { break }
            if keep.contains(file.key) { continue }
            out.append(file.key)
            total -= file.bytes
        }
        return out
    }
}

/// Какие файлы лежат в кэше — чтобы плеер спрашивал синхронно (`PlaybackEngine.isLocal`), не заходя в актор.
final class TrackCacheIndex: @unchecked Sendable {
    private let lock = NSLock()
    private var names: [String: String] = [:]

    func get(_ key: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return names[key]
    }

    func set(_ key: String, _ name: String) {
        lock.lock()
        defer { lock.unlock() }
        names[key] = name
    }

    func remove(_ key: String) {
        lock.lock()
        defer { lock.unlock() }
        names[key] = nil
    }

    func replace(_ all: [String: String]) {
        lock.lock()
        defer { lock.unlock() }
        names = all
    }
}

/// Кэш прослушанных треков на диске (`storage.cache_tracks`, ПК — `track_cache.rs`). Дослушанный почти целиком трек
/// (`TrackCachePlan.heardFully`) ложится файлом в `Caches/Sonar/TrackCache`; в следующий раз плеер берёт его с диска —
/// без сети и протухших ссылок. Лимит — `storage.cache_limit_mb`, вытесняются давно не игравшие (время изменения файла
/// обновляется при использовании). «Скачанное» (`DownloadStore`) лежит в другой папке: кэш его не трогает и не
/// вытесняет, а копия трека рядом со скачанным — лишняя и уходит первой.
///
/// Запись — не «на лету», как у ПК (AVPlayer читает поток сам, перехватить байты нельзя), а отдельной загрузкой того же
/// трека после прослушивания: через `DownloadFetcher` — файл как есть, HLS SoundCloud склейкой, шифрованный поток —
/// не кэшируется. Если трек уже лежит в короткой памяти (`RecentCache`) — копируется оттуда, без второй загрузки.
actor TrackCache {
    static let shared: TrackCache = {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return TrackCache(directory: base.appendingPathComponent("Sonar/TrackCache", isDirectory: true), fetcher: CoreDownloadFetcher())
    }()

    nonisolated let directory: URL
    private let fetcher: DownloadFetcher
    nonisolated private let index = TrackCacheIndex()
    /// Что пишется сейчас — не качать дважды.
    private var busy: Set<String> = []

    init(directory: URL, fetcher: DownloadFetcher) {
        self.directory = directory
        self.fetcher = fetcher
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var names: [String: String] = [:]
        for entry in Self.scan(directory) {
            if entry.url.pathExtension == "part" {
                // недописанное прошлого запуска
                try? FileManager.default.removeItem(at: entry.url)
            } else {
                names[entry.file.key] = entry.url.lastPathComponent
            }
        }
        index.replace(names)
    }

    // MARK: - Чтение (синхронно, из плеера)

    /// Файл трека в кэше, если он на месте. Время использования не освежает — для проверок «есть ли».
    nonisolated func localURL(_ ref: String) -> URL? {
        guard let name = index.get(TrackCachePlan.key(ref)) else { return nil }
        let url = directory.appendingPathComponent(name)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    /// Трек в кэше для воспроизведения: файл и плашка качества; освежает время использования (LRU).
    nonisolated func use(_ ref: String) -> (url: URL, quality: String)? {
        guard let url = localURL(ref) else { return nil }
        let key = TrackCachePlan.key(ref)
        Task { await self.touch(key) }
        return (url, Self.quality(url))
    }

    /// Плашка качества по формату файла.
    nonisolated static func quality(_ url: URL) -> String {
        switch url.pathExtension.lowercased() {
        case "flac": "FLAC"
        case "m4a": "AAC"
        case "mp3": "MP3"
        default: ""
        }
    }

    // MARK: - Запись

    /// Положить трек в кэш: копией готового файла `copy` (короткая память) или отдельной загрузкой. Потом — вытеснить
    /// лишнее. true — файл лёг. Уже есть или пишется — ничего.
    @discardableResult
    func store(_ track: Track, copying copy: URL? = nil, limitBytes: Int64, downloaded: Set<String> = []) async -> Bool {
        let key = TrackCachePlan.key(track.ref)
        guard index.get(key) == nil, !busy.contains(key) else { return false }
        busy.insert(key)
        defer { busy.remove(key) }
        let files = FileManager.default
        let part = directory.appendingPathComponent(key + ".part")
        do {
            try files.createDirectory(at: directory, withIntermediateDirectories: true)
            try? files.removeItem(at: part)
            var fallback = "mp3"
            if let copy {
                try files.copyItem(at: copy, to: part)
                fallback = copy.pathExtension.isEmpty ? "mp3" : copy.pathExtension
            } else {
                let source = try await fetcher.source(for: track)
                try await fetcher.fetch(source, to: part) { _ in }
                fallback = source.fileExtension
            }
            let size = (try? files.attributesOfItem(atPath: part.path)[.size] as? NSNumber)?.int64Value ?? 0
            guard size > 0 else {
                try? files.removeItem(at: part)
                return false
            }
            // расширение — по содержимому: AVPlayer узнаёт формат локального файла по нему
            let head = (try? FileHandle(forReadingFrom: part)).map { handle in
                defer { try? handle.close() }
                return handle.readData(ofLength: 12)
            } ?? Data()
            let sniffed = await DownloadStore.sniffExtension(head)
            let name = key + "." + (sniffed ?? fallback)
            let target = directory.appendingPathComponent(name)
            try? files.removeItem(at: target)
            try files.moveItem(at: part, to: target)
            Self.excludeFromBackup(target)
            index.set(key, name)
        } catch {
            try? files.removeItem(at: part)
            return false
        }
        evict(limitBytes: limitBytes, downloaded: downloaded, keep: [key])
        return true
    }

    // MARK: - Вытеснение и очистка

    /// Вытеснить давно не игравшие, пока кэш больше лимита (и копии скачанного).
    func evict(limitBytes: Int64, downloaded: Set<String> = [], keep: Set<String> = []) {
        let entries = Self.scan(directory).filter { $0.url.pathExtension != "part" }
        let doomed = TrackCachePlan.victims(files: entries.map(\.file), limit: limitBytes, downloaded: downloaded, keep: keep)
        for entry in entries where doomed.contains(entry.file.key) {
            try? FileManager.default.removeItem(at: entry.url)
            index.remove(entry.file.key)
        }
    }

    /// Сколько треков и байт в кэше.
    func usage() -> TrackCacheUsage {
        let entries = Self.scan(directory).filter { $0.url.pathExtension != "part" }
        return TrackCacheUsage(count: entries.count, bytes: entries.reduce(0) { $0 + $1.file.bytes })
    }

    /// Очистить кэш. «Скачанное» лежит в другой папке и остаётся.
    func clear() {
        for entry in Self.scan(directory) { try? FileManager.default.removeItem(at: entry.url) }
        index.replace([:])
    }

    /// Убрать копию одного трека (например, «Играть из» сменили — там звук прежнего сервиса).
    func remove(_ ref: String) {
        let key = TrackCachePlan.key(ref)
        if let name = index.get(key) { try? FileManager.default.removeItem(at: directory.appendingPathComponent(name)) }
        index.remove(key)
    }

    private func touch(_ key: String) {
        guard let name = index.get(key) else { return }
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: directory.appendingPathComponent(name).path)
    }

    // MARK: - Диск

    nonisolated private static func scan(_ directory: URL) -> [(url: URL, file: TrackCacheFile)] {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        guard let urls = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: keys) else { return [] }
        return urls.compactMap { url in
            guard let values = try? url.resourceValues(forKeys: Set(keys)), values.isRegularFile == true else { return nil }
            let file = TrackCacheFile(key: url.deletingPathExtension().lastPathComponent,
                                      bytes: Int64(values.fileSize ?? 0),
                                      accessed: values.contentModificationDate ?? .distantPast)
            return (url, file)
        }
    }

    nonisolated private static func excludeFromBackup(_ url: URL) {
        #if os(iOS)
        var url = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        #endif
    }
}

extension TrackCache {
    /// Плеер дослушал трек (`PlaybackEngine.finishPlay`): включён кэш и дослушан почти целиком — в кэш. Не в офлайне,
    /// по правилу «Только по Wi‑Fi» (повторная загрузка — лишний трафик), и не то, что уже лежит на телефоне
    /// («Скачанное», кэш волны, кэш).
    @MainActor
    static func heard(_ track: Track, listenedMs: Int, durationMs: Int) {
        let settings = SettingsStore.shared
        guard settings.bool(TrackCachePlan.enabledKey), !OfflineFlag.isOn,
              TrackCachePlan.heardFully(listenedMs: listenedMs, durationMs: durationMs),
              !settings.bool(DownloadStore.wifiOnlyKey) || NetworkStatus.shared.isUnmetered,
              DownloadStore.shared.localURL(track.ref) == nil, WaveCache.shared.localURL(track.ref) == nil,
              shared.localURL(track.ref) == nil else { return }
        let limit = TrackCachePlan.limitBytes(mb: limitMB(settings))
        let downloaded = Set(DownloadStore.shared.downloaded.map { TrackCachePlan.key($0.ref) })
        let recent = RecentCache.shared.localURL(track.ref)
        Task { await shared.store(track, copying: recent, limitBytes: limit, downloaded: downloaded) }
    }

    /// Лимит из настроек, МБ.
    @MainActor
    static func limitMB(_ settings: SettingsStore) -> Int {
        switch settings.value(TrackCachePlan.limitKey) {
        case let .int(value)?: value
        case let .double(value)?: Int(value)
        default: TrackCachePlan.defaultLimitMB
        }
    }

    /// Лимит поменяли — лишнее вытесняется сразу (ПК: `configure`).
    @MainActor
    static func applyLimit(_ settings: SettingsStore) {
        let limit = TrackCachePlan.limitBytes(mb: limitMB(settings))
        let downloaded = Set(DownloadStore.shared.downloaded.map { TrackCachePlan.key($0.ref) })
        Task { await shared.evict(limitBytes: limit, downloaded: downloaded) }
    }
}
