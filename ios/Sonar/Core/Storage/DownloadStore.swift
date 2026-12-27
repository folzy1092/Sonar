import Foundation
import Observation
#if canImport(Darwin)
import Darwin
#endif
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

// Android — core/downloads/DownloadStore.kt, HttpDownloadFetcher.kt, менять в обоих местах (только комментарий, код не менялся).
/// Откуда качать трек целиком: прямой файл (mp3 / FLAC) или плейлист HLS SoundCloud, который склеивается в файл.
struct DownloadSource: Sendable, Equatable {
    var url: URL
    /// `mp3` / `flac` / `m4a` (AAC YouTube Music).
    var fileExtension: String
    /// Что скачано — для плашки качества: «MP3 320», «FLAC · Яндекс».
    var quality: String
    /// `url` — плейлист HLS: куски склеиваются в один файл (`HLSPlaylist`).
    var isHLS = false

    /// Ссылка на поток → источник для скачивания; HLS скачать файлом нельзя — nil.
    static func from(_ stream: StreamSource) -> DownloadSource? {
        guard case let .file(url, quality) = stream else { return nil }
        return DownloadSource(url: url, fileExtension: fileExtension(quality), quality: quality)
    }

    /// По плашке качества: «FLAC …» — flac, «AAC …» — m4a, остальное — mp3.
    static func fileExtension(_ quality: String) -> String {
        let quality = quality.uppercased()
        if quality.hasPrefix("FLAC") { return "flac" }
        if quality.hasPrefix("AAC") { return "m4a" }
        return "mp3"
    }
}

