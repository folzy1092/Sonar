import Foundation

/// Доступен ли Яндекс с этого iPhone — серверу (API.md §9 `POST /status/report`), как ПК `account.rs` `report_yandex`.
/// С серверов Velt Яндекс отвечает 451, музыку играет само устройство со своего IP — статус судит по устройствам.
/// Раз в ~6 минут после удачного обмена; молча: офлайн, нет сети — просто нет отчёта. **Правила менять в обоих местах.**
enum YandexReport {
    /// Не чаще: на сервере отчёт живёт 20 минут, ПК шлёт раз в ~6.
    static let everyS: TimeInterval = 360
    static let timeoutS: TimeInterval = 5
    @MainActor private static var lastAt: Date?

    struct Body: Encodable, Equatable {
        let service = "yandex"
        let ok: Bool
        let ms: Int
        let note: String
    }

    /// Вердикт по ответу (как `yandex_verdict` на ПК): 2xx — дошли; иначе код, таймаут или «нет соединения».
    static func verdict(status: Int?, timeout: Bool) -> (ok: Bool, note: String) {
        switch status {
        case let code? where (200 ..< 300).contains(code): return (true, "")
        case let code?: return (false, "HTTP \(code)")
        case nil where timeout: return (false, "не ответил за 5 с")
        case nil: return (false, "нет соединения")
        }
    }

    /// Пора ли слать: первый раз — сразу, дальше — раз в `everyS`.
    static func due(last: Date?, now: Date) -> Bool {
        guard let last else { return true }
        return now.timeIntervalSince(last) >= everyS
    }

    @MainActor
    static func runIfDue(client: APIClient, now: Date = Date()) async {
        guard !OfflineFlag.isOn, due(last: lastAt, now: now) else { return }
        lastAt = now
        var req = URLRequest(url: URL(string: "https://api.music.yandex.net/search?text=sonar&type=track&page=0")!)
        req.timeoutInterval = timeoutS
        req.cachePolicy = .reloadIgnoringLocalCacheData   // ответ из кэша дал бы ложный «дошли»
        let session = URLSession(configuration: Net.configuration())
        defer { session.finishTasksAndInvalidate() }
        let started = Date()
        var status: Int?
        var timedOut = false
        do {
            let (_, resp) = try await session.data(for: req)
            status = (resp as? HTTPURLResponse)?.statusCode
        } catch let error as URLError {
            timedOut = error.code == .timedOut
        } catch {}
        let v = verdict(status: status, timeout: timedOut)
        let ms = Int(Date().timeIntervalSince(started) * 1000)
        try? await client.call("POST", "status/report", body: Body(ok: v.ok, ms: ms, note: v.note))
    }
}
