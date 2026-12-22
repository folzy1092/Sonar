import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

/// «Отправить лог» через сервер Sonar (`POST /reports`, API.md §5г) — как ПК `crashlog.rs` `send_server`: отчёт владельцу
/// пересылает бот на сервере. Этот путь первый: сервер Sonar открыт там же, где работает само приложение, а
/// `api.telegram.org` у многих закрыт. Вход не нужен; сессия, если есть, даёт логин в подписи.
/// Сервер отвечает кодом журнала `SN-XXXXX` — его показывает «О приложении → Отправить журнал».
/// Менять в обоих местах: ПК — `crashlog.rs` (`server_body`, `send_now`).
struct ReportServer: Sendable {
    var client: APIClient

    /// Сервер принимает 2 МиБ журнала; шлём конец — он ближе к сбою.
    static let logMax = PlaybackTrace.exportBytes
    /// Дольше не ждём — уходим на бота отчётов (сервер сам сдаётся через 10 с, чтобы отчёт не пришёл дважды).
    static let timeout: TimeInterval = 15

    struct Body: Encodable, Equatable {
        let caption: String
        let name: String
        let log: String
        var platform: String? = nil
        var version: String? = nil
        var deviceId: String? = nil

        enum CodingKeys: String, CodingKey {
            case caption, name, log, platform, version
            case deviceId = "device_id"
        }
    }

    /// Ответ сервера: код журнала (остальное — `expires_at` — приложению не нужно).
    struct Reply: Decodable, Sendable, Equatable {
        let code: String?
    }

    /// Код из тела ответа; нет, пустой или не JSON — `nil` (отчёт при этом всё равно принят).
    static func code(in data: Data) -> String? {
        guard let code = (try? JSONDecoder().decode(Reply.self, from: data))?.code?
            .trimmingCharacters(in: .whitespacesAndNewlines), !code.isEmpty else { return nil }
        return code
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

    func request(caption: String, fileName: String, text: String,
                 version: String = DeviceInfo.appVersion, deviceId: String? = nil) throws -> URLRequest {
        // A control character can cost six bytes when escaped as JSON. Text diagnostics need
        // only tabs and line breaks. This bounds the JSON log field at 2× its UTF-8 length.
        let safe = Self.tail(text, max: Self.logMax).replacingOccurrences(
            of: #"[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]"#, with: "?", options: .regularExpression)
        let body = Body(caption: caption, name: fileName, log: safe,
                        platform: "ios", version: version, deviceId: deviceId)
        var request = try client.request("POST", "reports", body: body)
        request.timeoutInterval = Self.timeout
        return request
    }

    /// Отправить. Любой сбой (сеть, 429, 502, бот на сервере не работает) — ошибка: отчёт уйдёт запасным путём.
    /// Возвращает код журнала, если сервер его прислал.
    @discardableResult
    func send(caption: String, fileName: String, text: String, deviceId: String? = nil) async throws -> String? {
        let (data, status) = try await client.fetch(request(caption: caption, fileName: fileName, text: text, deviceId: deviceId))
        guard (200 ..< 300).contains(status) else { throw APIClient.error(status: status, data: data) }
        return Self.code(in: data)
    }

    /// «Отправить журнал» в «О приложении»: конец журнала этого запуска; в ответ код `SN-XXXXX`.
    /// Сервер принял, но кода не прислал — ошибка: без кода кнопка бесполезна.
    func sendJournal(text: String, deviceId: String?, build: String, stamp: Int) async throws -> String {
        let caption = "📤 Журнал из «О приложении» · iPhone · Sonar \(DeviceInfo.appVersion) (\(build))"
            + (deviceId.map { "\nустройство \($0)" } ?? "")
        guard let code = try await send(caption: caption, fileName: "sonar-\(build)-\(stamp).log", text: text, deviceId: deviceId) else {
            throw APIError(status: 200, code: "no_code", message: "Сервер не прислал код")
        }
        return code
    }
}
