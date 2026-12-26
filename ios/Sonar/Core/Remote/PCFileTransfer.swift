import Foundation

/// Файл из скачанного на ПК (`file_list`, docs/API.md «Пульт» → «Перенос скачанного»).
struct PCFile: Codable, Equatable, Sendable {
    let ref: String
    let size: Int64
    let mime: String
    let track: Track
    /// Время изменения файла на ПК (мс): вместе с `size` — отпечаток версии файла. Старый ПК его не шлёт.
    var stamp: Int64? = nil
}

/// Кусок файла (`file_chunk`): `data` — base64 в JSON, `done` — последний кусок.
struct PCFileChunk: Codable, Equatable, Sendable {
    let ref: String
    let offset: Int64
    let size: Int64
    let mime: String
    let data: Data
    let done: Bool
    var stamp: Int64? = nil
}

/// Откуда берём файлы: в жизни — `LANSyncTransport` (связь пульта), в тестах — подделка.
@MainActor
protocol PCFileSource: AnyObject {
    func fileList(from: Int) async throws -> (files: [PCFile], next: Int?)
    func fileChunk(ref: String, offset: Int64) async throws -> PCFileChunk
    func close()
}

extension LANSyncTransport: PCFileSource {}

/// «Забрать скачанное с ПК»: что скачано на ПК и чего нет на телефоне — по Wi‑Fi через связь пульта, по одному
/// файлу кусками. Оборвалось — следующий раз докачиваем с размера своего `.part`. Готовый файл ложится в
/// «Скачанное» (`DownloadStore.adopt`) и играет без сети, как скачанный из сервиса.
@MainActor
@Observable
final class PCFileTransfer {
    /// Страниц `file_list` за раз — защита от ПК, который вечно отвечает `next`.
    static let maxPages = 200
    /// Сколько раз файл может смениться на ПК посреди переноса, прежде чем бросим.
    static let maxRestarts = 1
    /// Больше трека не бывает: ПК, который обещает больше, — сломан, такой файл не берём.
    static let maxFileBytes: Int64 = 2 << 30

    /// `.part` — в Caches: tmp система чистит при каждом удобном случае, и докачка теряла бы смысл.
    static let shared = PCFileTransfer(
        store: DownloadStore.shared,
        parts: (FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory).appendingPathComponent("sonar-pc-files", isDirectory: true))

    private(set) var running = false
    /// Сколько файлов уже забрали / сколько надо в этом заходе.
    private(set) var done = 0
    private(set) var total = 0
    /// 0…1 — текущий файл.
    private(set) var fileProgress: Double = 0
    private(set) var lastError: String?
    /// Итог прошлого захода: сколько забрали (nil — ещё не забирали).
    private(set) var lastCount: Int?

    @ObservationIgnored private let store: DownloadStore
    @ObservationIgnored private let parts: URL
    @ObservationIgnored var isOffline: () -> Bool = { OfflineFlag.isOn }

    init(store: DownloadStore, parts: URL) {
        self.store = store
        self.parts = parts
    }

    /// Забрать с привязанного пультом ПК.
    func run(pc: RemoteSyncPC) async {
        guard !running else { return }
        guard let key = RemoteControl.key(for: pc.id) else {
            lastError = t(RemoteSyncError.refused("not_paired").russian)
            return
        }
        let transport = LANSyncTransport(pcID: pc.id, key: key, device: RemoteControl.device,
                                         known: RemoteControl.shared.target)
        await run(source: transport)
    }

    func run(source: PCFileSource) async {
        defer { source.close() }
        guard !running else { return }
        guard !isOffline() else {
            lastError = t(RemoteSyncError.refused("offline").russian)
            return
        }
        running = true
        defer { running = false }
        lastError = nil
        done = 0
        total = 0
        fileProgress = 0
        do {
            let todo = try await missing(source)
            total = todo.count
            for file in todo {
                guard !isOffline() else { throw RemoteSyncError.refused("offline") }
                try Task.checkCancellation()
                guard !store.isQueued(file.ref), store.localURL(file.ref) == nil else {
                    total -= 1
                    continue
                }
                do {
                    try await fetch(file, from: source)
                    done += 1
                } catch RemoteSyncError.refused("not_found") {
                    total -= 1 // на ПК файл успели удалить — не ошибка
                }
                fileProgress = 0
            }
            lastCount = done
        } catch {
            lastError = (error as? RemoteSyncError).map { t($0.russian) } ?? error.localizedDescription
        }
    }