/// Где взять ссылку и как скачать файл. В приложении — `MusicCore` + `FileDownloader`
/// (`MusicCore+Shared.swift`), в тестах — заглушка.
protocol DownloadFetcher: Sendable {
    func source(for track: Track) async throws -> DownloadSource
    /// Скачать url в destination; progress — 0…1 (может звать с любого потока).
    func fetch(_ url: URL, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws
    /// Скачать источник целиком (HLS — склейкой). По умолчанию — как обычный файл.
    func fetch(_ source: DownloadSource, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws
}

extension DownloadFetcher {
    func fetch(_ source: DownloadSource, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws {
        try await fetch(source.url, to: destination, progress: progress)
    }
}

/// Одна проверка обычного файла без перехода по символьной ссылке. Один физический файл
/// может встречаться под несколькими именами, в том числе в разных разделах Хранилища.
struct AudioFileStamp: Equatable, Sendable {
    struct ID: Hashable, Sendable {
        let volume: UInt64
        let inode: UInt64
    }
    let id: ID
    let bytes: Int64
    let links: Int
    let modified: Date

    init?(path: String) {
        #if canImport(Darwin)
        var info = stat()
        guard lstat(path, &info) == 0, info.st_mode & S_IFMT == S_IFREG else { return nil }
        id = ID(volume: UInt64(bitPattern: Int64(info.st_dev)), inode: UInt64(info.st_ino))
        bytes = info.st_size
        links = Int(info.st_nlink)
        modified = Date(timeIntervalSince1970: Double(info.st_mtimespec.tv_sec) + Double(info.st_mtimespec.tv_nsec) / 1e9)
        #else
        guard let info = try? FileManager.default.attributesOfItem(atPath: path),
              info[.type] as? FileAttributeType == .typeRegular,
              let volume = info[.systemNumber] as? NSNumber, let inode = info[.systemFileNumber] as? NSNumber,
              let size = info[.size] as? NSNumber, let count = info[.referenceCount] as? NSNumber,
              let date = info[.modificationDate] as? Date else { return nil }
        id = ID(volume: volume.uint64Value, inode: inode.uint64Value)
        bytes = size.int64Value
        links = count.intValue
        modified = date
        #endif
    }
}

/// Состояние локального звука для меню. Временный файл и материал для сведения
/// не дают обещания, что трек останется доступным в следующей поездке.
enum StoredAudio: String, Sendable {
    case downloaded = "Скачано"
    case temporary = "Временный кэш"
    case prepared = "Подготовлено для сведения"
    case online = "Только онлайн"

    static func partial(_ name: String) -> Bool {
        let tail = name.suffix(9).lowercased()
        return tail.hasSuffix(".part") || tail == ".part.seg"
    }

    static func readable(_ url: URL?) -> Bool {
        guard let url, url.isFileURL, !partial(url.lastPathComponent), (try? DownloadBody.size(url)) != nil else { return false }
        return FileManager.default.isReadableFile(atPath: url.path)
    }

    static func status(downloaded: URL?, temporary: [URL?], prepared: URL?) -> Self {
        if readable(downloaded) { return .downloaded }
        if temporary.contains(where: readable) { return .temporary }
        if readable(prepared) { return .prepared }
        return .online
    }
}

enum DownloadBody {
    /// Необязательный бюджет конкретной загрузки. Неизвестная длина проверяется по мере записи.
    static func withinLimit(_ limit: Int64?, received: Int64, expected: Int64) -> Bool {
        guard let limit else { return true }
        return received <= limit && expected <= limit
    }

    static func size(_ file: URL) throws -> Int64 {
        guard let bytes = AudioFileStamp(path: file.path)?.bytes, bytes > 0 else {
            throw URLError(.zeroByteResource)
        }
        return bytes
    }

    /// Для сжатого HTTP-ответа длина в заголовке относится к сжатым байтам, а не к файлу на диске.
    static func validate(_ file: URL, response: URLResponse?, requestedRange: Bool) throws {
        let http = response as? HTTPURLResponse
        if let status = http?.statusCode, !(200 ..< 300).contains(status) {
            throw ServiceError(message: "сервер ответил ошибкой (HTTP \(status))")
        }
        let bytes = try size(file)
        let encoding = http?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased()
        if encoding == nil || encoding == "identity", let expected = response?.expectedContentLength,
           expected >= 0, bytes != expected {
            throw URLError(.networkConnectionLost)
        }
        // Диапазоны GVideo сверяются с заказанным куском при сборке. Для прямого запроса
        // 206 допустим только со всеми байтами. Частичный ответ не станет готовым треком.
        if http?.statusCode == 206, !requestedRange,
           http?.value(forHTTPHeaderField: "Content-Range")?.lowercased() != "bytes 0-\(bytes - 1)/\(bytes)" {
            throw URLError(.badServerResponse)
        }
    }
}

/// «Скачанные»: трек целиком в файл на телефоне — играет без сети (`PlaybackEngine` берёт файл, если он
/// есть). Файлы — Application Support/Sonar/Downloads (не в бэкап iCloud), список — `downloads.json`
/// там же, новые сверху; обложка — рядом в `covers/` (одна на альбом). SoundCloud: Яндекс-двойник, прямой
/// mp3 или склейка HLS; шифрованный поток — честно «Этот трек нельзя скачать».
///
/// Очередь (`docs/OFFLINE.md` §8.3): по `DownloadPlan.parallel` за раз; `mayStart` — пускает ли сеть (только
/// Wi‑Fi), офлайн-режим держит очередь. Оборвалось из-за сети или офлайна — трек ждёт в начале очереди
/// (`resume()`), а не падает с ошибкой.
@MainActor
@Observable
final class DownloadStore {
    /// На слабой сети у трёх очередей один слот. Независимые хранилища
    /// (перенос, тесты) не входят в группу автоматически.
    @MainActor final class Group {
        static let shared = Group()
        enum Priority: Int { case downloads, wave, recent }
        private var members = [Int: WeakStore]()
        private final class WeakStore {
            weak var store: DownloadStore?
            init(_ store: DownloadStore) { self.store = store }
        }
        private var stores: [DownloadStore] { members.keys.sorted().compactMap { members[$0]?.store } }
        private var paused = false
        private var buffering = false
        private var recovery: Task<Void, Never>?
        private var limited: Bool { recovery != nil || stores.contains { $0.scheduling().limited } }

        func attach(_ store: DownloadStore, as priority: Priority) {
            members[priority.rawValue] = WeakStore(store)
            store.group = self
            store.paused = paused
        }

        fileprivate var count: Int { stores.reduce(0) { $0 + $1.progress.count } }

        fileprivate func pause(_ value: Bool) {
            paused = value
            for store in stores {
                store.paused = value
                if value { store.suspendForOffline() }
            }
            resume()
        }

        fileprivate func waitForAudio(_ value: Bool) {
            guard buffering != value else { return }
            buffering = value
            recovery?.cancel()
            recovery = nil
            if !value {
                recovery = Task { [weak self] in
                    do { try await Task.sleep(for: .seconds(30)) } catch { return }
                    self?.recovery = nil
                    self?.resume()
                }
            }
            resume()
        }

        fileprivate func resume() {
            let stores = stores
            guard !paused, !buffering, !OfflineFlag.isOn, !stores.contains(where: { !$0.noSpace.isEmpty }) else {
                for store in stores { store.suspendForOffline() }
                return
            }
            let available = stores.filter {
                guard $0.mayStart() else { $0.suspendForOffline(); return false }
                return !$0.active.isEmpty || !$0.pending.isEmpty
            }
            guard !available.isEmpty else { return }
            guard limited else {
                for store in available { store.start(slots: DownloadPlan.parallel, next: store.scheduling().next) }
                return
            }
            // Сначала следующая песня, если её уже запросили. Затем ручная очередь.
            let next = stores.lazy.compactMap { $0.scheduling().next }.first
            let priority = next.flatMap { ref in available.first { $0.progress[ref] != nil } }
            let selected = priority ?? available[0]
            let keep = priority == nil ? selected.mostComplete : next
            for store in available {
                for (ref, task) in store.tasks where store !== selected || ref != keep { task.cancel() }
            }
            // Отмена асинхронная. Ждём освобождения и только потом открываем новый поток.
            guard stores.allSatisfy({ $0.active.isEmpty }) else { return }
            selected.start(slots: 1, next: next)
            if selected.active.isEmpty, selected.pending.isEmpty { resume() }
        }
    }

    @ObservationIgnored private var group: Group?
    private var mostComplete: String? { active.max { (progress[$0] ?? -1) < (progress[$1] ?? -1) } }
    var queuedCount: Int { group?.count ?? progress.count }
    private(set) var downloaded: [Track] = []
    /// ref → 0…1, пока качается.
    private(set) var progress: [String: Double] = [:]
    /// Ручная пауза и нехватка места независимы от Wi-Fi, офлайна и ожидания плеера.
    private(set) var paused = false
    private(set) var noSpace: [String: Track] = [:]
    @ObservationIgnored var waitForDisk = true
    /// Последняя ошибка — для тоста.
    var message: String?

    struct Entry: Codable, Equatable, Sendable {
        var track: Track
        /// Имя файла в папке загрузок.
        var file: String
        var quality: String
        var bytes: Int64
        /// Обложка в `covers/` (nil — не скачалась или у трека её нет).
        var cover: String?
        /// nil у записей, сохраненных до отделения качества SoundCloud от оценки потока.
        var hasCurrentQualityMetadata: Bool?

        func present(in folder: String) -> Bool {
            stamp(in: folder) != nil
        }

        fileprivate func stamp(in folder: String) -> AudioFileStamp? {
            guard bytes > 0, !StoredAudio.partial(file), !file.contains("/"), !file.utf8.contains(0),
                  let stamp = AudioFileStamp(path: folder + file), stamp.bytes == bytes else { return nil }
            return stamp
        }
    }

    /// Две точки отказа на диске. Перенос не замещает существующий файл.
    struct CommitIO: Sendable {
        var move: @Sendable (URL, URL) throws -> Void = { try FileManager.default.moveItem(at: $0, to: $1) }
        var writeIndex: @Sendable (Data, URL) throws -> Void = { try $0.write(to: $1, options: .atomic) }
    }

    @ObservationIgnored private let commitIO: CommitIO
    @ObservationIgnored private var entries: [String: Entry] = [:]
    @ObservationIgnored let directory: URL
    @ObservationIgnored private let fetcher: DownloadFetcher
    /// Удалили, пока качался, — файл не сохранять.
    @ObservationIgnored private var cancelled: Set<String> = []
    /// Не скачались, и новой попытки не было: автоскачивание Любимых такой трек не берёт (ручное `download` — пробует снова).
    @ObservationIgnored private var failed: Set<String> = []
    /// Поставлены автоскачиванием: ошибка — без тоста. Ручное `download` снимает метку.
    @ObservationIgnored private var quiet: Set<String> = []
    /// Ждут своей очереди (уже в `progress` с 0).
    @ObservationIgnored private var pending: [Track] = []
    /// Качаются сейчас.
    @ObservationIgnored private var active: Set<String> = []
    /// Можно ли сейчас начинать (сеть подходит).
    @ObservationIgnored private let mayStart: @MainActor () -> Bool
    /// Ожидание звука — признак слабой сети даже на безлимитном Wi-Fi.
    @ObservationIgnored private var limitedUntil: ContinuousClock.Instant?
    private var recoveringAudio: Bool { limitedUntil.map { $0 > .now } ?? false }
    /// Очередь приложения может дать один слот вместо двух и поднять уже запрошенный следующий трек.
    /// У независимых очередей волны и короткой памяти свои правила сети.
    @ObservationIgnored var scheduling: @MainActor () -> (limited: Bool, next: String?) = { (false, nil) }
    /// Имена файлов обложек, что лежат в `covers/`.
    @ObservationIgnored private var coverFiles: Set<String> = []
    /// Трек сохранён / удалён — текст песни рядом (`LyricsStore.pin`). У кэша волны — нет.
    @ObservationIgnored var onSaved: (@MainActor (Track) -> Void)?
    @ObservationIgnored var onRemoved: (@MainActor (String) -> Void)?
    /// Качать ли обложку рядом с треком. У короткой памяти последних треков (`RecentCache`) — нет.
    @ObservationIgnored var fetchesCovers = true
    /// Задачи, что качают сейчас, по ref: «Удалить» рвёт загрузку сразу, а не ждёт её конца.
    @ObservationIgnored private var tasks: [String: Task<Void, Never>] = [:]

    private var index: URL { directory.appendingPathComponent("downloads.json") }
    private var coversDirectory: URL { directory.appendingPathComponent("covers", isDirectory: true) }

    init(fetcher: DownloadFetcher, directory: URL? = nil, commitIO: CommitIO = .init(),
         mayStart: @escaping @MainActor () -> Bool = { true }) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.fetcher = fetcher
        self.commitIO = commitIO
        self.mayStart = mayStart
        self.directory = directory ?? base.appendingPathComponent("Sonar/Downloads", isDirectory: true)
        if let data = try? Data(contentsOf: index), let list = try? JSONDecoder().decode([Entry].self, from: data) {
            // файл пропал (чистка, восстановление из бэкапа без загрузок) — трек больше не скачан
            // Один раз получаем путь папки. Сбор URL и словаря атрибутов на каждую строку
            // занимает несколько секунд при восстановлении десятков тысяч записей.
            let folder = self.directory.path + "/"
            let present = list.filter { $0.present(in: folder) }
            downloaded = present.map(\.track)
            entries = Dictionary(present.map { ($0.track.ref, $0) }, uniquingKeysWith: { first, _ in first })
            coverFiles = Set(present.compactMap(\.cover).filter {
                FileManager.default.fileExists(atPath: self.coversDirectory.appendingPathComponent($0).path)
            })
        }
    }

    /// Обложка скачанного трека на диске — для офлайна (`CoverImage`). Ключ — адрес без размера (`Covers.key`).
    func localCover(_ url: String) -> URL? {
        let name = Self.coverName(url)
        return coverFiles.contains(name) ? coversDirectory.appendingPathComponent(name) : nil
    }

    /// Ждёт очереди или качается.
    func isQueued(_ ref: String) -> Bool {
        progress[ref] != nil
    }

    func isDownloaded(_ ref: String) -> Bool {
        entries[ref] != nil
    }

    func isFailed(_ ref: String) -> Bool {
        failed.contains(ref)
    }

    /// Снимок для поездки и переноса с ПК. Проверка файлов идёт вне главного потока.
    struct FileSnapshot: Sendable {
        let directory: URL
        let entries: [String: Entry]
        let queued: Set<String>

        func hasAudio(_ ref: String) -> Bool {
            stamp(ref) != nil
        }

        func stamp(_ ref: String) -> AudioFileStamp? {
            guard let entry = entries[ref], let stamp = entry.stamp(in: directory.path + "/"),
                  FileManager.default.isReadableFile(atPath: directory.appendingPathComponent(entry.file).path)
            else { return nil }
            return stamp
        }
    }

    var fileSnapshot: FileSnapshot {
        FileSnapshot(directory: directory, entries: entries, queued: Set(progress.keys))
    }

    /// Файл скачанного трека, если он на месте.
    func localURL(_ ref: String) -> URL? {
        guard let entry = entries[ref], entry.present(in: directory.path + "/") else { return nil }
        let file = directory.appendingPathComponent(entry.file)
        return FileManager.default.isReadableFile(atPath: file.path) ? file : nil
    }

    /// One immutable local-file admission snapshot. No URL can be supplied by a playback caller.
    /// A missing, replaced, truncated or symlinked file invalidates the snapshot. Do not log paths/IDs.
    struct SingleOutputAuthorization: Sendable, Equatable {
        let ref: String
        let url: URL
        let bytes: Int64
        private let inode: UInt64
        private let volume: UInt64
        private let modification: Date

        fileprivate init?(ref: String, url: URL, bytes: Int64) {
            guard bytes > 0, let stamp = Self.stamp(url), stamp.bytes == bytes else { return nil }
            self.ref = ref; self.url = url; self.bytes = bytes
            inode = stamp.inode; volume = stamp.volume; modification = stamp.modification
        }

        private static func stamp(_ url: URL) -> (bytes: Int64, inode: UInt64, volume: UInt64, modification: Date)? {
            guard let resource = try? url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
                  resource.isRegularFile == true, resource.isSymbolicLink != true,
                  let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                  attrs[.type] as? FileAttributeType == .typeRegular,
                  let bytes = (attrs[.size] as? NSNumber)?.int64Value,
                  let inode = (attrs[.systemFileNumber] as? NSNumber)?.uint64Value,
                  let volume = (attrs[.systemNumber] as? NSNumber)?.uint64Value,
                  let modification = attrs[.modificationDate] as? Date else { return nil }
            return (bytes, inode, volume, modification)
        }

        func isCurrent() -> Bool {
            guard let now = Self.stamp(url) else { return false }
            return now.bytes == bytes && now.inode == inode && now.volume == volume && now.modification == modification
        }
    }

    /// Admit only files from the completed download index, with their original byte length and
    /// identity. Corrupt/migrated entries that cannot establish this contract are not eligible.
    func singleOutputAuthorization(ref: String) -> SingleOutputAuthorization? {
        guard !ref.isEmpty, let entry = entries[ref], entry.track.ref == ref, progress[ref] == nil else { return nil }
        let url = directory.appendingPathComponent(entry.file)
        let ext = url.pathExtension.lowercased()
        guard ["wav", "aiff", "aif", "caf", "mp3", "flac", "aac", "m4a"].contains(ext),
              Self.matchesFileName(entry.file, ref: ref, ext: ext),
              entries.values.filter({ $0.file == entry.file }).count == 1,
              url.standardizedFileURL.deletingLastPathComponent().path == directory.standardizedFileURL.path,
              url.resolvingSymlinksInPath().deletingLastPathComponent().path == directory.resolvingSymlinksInPath().path else { return nil }
        return SingleOutputAuthorization(ref: ref, url: url, bytes: entry.bytes)
    }

    /// Revalidate only this already-admitted index row (no whole-inventory scan).
    /// A failed explicit deletion must revoke authorization even if bytes survive.
    func retainsRenderAuthorization(_ file: SingleOutputAuthorization) -> Bool {
        guard let entry = entries[file.ref], entry.track.ref == file.ref,
              progress[file.ref] == nil, entry.bytes == file.bytes,
              directory.appendingPathComponent(entry.file) == file.url else { return false }
        return file.isCurrent()
    }

    /// Качество скачанного — для плашки в плеере.
    func quality(_ ref: String) -> String? {
        guard let entry = entries[ref] else { return nil }
        guard ServiceRegistry.service(of: ref) == .sc else { return entry.quality }
        return SoundCloud.persistedQualityLabel(entry.quality, hasCurrentMetadata: entry.hasCurrentQualityMetadata == true)
    }

    /// Сколько места занимают загрузки (для Хранилища).
    var totalBytes: Int64 {
        entries.values.reduce(0) { $0 + $1.bytes }
    }

    /// Скачать трек (в очередь). Уже скачан или в очереди — ничего. `silent` — автоскачивание: без тостов.
    func download(_ track: Track, silent: Bool = false) {
        let ref = track.ref
        if !silent { quiet.remove(ref) }
        guard progress[ref] == nil, localURL(ref) == nil else { return }
        guard !OfflineFlag.isOn else {
            if !silent { message = t("Нет доступа к сети: включён офлайн-режим") }
            return
        }
        if silent, noSpace[ref] != nil { return }
        noSpace[ref] = nil
        failed.remove(ref)
        if silent { quiet.insert(ref) }
        progress[ref] = 0
        // Отменили и тут же передумали — прежняя задача вернёт трек в начало очереди.
        if cancelled.remove(ref) != nil, active.contains(ref) { return }
        pending.append(track)
        if !active.isEmpty, scheduling().next == ref { resume() } else { pump() }
    }

    /// Отменяем именно текущие задачи, до асинхронных уведомлений URLSession.
    /// Обычная ветка Task.isCancelled в run оставит незавершённый трек в очереди.
    func suspendForOffline() {
        for task in tasks.values { task.cancel() }
    }

    /// Сеть вернулась / офлайн выключили / сняли «только Wi‑Fi» — продолжить очередь.
    func resume() {
        if let group { group.resume(); return }
        if !active.isEmpty {
            let policy = scheduling()
            if OfflineFlag.isOn || !mayStart() {
                suspendForOffline()
            } else if policy.limited || recoveringAudio {
                // Уже идущие загрузки тоже подчиняются новой сети. Оставляем следующую
                // песню либо наиболее полную копию, если следующую не запрашивали.
                let priority = policy.next.flatMap { progress[$0] != nil ? $0 : nil }
                let keep = priority ?? mostComplete
                for (ref, task) in tasks where ref != keep { task.cancel() }
            }
        }
        pump()
    }

    func setPaused(_ value: Bool) {
        if let group { group.pause(value); return }
        guard paused != value else { return }
        paused = value
        if value { for task in tasks.values { task.cancel() } }
        else { pump() }
    }

    /// Возвращаем только не записанные ранее файлы. Остальным достаточно снять
    /// ограничение очереди. Автовозврат сети никогда не подтверждает этот повтор.
    func retryAfterCleanup() {
        guard !OfflineFlag.isOn, !noSpace.isEmpty else { return }
        let retry = noSpace.values.sorted { $0.ref < $1.ref }
        noSpace.removeAll()
        for track in retry.reversed() {
            let ref = track.ref
            failed.remove(ref)
            guard progress[ref] == nil, localURL(ref) == nil else { continue }
            progress[ref] = 0
            pending.insert(track, at: 0)
        }
        pump()
    }

    nonisolated static func diskFull(_ error: Error) -> Bool {
        var cause: NSError? = error as NSError
        // Cocoa, FileDownloader и HLS могут обернуть исходную ошибку файловой системы.
        for _ in 0..<8 {
            guard let value = cause else { return false }
            if value.domain == NSPOSIXErrorDomain, value.code == Int(POSIXErrorCode.ENOSPC.rawValue) { return true }
            if value.domain == NSCocoaErrorDomain, value.code == CocoaError.Code.fileWriteOutOfSpace.rawValue { return true }
            cause = value.userInfo[NSUnderlyingErrorKey] as? NSError
        }
        return false
    }

    @ObservationIgnored private var buffering = false

    /// Слоты освобождаются через обычную отмену. Неопубликованные файлы возвращаются в очередь.
    func audioWaiting(_ waiting: Bool) {
        if let group { group.waitForAudio(waiting); return }
        guard waiting != buffering else { return }
        buffering = waiting
        if waiting {
            for task in tasks.values { task.cancel() }
        } else {
            limitedUntil = .now.advanced(by: .seconds(30))
            pump()
        }
    }

    private func pump() {
        if let group { group.resume(); return }
        guard !paused, noSpace.isEmpty, !buffering, !pending.isEmpty,
              active.count < DownloadPlan.parallel, !OfflineFlag.isOn, mayStart() else { return }
        let policy = scheduling()
        start(slots: policy.limited || recoveringAudio ? 1 : DownloadPlan.parallel, next: policy.next)
    }

    private func start(slots: Int, next: String?) {
        while active.count < slots, !pending.isEmpty {
            let position = next.flatMap { ref in pending.firstIndex { $0.ref == ref } } ?? 0
            let track = pending.remove(at: position)
            if localURL(track.ref) != nil { progress[track.ref] = nil; continue }
            active.insert(track.ref)
            tasks[track.ref] = Task {
                await run(track)
                active.remove(track.ref)
                tasks[track.ref] = nil
                pump()
            }
        }
    }

    private func run(_ track: Track) async {
        let ref = track.ref
        do {
            try Task.checkCancellation()
            guard !OfflineFlag.isOn, mayStart() else { throw CancellationError() }
            // ссылку — прямо перед загрузкой: подписанные ссылки Яндекса протухают
            let source = try await fetcher.source(for: track)
            try Task.checkCancellation()
            guard !OfflineFlag.isOn, mayStart() else { throw CancellationError() }
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            // Разные ref могут совпасть после нормализации имени. У каждого запроса свой временный файл.
            let part = directory.appendingPathComponent(UUID().uuidString + ".part")
            defer { try? FileManager.default.removeItem(at: part) }
            try await fetcher.fetch(source, to: part) { [weak self] value in
                Task { @MainActor in
                    guard let self, self.active.contains(ref), self.progress[ref] != nil else { return }
                    self.progress[ref] = min(1, max(0, value))
                }
            }
            guard !OfflineFlag.isOn, mayStart() else { throw CancellationError() }
            try save(track, part: part, fallbackExtension: source.fileExtension, quality: source.quality)
            progress[ref] = nil
            await finishSaved(track)
        } catch {
            if cancelled.remove(ref) != nil {
                progress[ref] = nil
            } else if Task.isCancelled {
                // загрузку оборвал «Удалить», а трек тут же попросили снова (`download`) — заново, первым
                if progress[ref] != nil {
                    progress[ref] = 0
                    pending.insert(track, at: 0)
                }
            } else if Self.diskFull(error) {
                progress[ref] = nil
                failed.insert(ref)
                if waitForDisk {
                    noSpace[ref] = track
                    for (other, task) in tasks where other != ref && progress[other] != nil { task.cancel() }
                }
                if !quiet.contains(ref) { message = t("Не хватает места для загрузки") }
            } else if OfflineFlag.isOn || !mayStart() {
                // оборвал офлайн или ушли с Wi‑Fi — ждать в начале очереди, без ошибки
                progress[ref] = 0
                pending.insert(track, at: 0)
            } else {
                progress[ref] = nil
                failed.insert(ref)
                if !quiet.contains(ref) { message = "Не скачался «\(track.title)»: \(error.localizedDescription)" }
            }
        }
    }

    /// Готовый файл, пришедший не из сервиса, — перенос с ПК по Wi‑Fi (`PCFileTransfer`): `.part` становится
    /// скачанным треком, как после обычной загрузки (обложка, текст рядом). Уже скачан или качается из сервиса —
    /// файл просто убираем (два писателя в один файл не пускаем).
    func adopt(_ track: Track, part: URL, mime: String, quality: String) async throws {
        let ref = track.ref
        guard localURL(ref) == nil, progress[ref] == nil else {
            try? FileManager.default.removeItem(at: part)
            return
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try save(track, part: part, fallbackExtension: Self.fileExtension(mime: mime), quality: quality)
        failed.remove(ref)
        quiet.remove(ref)
        if noSpace.removeValue(forKey: ref) != nil { pump() }
        await finishSaved(track)
    }

    /// После сохранения: обложка рядом и `onSaved` (текст песни).
    private func finishSaved(_ track: Track) async {
        let ref = track.ref
        if fetchesCovers, let cover = await fetchCover(track) {
            if entries[ref] != nil {
                entries[ref]?.cover = cover
                coverFiles.insert(cover)
                save()
            } else if !entries.values.contains(where: { $0.cover == cover }) {
                // удалили, пока качалась обложка
                try? FileManager.default.removeItem(at: coversDirectory.appendingPathComponent(cover))
            }
        }
        onSaved?(track)
    }

    /// MIME файла с ПК → расширение, если по байтам не узнали.
    static func fileExtension(mime: String) -> String {
        let mime = mime.lowercased()
        if mime.contains("flac") { return "flac" }
        if mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") { return "m4a" }
        return "mp3"
    }

    /// `.part` → файл с расширением по содержимому, запись в список.
    private func save(_ track: Track, part: URL, fallbackExtension: String, quality: String) throws {
        try Task.checkCancellation()
        let ref = track.ref
        let bytes = try DownloadBody.size(part)
        // расширение — по содержимому: FLAC Яндекса бывает и в MP4-контейнере, а AVPlayer
        // узнаёт формат локального файла по расширению
        let handle = try FileHandle(forReadingFrom: part)
        defer { try? handle.close() }
        let head = try handle.read(upToCount: 12) ?? Data()
        let ext = Self.sniffExtension(head) ?? fallbackExtension
        var name = Self.fileName(ref: ref, ext: ext)
        // Не удаляем прежнюю копию, даже если файл остался после сбоя между переносом и записью индекса.
        if FileManager.default.fileExists(atPath: directory.appendingPathComponent(name).path) {
            name = Self.fileName(ref: ref, ext: UUID().uuidString + "." + ext)
        }
        let target = directory.appendingPathComponent(name)
        let entry = Entry(track: track, file: name, quality: quality, bytes: bytes, hasCurrentQualityMetadata: true)
        let list = [entry] + downloaded.compactMap { $0.ref == ref ? nil : entries[$0.ref] }
        let data = try JSONEncoder().encode(list)
        try Task.checkCancellation()
        try commitIO.move(part, target)
        do {
            guard try DownloadBody.size(target) == bytes else { throw CocoaError(.fileReadCorruptFile) }
            Self.excludeFromBackup(target)
            try Task.checkCancellation()
            try commitIO.writeIndex(data, index)
        } catch {
            try? FileManager.default.removeItem(at: target)
            throw error
        }
        // Только после успешной записи индекса трек доступен в памяти и для onSaved.
        // Между чтением индекса и открытием трека файл мог исчезнуть.
        // Успешная повторная загрузка занимает ту же строку, без второго вхождения.
        if entries.updateValue(entry, forKey: ref) != nil { downloaded.removeAll { $0.ref == ref } }
        downloaded.insert(track, at: 0)
    }

    /// Обложка рядом с треком (одна на альбом): уже есть — та же; не скачалась — трек всё равно скачан.
    private func fetchCover(_ track: Track) async -> String? {
        guard let raw = track.coverURL, let url = URL(string: raw), url.scheme?.hasPrefix("http") == true else { return nil }
        let name = Self.coverName(raw)
        let target = coversDirectory.appendingPathComponent(name)
        if coverFiles.contains(name), StoredAudio.readable(target) { return name }
        let part = coversDirectory.appendingPathComponent(UUID().uuidString + ".part")
        defer { try? FileManager.default.removeItem(at: part) }
        do {
            if (try? DownloadBody.size(target)) != nil { return name }
            try FileManager.default.createDirectory(at: coversDirectory, withIntermediateDirectories: true)
            try await fetcher.fetch(url, to: part) { _ in }
            // Пока качали, другой трек того же альбома мог уже сохранить обложку.
            if (try? DownloadBody.size(target)) != nil { return name }
            _ = try DownloadBody.size(part)
            try FileManager.default.moveItem(at: part, to: target)
            Self.excludeFromBackup(target)
            return name
        } catch {
            return nil
        }
    }

    /// Имя файла обложки: FNV-1a от адреса без размера — у треков одного альбома совпадает.
    nonisolated static func coverName(_ url: String) -> String {
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in Covers.key(url).utf8 {
            hash ^= UInt64(byte)
            hash = hash &* 0x0000_0100_0000_01b3
        }
        return String(hash, radix: 16) + ".jpg"
    }

    /// Удалить скачанный (или прервать загрузку).
    func remove(_ ref: String) {
        _ = removeFile(ref, verified: nil)
    }

    /// Для подтверждённого пакета ошибка диска должна оставить строку доступной для повтора.
    func removeVerified(_ ref: String, stamp: AudioFileStamp) -> Bool {
        removeFile(ref, verified: stamp)
    }

    private func removeFile(_ ref: String, verified: AudioFileStamp?) -> Bool {
        if let verified {
            guard progress[ref] == nil, let file = localURL(ref), AudioFileStamp(path: file.path) == verified else { return false }
            do { try FileManager.default.removeItem(at: file) } catch { return false }
        }
        if progress[ref] != nil {
            if active.contains(ref) {
                cancelled.insert(ref)
                tasks[ref]?.cancel()
            }
            pending.removeAll { $0.ref == ref }
            progress[ref] = nil
        }
        if noSpace.removeValue(forKey: ref) != nil { pump() }
        failed.remove(ref)
        quiet.remove(ref)
        guard let entry = entries.removeValue(forKey: ref) else { return false }
        if verified == nil { try? FileManager.default.removeItem(at: directory.appendingPathComponent(entry.file)) }
        // обложку — только если она больше ни у кого из скачанных
        if let cover = entry.cover, !entries.values.contains(where: { $0.cover == cover }) {
            try? FileManager.default.removeItem(at: coversDirectory.appendingPathComponent(cover))
            coverFiles.remove(cover)
        }
        downloaded.removeAll { $0.ref == ref }
        save()
        onRemoved?(ref)
        return true
    }

    /// Удалить все загрузки (Хранилище).
    func removeAll() {
        let stalled = Array(noSpace.keys)
        noSpace.removeAll()
        for ref in Array(entries.keys) + Array(progress.keys) + stalled { remove(ref) }
    }

    /// `sc:123` → `sc_123.mp3`: только буквы, цифры, «-» и «_».
    static func fileName(ref: String, ext: String) -> String {
        let safe = String(ref.unicodeScalars.map { scalar -> Character in
            scalar.isASCII && (CharacterSet.alphanumerics.contains(scalar) || scalar == "-" || scalar == "_") ? Character(scalar) : "_"
        })
        return "\(safe).\(ext)"
    }

    private static func matchesFileName(_ name: String, ref: String, ext: String) -> Bool {
        if name == fileName(ref: ref, ext: ext) { return true }
        let parts = name.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, let id = UUID(uuidString: String(parts[1])) else { return false }
        return name == fileName(ref: ref, ext: id.uuidString + "." + ext)
    }

    /// Формат по первым байтам: `fLaC` — flac, `ftyp` на 4-м байте — m4a (MP4), `ID3` / кадр MPEG — mp3.
    /// Не узнали (или пришла страница ошибки) — nil.
    static func sniffExtension(_ head: Data) -> String? {
        let bytes = [UInt8](head.prefix(12))
        if bytes.starts(with: Array("fLaC".utf8)) { return "flac" }
        if bytes.count >= 8, Array(bytes[4 ..< 8]) == Array("ftyp".utf8) { return "m4a" }
        if bytes.starts(with: Array("ID3".utf8)) { return "mp3" }
        if bytes.count >= 2, bytes[0] == 0xFF, bytes[1] & 0xE0 == 0xE0 { return "mp3" }
        return nil
    }

    private static func excludeFromBackup(_ url: URL) {
        #if os(iOS)
        var url = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        #endif
    }

    private func save() {
        let list = downloaded.compactMap { entries[$0.ref] }
        guard let data = try? JSONEncoder().encode(list) else { return }
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try? commitIO.writeIndex(data, index)
    }
}

/// Скачивание файла с прогрессом: свой `URLSession` с делегатом (у async `download(for:)` прогресса нет).
/// `shared` — фоновая сессия: загрузка не рвётся, когда Sonar свёрнут (но после выгрузки приложения — заново).
/// `segments` — обычная, для кусков HLS и диапазонов GVideo (мелкие, фон им не нужен).
/// Фоновая сессия не видит `OfflineGuard` (`protocolClasses` ей не передаются) — офлайн проверяем сами.
final class FileDownloader: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    static let shared = FileDownloader(background: "com.folzy.sonar.downloads")
    static let segments = FileDownloader(background: nil)

    private struct Job {
        let task: URLSessionTask
        let destination: URL
        let maxBytes: Int64?
        let progress: @Sendable (Double) -> Void
        let continuation: CheckedContinuation<Void, Error>
        var failure: Error?
    }

    private let lock = NSLock()
    private var jobs: [Int: Job] = [:]
    /// Задаётся один раз в `init` (делегат — сам объект, до `super.init` его не передать).
    private var session: URLSession!

    private init(background identifier: String?) {
        super.init()
        var base = URLSessionConfiguration.default
        if let identifier {
            base = .background(withIdentifier: identifier)
            base.sessionSendsLaunchEvents = false
            base.isDiscretionary = false
        }
        session = URLSession(configuration: Net.configuration(base), delegate: self, delegateQueue: nil)
        // Фоновая сессия после перезапуска отдаёт и задачи прошлого запуска — ждать их некому, отменяем.
        // Свои отличаем по `jobs`: задача и запись о ней появляются под одним замком.
        session.getAllTasks { [weak self] tasks in
            guard let self else { return }
            self.lock.lock()
            let orphans = tasks.filter { self.jobs[$0.taskIdentifier] == nil }
            self.lock.unlock()
            orphans.forEach { $0.cancel() }
        }
    }

    func download(_ request: URLRequest, to destination: URL, maxBytes: Int64? = nil,
                  progress: @escaping @Sendable (Double) -> Void) async throws {
        if let maxBytes, maxBytes <= 0 { throw URLError(.dataLengthExceedsMaximum) }
        if OfflineFlag.isOn {
            OfflineFlag.noteBlocked()
            throw URLError(.notConnectedToInternet)
        }
        let handle = TaskHandle()
        // отмена задачи Swift (`DownloadStore.remove`) рвёт и загрузку URLSession
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                lock.lock()
                guard !Task.isCancelled, !OfflineFlag.isOn else {
                    lock.unlock()
                    continuation.resume(throwing: CancellationError())
                    return
                }
                let task = session.downloadTask(with: request)
                jobs[task.taskIdentifier] = Job(task: task, destination: destination, maxBytes: maxBytes,
                                                progress: progress, continuation: continuation)
                lock.unlock()
                task.resume()
                handle.set(task)
            }
        } onCancel: {
            handle.cancel()
        }
    }

