import Foundation

/// Одна выдача Sonar Mix и её исход — строка `wave_events` клиента ПК (`store/wave_events.rs`, WAVE.md §3а).
/// В синке тип `wave_event`, ключ — `id`, значение — всё остальное (без `features_json`, как у ПК).
struct WaveEvent: Codable, Equatable, Sendable {
    var id: String
    var deviceId: String
    var sessionId: String
    var ref: String
    /// Главный артист в нижнем регистре (`Track.artistKey` = `wave::artist_key`).
    var artist: String
    var mode: String
    /// Откуда кандидат: `similar` / `hop2` / `liked` / `seed`.
    var source: String
    var seedRef: String?
    /// Мс с 1970.
    var servedAt: Int64
    var reward: Double?
    var listenedMs: Int64?
    var endedAt: Int64?

    enum CodingKeys: String, CodingKey {
        case id, ref, artist, mode, source, reward
        case deviceId = "device_id"
        case sessionId = "session_id"
        case seedRef = "seed_ref"
        case servedAt = "served_at"
        case listenedMs = "listened_ms"
        case endedAt = "ended_at"
    }

    /// Значение операции синка: как у ПК, без `id` (он — ключ).
    var syncValue: JSONValue {
        let object: [String: JSONValue] = [
            "device_id": .string(deviceId), "session_id": .string(sessionId), "ref": .string(ref),
            "artist": .string(artist), "mode": .string(mode), "source": .string(source),
            "served_at": .int(Int(servedAt)),
            "seed_ref": seedRef.map(JSONValue.string) ?? .null,
            "reward": reward.map(JSONValue.double) ?? .null,
            "listened_ms": listenedMs.map { JSONValue.int(Int($0)) } ?? .null,
            "ended_at": endedAt.map { JSONValue.int(Int($0)) } ?? .null,
        ]
        return .object(object)
    }

    /// Из пришедшей операции. nil — удаление или без `ref` / `served_at` (такое ПК не шлёт).
    init?(id: String, value: JSONValue) {
        guard let ref = value["ref"].string, !ref.isEmpty, let servedAt = value["served_at"].int64 else { return nil }
        self.init(id: id, deviceId: value["device_id"].string ?? "", sessionId: value["session_id"].string ?? "",
                  ref: ref, artist: value["artist"].string ?? "", mode: value["mode"].string ?? "own",
                  source: value["source"].string ?? "similar", seedRef: value["seed_ref"].string, servedAt: servedAt,
                  reward: value["reward"].number, listenedMs: value["listened_ms"].int64, endedAt: value["ended_at"].int64)
    }

    init(id: String, deviceId: String, sessionId: String, ref: String, artist: String, mode: String, source: String,
         seedRef: String?, servedAt: Int64, reward: Double? = nil, listenedMs: Int64? = nil, endedAt: Int64? = nil) {
        self.id = id
        self.deviceId = deviceId
        self.sessionId = sessionId
        self.ref = ref
        self.artist = artist
        self.mode = mode
        self.source = source
        self.seedRef = seedRef
        self.servedAt = servedAt
        self.reward = reward
        self.listenedMs = listenedMs
        self.endedAt = endedAt
    }

    /// Исход уже есть — не перезаписываем (как `COALESCE` в `apply` ПК); нет — берём пришедший.
    func merged(with other: WaveEvent) -> WaveEvent {
        var out = self
        out.reward = reward ?? other.reward
        out.listenedMs = listenedMs ?? other.listenedMs
        out.endedAt = endedAt ?? other.endedAt
        return out
    }
}

/// Журнал волны на телефоне: что Sonar Mix выдал и чем кончилось. Сам телефон по нему пока не учится —
/// журнал едет в синк, и ПК видит выдачи с телефона в своей сводке и обучении.
/// Хранится JSON-файлом; держим 60 дней (ПК — 180: на телефоне журнал синка и файл переписываются целиком).
@MainActor
final class WaveEventLog {
    static let keepDays: Int64 = 60
    static let dayMs: Int64 = 86_400_000

    static let shared = WaveEventLog(
        file: FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("Sonar/wave_events.json"),
        deviceId: { AccountStore.shared.vault.deviceId })

