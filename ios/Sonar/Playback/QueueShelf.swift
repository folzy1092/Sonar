import Foundation

/// Один файл — одна именованная очередь. Небольшой заголовок и обычный снимок
/// фиксируются вместе. Для списка читаем только заголовки, без тысяч записей.
actor QueueShelf {
    static let shared = QueueShelf()

    struct Scope: Equatable, Sendable {
        let directory: URL
        let account: String

        init(owner: URL, account: String) {
            directory = owner.appendingPathComponent("queues-v1", isDirectory: true)
            self.account = account
        }

        fileprivate func file(_ id: UUID) -> URL {
            directory.appendingPathComponent(id.uuidString).appendingPathExtension("queue")
        }
    }

    struct Label: Codable, Identifiable, Hashable, Sendable {
        let id: UUID
        let name: String
        let title: String
        let position: Double
        let count: Int
        let shuffle: Bool
        let savedAt: Date

        fileprivate var valid: Bool {
            !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
                name.unicodeScalars.count <= 80 && position.isFinite && position >= 0 && position < 1e9 &&
                (1...2000).contains(count)
        }
    }

    enum Failure: Error { case invalid, duplicate }
    private static let headerLimit = 8192

    private func read(_ file: URL) throws -> Label {
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        guard let data = try handle.read(upToCount: Self.headerLimit),
              let end = data.firstIndex(of: 10) else { throw Failure.invalid }
        let label = try JSONDecoder().decode(Label.self, from: data[..<end])
        guard label.valid, label.id.uuidString == file.deletingPathExtension().lastPathComponent else { throw Failure.invalid }
        return label
    }

    func labels(_ scope: Scope) throws -> [Label] {
        let fm = FileManager.default
        guard fm.fileExists(atPath: scope.directory.path) else { return [] }
        let urls = try fm.contentsOfDirectory(at: scope.directory, includingPropertiesForKeys: nil)
        return urls.filter { $0.pathExtension == "queue" }.compactMap { try? read($0) }.sorted { $0.savedAt > $1.savedAt }
    }

    @discardableResult
    func remember(_ snapshot: PlaybackSnapshot, name: String, in scope: Scope) throws -> Label {
        let time = Date()
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard snapshot.privacy == nil, snapshot.order.count <= 2000, let current = snapshot.current,
              let encoded = SnapshotCodec.encode(snapshot, account: scope.account, seq: 0, savedAt: time),
              let saved = SnapshotCodec.parse(encoded, account: scope.account),
              saved.order.count == snapshot.order.count else { throw Failure.invalid }
        let label = Label(id: UUID(), name: name, title: String(current.title.prefix(240)),
                          position: saved.position, count: saved.order.count, shuffle: saved.shuffle, savedAt: time)
        guard label.valid else { throw Failure.invalid }
        guard try !labels(scope).contains(where: { $0.name.lowercased() == name.lowercased() }) else { throw Failure.duplicate }
        var data = try JSONEncoder().encode(label)
        guard data.count < Self.headerLimit else { throw Failure.invalid }
        data.append(10)
        data.append(contentsOf: encoded.utf8)
        try Task.checkCancellation()
        try FileManager.default.createDirectory(at: scope.directory, withIntermediateDirectories: true)
        try data.write(to: scope.file(label.id), options: .atomic)
        return label
    }

    func recall(_ label: Label, in scope: Scope) throws -> PlaybackSnapshot {
        let url = scope.file(label.id)
        guard try read(url) == label else { throw Failure.invalid }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        guard let data = try handle.read(upToCount: Self.headerLimit + SnapshotCodec.maxBodyBytes + 1),
              let end = data.firstIndex(of: 10), data.count - end - 1 <= SnapshotCodec.maxBodyBytes,
              let body = String(data: data[(end + 1)...], encoding: .utf8),
              let snap = SnapshotCodec.parse(body, account: scope.account),
              snap.order.count == label.count, snap.shuffle == label.shuffle, snap.position == label.position,
              let current = snap.current, current.title.prefix(240) == label.title else { throw Failure.invalid }
        return snap
    }

    func forget(_ label: Label, in scope: Scope) throws {
        let file = scope.file(label.id)
        guard try read(file) == label else { throw Failure.invalid }
        try Task.checkCancellation()
        try FileManager.default.removeItem(at: file)
    }
}

extension QueueShelf {
    /// Не отдаём команду смены очереди, пока не найдено хотя бы одно
    /// доступное вхождение. Секунда не переносится с пропавшего на соседнее.
    static func restorable(_ snapshot: PlaybackSnapshot, offline: Bool, available: (Track) -> Bool) -> PlaybackSnapshot? {
        guard snapshot.current != nil,
              snapshot.order.contains(where: { snapshot.tracks.indices.contains($0) && available(snapshot.tracks[$0]) }),
              let queue = SnapshotRestore.queue(tracks: snapshot.tracks, order: snapshot.order, pos: snapshot.pos,
                                                 offline: offline, automatic: snapshot.automatic.intersection(snapshot.order),
                                                 playlistQueue: snapshot.playlistQueue, origin: snapshot.origin, marks: snapshot.marks, isAvailable: available)
        else { return nil }
        var saved = snapshot
        saved.tracks = queue.tracks
        saved.order = queue.order
        saved.pos = queue.pos
        if queue.moved { saved.position = 0 }
        saved.autoIndices = queue.automatic.sorted()
        saved.playlistQueue = queue.playlistQueue
        saved.origin = queue.origin
        saved.marks = queue.marks
        return saved
    }
}