    /// Задача URLSession для отмены из `onCancel`: отменили раньше, чем она появилась, — отменится сразу.
    private final class TaskHandle: @unchecked Sendable {
        private let lock = NSLock()
        private var task: URLSessionTask?
        private var cancelled = false

        func set(_ task: URLSessionTask) {
            lock.lock()
            self.task = task
            let cancel = cancelled
            lock.unlock()
            if cancel { task.cancel() }
        }

        func cancel() {
            lock.lock()
            cancelled = true
            let task = task
            lock.unlock()
            task?.cancel()
        }
    }

    /// Оборвать всё, что качается.
    func cancelAll() {
        // Асинхронный getAllTasks мог зацепить уже перезапущенную загрузку.
        let active = lock.withLock { jobs.values.map(\.task) }
        for task in active { task.cancel() }
    }

    /// Офлайн включили — обе сессии (`OfflineMode`).
    static func stopAll() {
        shared.cancelAll()
        segments.cancelAll()
    }

    private func job(_ id: Int) -> Job? {
        lock.lock()
        defer { lock.unlock() }
        return jobs[id]
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard let job = job(downloadTask.taskIdentifier) else { return }
        guard DownloadBody.withinLimit(job.maxBytes, received: totalBytesWritten, expected: totalBytesExpectedToWrite) else {
            lock.lock()
            jobs[downloadTask.taskIdentifier]?.failure = URLError(.dataLengthExceedsMaximum)
            lock.unlock()
            downloadTask.cancel()
            return
        }
        guard totalBytesExpectedToWrite > 0 else { return }
        job.progress(Double(totalBytesWritten) / Double(totalBytesExpectedToWrite))
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let job = job(downloadTask.taskIdentifier) else { return }
        // файл во временной папке живёт только до выхода из этого метода — переносим сразу
        var failure: Error?
        do {
            let range = downloadTask.originalRequest?.value(forHTTPHeaderField: "Range") != nil
            try DownloadBody.validate(location, response: downloadTask.response, requestedRange: range)
            if let limit = job.maxBytes, try DownloadBody.size(location) > limit {
                throw URLError(.dataLengthExceedsMaximum)
            }
            try FileManager.default.moveItem(at: location, to: job.destination)
        } catch {
            failure = error
        }
        lock.lock()
        jobs[downloadTask.taskIdentifier]?.failure = failure
        lock.unlock()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let job = jobs.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        guard let job else { return }
        if let failure = job.failure ?? error {
            job.continuation.resume(throwing: failure)
        } else {
            job.continuation.resume()
        }
    }
}