    /// По возрастанию `servedAt`.
    private(set) var events: [WaveEvent] = []
    /// Своя запись (не пришедшая синком) — синку пора сверяться.
    var onChange: (() -> Void)?
    var now: () -> Int64

    private let file: URL?
    private let deviceId: () -> String

    init(file: URL?, deviceId: @escaping () -> String,
         now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.file = file
        self.deviceId = deviceId
        self.now = now
        if let file, let data = try? Data(contentsOf: file),
           let saved = try? JSONDecoder().decode([WaveEvent].self, from: data) {
            events = saved.sorted { $0.servedAt < $1.servedAt }
        }
        if prune() { save() }
    }

    /// Старше `keepDays` — не храним и не принимаем.
    func isExpired(servedAt: Int64) -> Bool {
        servedAt < now() - Self.keepDays * Self.dayMs
    }

    /// Порция выдана. `items` — трек, откуда он и от какого сида.
    func served(sessionId: String, mode: String, items: [(track: Track, source: String, seedRef: String?)]) {
        guard !items.isEmpty else { return }
        let at = now()
        let device = deviceId()
        for item in items {
            events.append(WaveEvent(id: Self.newId(), deviceId: device, sessionId: sessionId, ref: item.track.ref,
                                    artist: item.track.artistKey, mode: mode, source: item.source,
                                    seedRef: item.seedRef, servedAt: at))
        }
        prune()
        save()
        onChange?()
    }

    /// Трек сменился: исход — последней незакрытой выдаче этого трека в сессии (`finish_wave_event` ПК).
    func finish(sessionId: String, ref: String, reward: Double, listenedMs: Int) {
        guard let index = events.lastIndex(where: { $0.sessionId == sessionId && $0.ref == ref && $0.endedAt == nil })
        else { return }
        events[index].reward = reward
        events[index].listenedMs = Int64(max(0, listenedMs))
        events[index].endedAt = now()
        save()
        onChange?()
    }

    /// Пришло синком. `onChange` не дёргаем: синк сам сверится после применения.
    func merge(_ incoming: WaveEvent) {
        guard !isExpired(servedAt: incoming.servedAt) else { return }
        if let index = events.firstIndex(where: { $0.id == incoming.id }) {
            let merged = events[index].merged(with: incoming)
            guard merged != events[index] else { return }
            events[index] = merged
        } else {
            let at = events.firstIndex { $0.servedAt > incoming.servedAt } ?? events.endIndex
            events.insert(incoming, at: at)
        }
        save()
    }

    /// `we_` + время в мс (36-ричное — растёт) + случайный хвост: сортируется по времени, как `new_id` ПК.
    static func newId() -> String {
        let time = String(Int64(Date().timeIntervalSince1970 * 1000), radix: 36)
        let random = UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16).lowercased()
        return "we_\(time)\(random)"
    }

    @discardableResult
    private func prune() -> Bool {
        let before = events.count
        events.removeAll { isExpired(servedAt: $0.servedAt) }
        return events.count != before
    }

    private func save() {
        guard let file, let data = try? JSONEncoder().encode(events) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }
}

/// `wave_event` в синке: свои выдачи уходят, чужие (с ПК) ложатся в журнал. Удалений у событий нет —
/// пришедший `.null` и старое молча пропускаем; подрезанное по сроку уходит из журнала синка без tombstone.
@MainActor
final class WaveEventSyncAdapter: SyncAdapter {
    static let type = "wave_event"
    let types: Set<String> = [WaveEventSyncAdapter.type]
    private let log: WaveEventLog

    init(log: WaveEventLog) {
        self.log = log
    }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        var out: [SyncKey: JSONValue] = [:]
        for event in log.events where !log.isExpired(servedAt: event.servedAt) {
            out[SyncKey(Self.type, event.id)] = event.syncValue
        }
        return out
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        if let event = WaveEvent(id: change.key, value: change.value) { log.merge(event) }
        return true
    }

    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool {
        guard let servedAt = value["served_at"].int64 else { return true }
        return log.isExpired(servedAt: servedAt)
    }
}
