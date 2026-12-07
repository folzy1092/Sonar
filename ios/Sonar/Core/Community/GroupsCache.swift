import Foundation

/// Последний удачный ответ `GET /groups` на диске, по аккаунту. Сервер не ответил (LTE, 5xx, таймаут) — «Сообщество» показывает
/// чаты и последние сообщения отсюда с пометкой «нет связи», а не пустой список. Хранится сырой JSON сервера: тот же
/// `GroupsCore.parse` читает и свежий ответ, и кэш, поэтому второго формата нет. Чистая часть — тесты `GroupsCacheTests`.
struct GroupsCacheFile: Codable, Sendable, Equatable {
    /// Ник, чей ответ сохранён: у другого аккаунта чужие чаты не показываем.
    var owner: String
    /// Когда сохранено (мс).
    var savedAt: Int
    /// Тело ответа сервера как есть.
    var payload: Data
}

enum GroupsCache {
    /// Что показываем после попытки загрузки.
    struct Pick: Sendable {
        var payload: Data
        var state: GroupsState
        /// Взято из кэша: сервер не ответил.
        var stale: Bool
    }

    static func encode(owner: String, payload: Data, now: Int) -> Data? {
        guard !owner.isEmpty else { return nil }
        return try? JSONEncoder().encode(GroupsCacheFile(owner: owner, savedAt: now, payload: payload))
    }

    /// Тело ответа из файла кэша; nil — файл битый, чужой аккаунт или внутри не список чатов.
    static func decode(_ file: Data, owner: String) -> Data? {
        guard !owner.isEmpty,
              let cache = try? JSONDecoder().decode(GroupsCacheFile.self, from: file),
              cache.owner == owner, GroupsCore.parse(cache.payload) != nil else { return nil }
        return cache.payload
    }

    /// Свежий ответ главнее; не пришёл или не разобрался — кэш с пометкой `stale`; нет ничего — nil.
    static func resolve(fresh: Data?, cached: Data?) -> Pick? {
        if let fresh, let state = GroupsCore.parse(fresh) { return Pick(payload: fresh, state: state, stale: false) }
        if let cached, let state = GroupsCore.parse(cached) { return Pick(payload: cached, state: state, stale: true) }
        return nil
    }

    /// Файл кэша: `Application Support/Sonar/groups-cache.json` (рядом `home.json` и прочие).
    static func defaultFile() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("Sonar/groups-cache.json")
    }

    static func read(owner: String, file: URL = defaultFile()) -> Data? {
        guard let data = try? Data(contentsOf: file) else { return nil }
        return decode(data, owner: owner)
    }

    static func write(owner: String, payload: Data, now: Int, file: URL = defaultFile()) {
        guard let data = encode(owner: owner, payload: payload, now: now) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }

    /// Выход из аккаунта: чужие чаты на диске не оставляем (читать их всё равно некому, но файл не должен жить вечно).
    static func clear(file: URL = defaultFile()) {
        try? FileManager.default.removeItem(at: file)
    }
}
