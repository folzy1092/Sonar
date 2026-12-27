import CryptoKit
import Foundation

/// Локальная версия редактора. В архив не попадают адреса потоков, обложки,
/// файлы анализа, учётные данные и настройки глобального транспорта.
struct SetVersion: Codable, Equatable, Identifiable, Sendable {
    struct Row: Codable, Equatable, Sendable {
        let itemId: String?
        let ref: String
        let title: String
        let artist: String
        let durationMs: Int
        let available: Bool

        init(_ track: Track, itemId: String? = nil) {
            self.itemId = itemId
            ref = track.ref
            title = track.title
            artist = track.artist
            durationMs = track.durationMs
            available = track.available
        }
    }

    struct Source: Equatable, Sendable {
        let key: String
        let rows: [Row]

        init(key: String, tracks: [Track], itemIds: [String]? = nil) {
            self.key = key
            rows = tracks.prefix(SetBuilder.maxTracks).enumerated().map { index, track in
                Row(track, itemId: itemIds.flatMap { $0.indices.contains(index) ? $0[index] : nil })
            }
        }
    }

    struct Replacement: Codable, Equatable, Sendable {
        let slot: Int
        let row: Row
        let volume: UInt64
        let inode: UInt64
        let modified: Date
        let bytes: Int64

        init(slot: Int, track: Track, stamp: AudioFileStamp) {
            self.slot = slot
            row = Row(track)
            volume = stamp.id.volume
            inode = stamp.id.inode
            modified = stamp.modified
            bytes = stamp.bytes
        }
    }

    struct Estimate: Codable, Equatable, Sendable {
        let durationMs, remainingMs, overlapMs, skippedMs, dryMs: Double
        let nextMs: Double?
        let fallbacks, unknown: Int

        init(_ timed: TimedSet) {
            durationMs = timed.durationMs
            remainingMs = timed.remainingMs
            overlapMs = timed.overlapMs
            skippedMs = timed.skippedMs
            dryMs = timed.dryMs
            nextMs = timed.nextMs
            fallbacks = timed.fallbacks
            unknown = timed.unknown
        }

        func valid(minutes: Int) -> Bool {
            let times = [durationMs, remainingMs, overlapMs, skippedMs, dryMs, nextMs ?? 0]
            return times.allSatisfy { $0.isFinite && (0...Double(Int32.max)).contains($0) } &&
                abs(durationMs + remainingMs - Double(minutes * 60_000)) < 1 &&
                (0...SetBuilder.maxTracks).contains(fallbacks) && (0...SetBuilder.maxTracks).contains(unknown)
        }
    }

    let schema: Int
    let id: UUID
    let createdMs: Int
    let beforeRestore: Bool
    let sourceKey: String
    let source: [Row]
    let order: [Int]
    let pins: [Int]
    let baseOrder: [Int]?
    let basePins: [Int]
    let curve: String
    let minutes: Int
    let energy: [Int]?
    let replacement: Replacement?
    let transitions: [SetTransitionPoint]
    let estimate: Estimate?

    init(source: Source, draft: SetDraft, replacement: Replacement?, transitions: [SetTransitionPoint],
         beforeRestore: Bool) {
        schema = 1
        id = UUID()
        createdMs = Int(Date().timeIntervalSince1970 * 1000)
        self.beforeRestore = beforeRestore
        sourceKey = source.key
        self.source = source.rows
        order = draft.result?.rows.compactMap(\.slot) ?? []
        pins = draft.pins.sorted()
        baseOrder = draft.baseOrder
        basePins = draft.basePins.sorted()
        curve = draft.curve.rawValue
        minutes = draft.length.rawValue
        energy = draft.energy.map { [$0.warmup, $0.peak, $0.finish] }
        self.replacement = replacement
        self.transitions = transitions
        estimate = draft.timed.map(Estimate.init)
    }

    func matches(_ current: Source) -> Bool {
        current.key == sourceKey && current.rows == source
    }

    func row(at slot: Int) -> Row {
        if let replacement, replacement.slot == slot { return replacement.row }
        return source[slot]
    }

