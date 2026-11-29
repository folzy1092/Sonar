import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

/// «Отправить лог» через сервер Sonar (`POST /reports`, API.md §5г) — как ПК `crashlog.rs` `send_server`: отчёт владельцу
/// пересылает бот на сервере. Этот путь первый: сервер Sonar открыт там же, где работает само приложение, а
/// `api.telegram.org` у многих закрыт. Вход не нужен; сессия, если есть, даёт логин в подписи.
struct ReportServer: Sendable {
    var client: APIClient

    /// Сервер принимает 512 КБ журнала; шлём конец — он ближе к сбою.
    static let logMax = 480 * 1024
    /// Дольше не ждём — уходим на бота отчётов (сервер сам сдаётся через 10 с, чтобы отчёт не пришёл дважды).
    static let timeout: TimeInterval = 15

    struct Body: Encodable, Equatable {
        let caption: String
        let name: String
        let log: String
    }

    /// Конец текста не длиннее `max` байт UTF-8: с начала строки, букву посреди байтов не рвём.
    static func tail(_ text: String, max: Int) -> String {
        let bytes = Array(text.utf8)
        guard bytes.count > max else { return text }
        var cut = bytes[(bytes.count - max)...]
        if let newline = cut.firstIndex(of: 0x0A), newline + 1 < cut.endIndex {
            cut = cut[(newline + 1)...]
        } else {
            while let first = cut.first, first & 0xC0 == 0x80 { cut = cut.dropFirst() }
        }
        return String(decoding: cut, as: UTF8.self)
    }

    func request(caption: String, fileName: String, text: String) throws -> URLRequest {
        var request = try client.request("POST", "reports",
                                         body: Body(caption: caption, name: fileName, log: Self.tail(text, max: Self.logMax)))
        request.timeoutInterval = Self.timeout
        return request
    }

    /// Отправить. Любой сбой (сеть, 429, 502, бот на сервере не работает) — ошибка: отчёт уйдёт запасным путём.
    func send(caption: String, fileName: String, text: String) async throws {
        let (data, status) = try await client.fetch(request(caption: caption, fileName: fileName, text: text))
        guard (200 ..< 300).contains(status) else { throw APIClient.error(status: status, data: data) }
    }
}