    /// Всё скачанное на ПК, кроме того, что уже есть на телефоне или стоит в очереди «Скачать».
    private func missing(_ source: PCFileSource) async throws -> [PCFile] {
        var all: [PCFile] = []
        var from = 0
        for _ in 0..<Self.maxPages {
            let page = try await source.fileList(from: from)
            all += page.files
            guard let next = page.next, next > from else { break }
            from = next
        }
        let files = store.fileSnapshot
        let limit = Self.maxFileBytes
        return await Task.detached(priority: .utility) { [all] in
            var seen = files.queued
            return all.filter {
                (0...limit).contains($0.size) && seen.insert($0.ref).inserted && !files.hasAudio($0.ref)
            }
        }.value
    }

    /// Один файл: дописываем `.part` с его размера и кладём в «Скачанное».
    private func fetch(_ file: PCFile, from source: PCFileSource) async throws {
        try FileManager.default.createDirectory(at: parts, withIntermediateDirectories: true)
        let part = parts.appendingPathComponent(DownloadStore.fileName(ref: file.ref, ext: "part"))
        let mime = try await download(file, into: part, from: source)
        try await store.adopt(file.track, part: part, mime: mime, quality: t("С ПК"))
        try? FileManager.default.removeItem(at: Self.printURL(part))
    }

    /// Кусками с размера `.part`, сверяя отступ каждого куска; файл на ПК сменился (другой размер или время
    /// изменения) — заново. Рядом с `.part` лежит отпечаток версии (`.print`): не совпал с нынешним — `.part` от
    /// другой версии файла, докачивать его нельзя. Возвращает MIME последнего куска.
    private func download(_ file: PCFile, into part: URL, from source: PCFileSource) async throws -> String {
        var expected = file.size
        var stamp = file.stamp
        var offset = Self.size(of: part)
        if offset > expected || Self.readPrint(part) != Self.print(size: expected, stamp: stamp) { offset = 0 }
        try Self.writePrint(part, size: expected, stamp: stamp)
        if !FileManager.default.fileExists(atPath: part.path) {
            FileManager.default.createFile(atPath: part.path, contents: nil)
        }
        let handle = try FileHandle(forWritingTo: part)
        defer { try? handle.close() }
        try handle.truncate(atOffset: UInt64(offset))
        var mime = file.mime
        var restarts = 0
        while true {
            let chunk = try await source.fileChunk(ref: file.ref, offset: offset)
            guard chunk.ref == file.ref, chunk.offset == offset else { throw RemoteSyncError.badReply }
            if chunk.size != expected || (chunk.stamp != nil && chunk.stamp != stamp) {
                guard restarts < Self.maxRestarts, (0...Self.maxFileBytes).contains(chunk.size) else {
                    throw RemoteSyncError.badReply
                }
                restarts += 1
                try handle.truncate(atOffset: 0)
                offset = 0
                expected = chunk.size
                stamp = chunk.stamp
                try Self.writePrint(part, size: expected, stamp: stamp)
                continue
            }
            try handle.write(contentsOf: chunk.data)
            offset += Int64(chunk.data.count)
            mime = chunk.mime
            fileProgress = expected > 0 ? min(1, Double(offset) / Double(expected)) : 1
            if chunk.done { break }
            guard !chunk.data.isEmpty, offset < expected else { throw RemoteSyncError.badReply }
        }
        guard offset == expected else { throw RemoteSyncError.badReply }
        return mime
    }

    static func printURL(_ part: URL) -> URL { part.appendingPathExtension("print") }

    static func print(size: Int64, stamp: Int64?) -> String { "\(size):\(stamp.map(String.init) ?? "-")" }

    private static func readPrint(_ part: URL) -> String? {
        (try? Data(contentsOf: printURL(part))).map { String(decoding: $0, as: UTF8.self) }
    }

    private static func writePrint(_ part: URL, size: Int64, stamp: Int64?) throws {
        try Data(print(size: size, stamp: stamp).utf8).write(to: printURL(part), options: .atomic)
    }

    private static func size(of url: URL) -> Int64 {
        ((try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? NSNumber)?.int64Value ?? 0
    }
}
