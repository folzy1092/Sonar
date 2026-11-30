import Foundation

// Вебхуки (docs/PACK_2.md §8, API.md §7 «Вебхуки») — порт `windows/src/lib/webhooks.ts`, правила менять в обоих
// местах. Общий пример — `windows/src/lib/webhooks.fixture.json`. Адрес проверяет сервер (https, без внутренних
// адресов) — здесь только разбор ответов и подписи для экрана.

struct Webhook: Equatable, Sendable, Identifiable {
    static let events = ["track.started", "track.liked"]

    let id: String
    let url: String
    let events: [String]
    let enabled: Bool
    let fails: Int
    let lastStatus: Int?
    let lastError: String?
    let lastAt: Int64?
    let discord: Bool
}

enum WebhookResult: Equatable, Sendable {
    case never
    case ok(Int)
    case redirect(Int)
    case http(Int)
    case timeout
    case blocked
    case network(String)

    /// Вид для общего примера с ПК (`kind`).
    var kind: String {
        switch self {
        case .never: "never"
        case .ok: "ok"
        case .redirect: "redirect"
        case .http: "http"
        case .timeout: "timeout"
        case .blocked: "blocked"
        case .network: "network"
        }
    }
}

enum Webhooks {
    static let defaultMax = 3

    /// Один вебхук из ответа сервера; битый — nil.
    static func parse(_ raw: JSONValue) -> Webhook? {
        guard let id = raw["id"].string, isHookId(id),
              let url = raw["url"].string, url.hasPrefix("https://") else { return nil }
        return Webhook(
            id: id,
            url: url,
            events: raw["events"].items.compactMap(\.string).filter(Webhook.events.contains),
            enabled: raw["enabled"].bool != false,
            fails: raw["fails"].int ?? 0,
            lastStatus: raw["last_status"].int,
            lastError: raw["last_error"].string.map { String($0.prefix(200)) },
            lastAt: raw["last_at"].int.map(Int64.init),
            discord: raw["discord"].bool == true
        )
    }

    /// `GET /webhooks` → список (не больше `max`, как сервер) и предел.
    static func list(_ raw: JSONValue) -> (items: [Webhook], max: Int) {
        let max = raw["max"].int ?? defaultMax
        return (Array(raw["items"].items.compactMap(parse).prefix(max)), max)
    }

    /// Последняя доставка (тексты сервера по-русски — разбираем по коду, как ПК).
    static func lastResult(status: Int?, error: String?, at: Int64?) -> WebhookResult {
        guard at != nil else { return .never }
        let s = status ?? 0
        if (200 ..< 300).contains(s) { return .ok(s) }
        if (300 ..< 400).contains(s) { return .redirect(s) }
        if s > 0 { return .http(s) }
        let e = error ?? ""
        if e.hasPrefix("Не ответил") { return .timeout }
        if e.contains("внутренн") { return .blocked }
        return .network(e)
    }

    static func lastResult(_ w: Webhook) -> WebhookResult {
        lastResult(status: w.lastStatus, error: w.lastError, at: w.lastAt)
    }

    /// Адрес для строки списка: хост и первый кусок пути (в адресе Discord и Home Assistant — секрет получателя).
    static func shortURL(_ url: String) -> String {
        guard let c = URLComponents(string: url), let host = c.host, !host.isEmpty else { return String(url.prefix(40)) }
        let head = host.lowercased() + (c.port.map { ":\($0)" } ?? "")
        guard let first = c.path.split(separator: "/").first else { return head }
        return "\(head)/\(first)/…"
    }

    private static func isHookId(_ s: String) -> Bool {
        s.count == 16 && s.allSatisfy { ("0" ... "9").contains($0) || ("a" ... "f").contains($0) }
    }
}
