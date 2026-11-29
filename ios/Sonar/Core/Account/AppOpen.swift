import Foundation

/// «Открыл плеер» для дашборда админки (docs/PACK_1.md §5а, API.md «POST /events») — как ПК `app_open.rs`:
/// отметка при запуске и при возврате на экран, не чаще раза в час (день считает сервер в поясе админки — так ни один
/// день не теряется); копится в `UserDefaults` (без сети, в офлайне,
/// без входа) и уходит пачкой после удачного обмена с сервером. Платформу и устройство сервер берёт из сессии.
enum AppOpen {
    static let key = "app_open_pending"
    static let lastKey = "app_open_last"
    /// Старше недели сервер не примет (`events.PAST_MAX_MS`).
    static let maxAgeMs: Int64 = 7 * 86_400_000
    static let maxKeep = 50
    static let everyMs: Int64 = 3_600_000

    /// Добавить `now`, если прошлая отметка была раньше часа (или «в будущем» — часы перевели назад);
    /// `nil` — добавлять нечего.
    static func note(_ list: [Int64], last: Int64, now: Int64) -> [Int64]? {
        if last > 0, last <= now, now - last < everyMs { return nil }
        return fresh(list + [now], now: now)
    }

    /// Только то, что сервер ещё примет, и не больше `maxKeep` последних.
    static func fresh(_ list: [Int64], now: Int64) -> [Int64] {
        let kept = Array(Set(list.filter { $0 > now - maxAgeMs && $0 <= now + 300_000 })).sorted()
        return Array(kept.suffix(maxKeep))
    }

    struct Event: Encodable, Equatable {
        let kind: String
        let at: Int64
    }

    struct Body: Encodable, Equatable {
        let events: [Event]
    }

    static func body(_ list: [Int64]) -> Body {
        Body(events: list.map { Event(kind: "open", at: $0) })
    }

    // MARK: — хранение

    static func pending(_ defaults: UserDefaults = .standard, now: Int64) -> [Int64] {
        fresh(stored(defaults), now: now)
    }

    @MainActor
    static func record(_ defaults: UserDefaults = .standard, now: Int64) {
        let last = Int64(defaults.double(forKey: lastKey))
        guard let list = note(stored(defaults), last: last, now: now) else { return }
        defaults.set(list.map { NSNumber(value: $0) }, forKey: key)
        defaults.set(Double(now), forKey: lastKey)
    }

    /// Вышли из аккаунта: открытия этого аккаунта не уйдут от имени следующего.
    @MainActor
    static func clear(_ defaults: UserDefaults = .standard) {
        defaults.removeObject(forKey: key)
    }

    /// Ушли на сервер — убрать (добавленные за время отправки остаются).
    @MainActor
    static func drop(_ sent: [Int64], _ defaults: UserDefaults = .standard) {
        let left = stored(defaults).filter { !sent.contains($0) }
        defaults.set(left.map { NSNumber(value: $0) }, forKey: key)
    }

    private static func stored(_ defaults: UserDefaults) -> [Int64] {
        (defaults.array(forKey: key) as? [NSNumber])?.map(\.int64Value) ?? []
    }

    static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    /// Отправить накопленное (зовёт `SyncService` после удачного обмена). Сбой — очередь остаётся до следующего раза.
    @MainActor
    static func flush(client: APIClient, defaults: UserDefaults = .standard) async {
        let list = pending(defaults, now: nowMs())
        guard !list.isEmpty else { return }
        do {
            try await client.call("POST", "events", body: body(list))
            drop(list, defaults)
        } catch {
            // уйдёт со следующим обменом
        }
    }
}