    var valid: Bool {
        let ids = source.compactMap(\.itemId)
        guard schema == 1, createdMs > 0, !sourceKey.isEmpty,
              (1...SetBuilder.maxTracks).contains(source.count), !source.contains(where: { $0.ref.isEmpty }),
              ids.isEmpty || (ids.count == source.count && !ids.contains("") && Set(ids).count == ids.count),
              !order.isEmpty, order.allSatisfy(source.indices.contains), Set(order).count == order.count,
              Set(pins).count == pins.count, Set(pins).isSubset(of: Set(order)),
              SetCurve(rawValue: curve) != nil, SetLength(rawValue: minutes) != nil,
              minutes == 0 ? estimate == nil && order.count == source.count : estimate?.valid(minutes: minutes) == true,
              transitions.count == order.count - 1 else { return false }
        if let baseOrder, Set(baseOrder).count != baseOrder.count || !baseOrder.allSatisfy(source.indices.contains) { return false }
        guard Set(basePins).count == basePins.count, basePins.allSatisfy(source.indices.contains) else { return false }
        if let replacement {
            guard source.indices.contains(replacement.slot), !replacement.row.ref.isEmpty,
                  replacement.row.available, replacement.row.durationMs > 0, replacement.bytes > 0,
                  !source.contains(where: { $0.ref == replacement.row.ref }) else { return false }
        }
        if let energy, energy.count != 3 || !energy.allSatisfy({ (0...100).contains($0) && $0 % 5 == 0 }) { return false }
        return transitions.enumerated().allSatisfy { i, pair in
            pair.from == order[i] && pair.to == order[i + 1] && pair.valid
        }
    }

    /// Существующие метки — снимок прогноза, а не команда активным декам.
    /// Восстановление не вызывает повторную сортировку и не меняет профиль звука.
    func restored(in current: Source, input: [SetInput], revision: Int) -> SetDraft? {
        guard valid, matches(current), input.count == source.count,
              input.indices.allSatisfy({ input[$0].ref == row(at: $0).ref }),
              let curve = SetCurve(rawValue: curve), let length = SetLength(rawValue: minutes) else { return nil }
        let result = SetSlots.rank(input, slots: order)
        let timed = estimate.map {
            TimedSet(result: result, durationMs: $0.durationMs, remainingMs: $0.remainingMs, overlapMs: $0.overlapMs,
                     skippedMs: $0.skippedMs, dryMs: $0.dryMs, nextMs: $0.nextMs, fallbacks: $0.fallbacks,
                     unknown: $0.unknown, transitions: transitions)
        }
        return SetDraft(restoring: result, curve: curve, length: length, pins: Set(pins),
                        energy: energy.map { SetEnergy($0[0], $0[1], $0[2]) }, timed: timed,
                        transitions: transitions, baseOrder: baseOrder, basePins: Set(basePins), revision: revision)
    }
}

/// Отдельный файл на каждую версию в области ListeningOwner. Повреждённая запись
/// не перезаписывается и не мешает прочитать соседние версии.
struct SetVersionArchive: Sendable {
    private let directory: URL
    private let key: String

    init(ownerDirectory: URL, sourceKey: String) {
        key = sourceKey
        let digest = SHA256.hash(data: Data(sourceKey.utf8)).map { String(format: "%02x", $0) }.joined()
        directory = ownerDirectory.appendingPathComponent("set-versions-v1", isDirectory: true)
            .appendingPathComponent(digest, isDirectory: true)
    }

    private func url(_ id: UUID) -> URL { directory.appendingPathComponent(id.uuidString + ".json") }

    func read(_ id: UUID) throws -> SetVersion {
        let version = try JSONDecoder().decode(SetVersion.self, from: Data(contentsOf: url(id)))
        guard version.id == id, version.sourceKey == key, version.valid else { throw CocoaError(.fileReadCorruptFile) }
        return version
    }

    func history() throws -> [SetVersion] {
        guard FileManager.default.fileExists(atPath: directory.path) else { return [] }
        let contents = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        return try contents.compactMap { url -> SetVersion? in
            try Task.checkCancellation()
            guard url.pathExtension == "json", let id = UUID(uuidString: url.deletingPathExtension().lastPathComponent)
            else { return nil }
            return try? read(id)
        }.sorted { $0.createdMs > $1.createdMs }
    }

    func append(_ version: SetVersion) throws {
        guard version.sourceKey == key, version.valid else { throw CocoaError(.fileWriteUnknown) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        guard !FileManager.default.fileExists(atPath: url(version.id).path) else { throw CocoaError(.fileWriteFileExists) }
        try JSONEncoder().encode(version).write(to: url(version.id), options: .atomic)
        guard try read(version.id) == version else { throw CocoaError(.fileWriteUnknown) }
    }
}
