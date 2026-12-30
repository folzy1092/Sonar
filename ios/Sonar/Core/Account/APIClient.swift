import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

/// Ошибка сервера Sonar — всегда `{"error": {"code", "message"}}` (API.md, начало).
struct APIError: LocalizedError, Equatable, Sendable {
    var status: Int
    var code: String
    var message: String
    /// Только у `account_banned`: до какого момента (мс Unix), `nil` — навсегда.
    var until: Int64?
    var reason: String?
    /// Только у `network`: что именно не вышло («таймаут», «DNS», «ошибка TLS» …) — чтобы «Нет связи» не прятало причину.
    var detail: String?
    /// Ошибка маршрута, но не сертификат, отмена, HTTP или локально запрещённый интернет.
    var routeFailure = false
    static let routeMessage = "Не удалось связаться с сервером Sonar. Проверь подключение к интернету."

    var errorDescription: String? { message }

    /// Сервер выключен: флаг `server.enabled` снят или нет адреса.
    static let serverOff = APIError(status: 0, code: "server_off", message: "Сервер Sonar недоступен")
    /// Своя сессия моложе 24 ч — другие завершать рано (`DELETE /me/devices/{id}`).
    static let sessionTooNewCode = "session_too_new"

    var isUnauthorized: Bool { status == 401 }
    /// `403 account_banned` — аккаунт заблокирован (API.md §1 «Блокировка»).
    var isBanned: Bool { status == 403 && code == Self.bannedCode }
    /// Сессии больше нет: её отозвали (401) или аккаунт заблокирован (403) — приложение выходит само.
    var endsSession: Bool { isUnauthorized || isBanned }

    static let bannedCode = "account_banned"
}

/// HTTP к серверу Sonar: JSON в обе стороны, `Authorization: Bearer <session>`. Сеть — замыкание
/// `fetch`, чтобы тесты подставляли свой сервер.
struct APIClient: Sendable {
    typealias Fetch = @Sendable (URLRequest) async throws -> (Data, Int)

    let base: URL
    var token: String?
    var fetch: Fetch
    var requestTimeout: TimeInterval = 15

    init(base: URL, token: String? = nil, fetch: Fetch? = nil) {
        self.base = base
        self.token = token
        self.fetch = fetch ?? { request in
            // Своя сессия на запрос — своё соединение: из России соединение с зарубежным хостингом замерзает после ~16 КБ
            // (2026-12), а замёрзшее keep-alive соединение общей сессии тянуло за собой все следующие запросы к серверу.
            // Заголовок `Connection: close` URLSession не слушает, поэтому так. Как ПК `Core::sonar()`.
            let session = URLSession(configuration: Net.configuration(.ephemeral))
            // в реестр — чтобы офлайн-режим мог оборвать живой запрос (`cancelAll`)
            let id = LiveSessions.add(session)
            defer {
                LiveSessions.remove(id)
                session.finishTasksAndInvalidate()
            }
            let (data, response) = try await session.data(for: request)
            return (data, (response as? HTTPURLResponse)?.statusCode ?? 0)
        }
    }

    /// Живые сессии запросов к серверу (по одной на запрос): `URLSession.shared` их не знает.
    /// Потокобезопасно: запросы идут с любых потоков, `cancelAll` зовёт главный.
    enum LiveSessions {
        private final class Box: @unchecked Sendable {
            let lock = NSLock()
            var sessions: [UUID: URLSession] = [:]
        }

        private static let box = Box()

        static var count: Int {
            box.lock.lock()
            defer { box.lock.unlock() }
            return box.sessions.count
        }

        static func contains(_ id: UUID) -> Bool {
            box.lock.lock()
            defer { box.lock.unlock() }
            return box.sessions[id] != nil
        }

        @discardableResult
        static func add(_ session: URLSession, id: UUID = UUID()) -> UUID {
            box.lock.lock()
            box.sessions[id] = session
            box.lock.unlock()
            return id
        }

        static func remove(_ id: UUID) {
            box.lock.lock()
            box.sessions[id] = nil
            box.lock.unlock()
        }

        static func cancelAll() {
            box.lock.lock()
            let live = Array(box.sessions.values)
            box.sessions.removeAll()
            box.lock.unlock()
            live.forEach { $0.invalidateAndCancel() }
        }
    }

    /// Оборвать все идущие запросы к серверу (офлайн-режим включили).
    static func cancelAll() {
        LiveSessions.cancelAll()
    }

    /// Тот же безымянный GET /health; не теряем различие между маршрутом и ответом HTTP.
    func checkHealth() async throws {
        try await with(token: nil).call("GET", "health")
    }

    func with(token: String?) -> APIClient {
        var copy = self
        copy.token = token
        return copy
    }

    static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.outputFormatting = [.sortedKeys]
        return e
    }()

    func request(_ method: String, _ path: String, query: [(String, String)] = [], headers: [(String, String)] = [],
                 body: (some Encodable)? = Optional<Empty>.none) throws -> URLRequest {
        var components = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)
        if !query.isEmpty { components?.queryItems = query.map { URLQueryItem(name: $0.0, value: $0.1) } }
        guard let url = components?.url else { throw APIError(status: 0, code: "bad_url", message: "Неверный адрес сервера") }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.timeoutInterval = requestTimeout
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try Self.encoder.encode(body)
        }
        return request
    }

    /// Запрос с ответом-JSON.
    func send<T: Decodable>(_ method: String, _ path: String, query: [(String, String)] = [], body: (some Encodable)? = Optional<Empty>.none,
                            as type: T.Type = T.self) async throws -> T {
        let data = try await raw(method, path, query: query, body: body)
        do {
            return try JSONDecoder().decode(T.self, from: data)
        } catch {
            throw APIError(status: 200, code: "bad_response", message: "Сервер ответил непонятно")
        }
    }

    /// Запрос с ответом как есть — разбирает вызывающий («Сообщество», групповые чаты: ядро с тестами читает JSON само).
    func data(_ method: String, _ path: String, query: [(String, String)] = [], headers: [(String, String)] = [],
              body: (some Encodable)? = Optional<Empty>.none) async throws -> Data {
        try await raw(method, path, query: query, headers: headers, body: body)
    }

    /// Запрос без тела ответа (`204`).
    func call(_ method: String, _ path: String, body: (some Encodable)? = Optional<Empty>.none) async throws {
        _ = try await raw(method, path, body: body)
    }

    private func raw(_ method: String, _ path: String, query: [(String, String)] = [], headers: [(String, String)] = [],
                     body: (some Encodable)?) async throws -> Data {
        let req = try request(method, path, query: query, headers: headers, body: body)
        let (data, status): (Data, Int)
        do {
            (data, status) = try await fetch(req)
        } catch {
            if error is CancellationError || (error as? URLError)?.code == .cancelled { throw CancellationError() }
            let message: String
            var routeFailure = false
            switch (error as? URLError)?.code {
            case .notConnectedToInternet where OfflineFlag.isOn:
                message = "Нет доступа к сети: включён офлайн-режим"
            case .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff:
                message = "Нет доступа к интернету. Проверь Wi-Fi или мобильные данные."
            case .timedOut, .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost, .networkConnectionLost:
                routeFailure = true
                message = APIError.routeMessage
            default:
                // Не советуем менять маршрут при ошибке TLS, сертификата или непонятной ошибке.
                message = "Нет связи с сервером Sonar"
            }
            throw APIError(status: 0, code: "network", message: message, detail: Self.reason(of: error), routeFailure: routeFailure)
        }
        guard (200 ..< 300).contains(status) else { throw Self.error(status: status, data: data) }
        return data
    }

    /// Короткая причина сетевого сбоя для экрана входа: слово и код `URLError` (-1001 …).
    static func reason(of error: Error) -> String {
        guard let url = error as? URLError else { return String(describing: type(of: error)) }
        let word: String = switch url.code {
        case .timedOut: "таймаут"
        case .cannotFindHost, .dnsLookupFailed: "DNS"
        case .cannotConnectToHost: "нет соединения с узлом"
        case .networkConnectionLost: "связь оборвалась"
        case .notConnectedToInternet: "нет интернета"
        case .secureConnectionFailed, .serverCertificateUntrusted: "ошибка TLS"
        default: "сбой сети"
        }
        return "\(word), \(url.code.rawValue)"
    }

    static func error(status: Int, data: Data) -> APIError {
        struct Envelope: Decodable {
            struct Body: Decodable { var code: String; var message: String; var until: Int64?; var reason: String? }
            var error: Body
        }
        if let envelope = try? JSONDecoder().decode(Envelope.self, from: data) {
            return APIError(status: status, code: envelope.error.code, message: envelope.error.message,
                            until: envelope.error.until, reason: envelope.error.reason)
        }
        let message: String = switch status {
        case 401: "Сессия закончилась — войди заново"
        case 429: "Слишком много попыток, попробуй позже"
        case 500 ... 599: "Сервер Sonar ответил с ошибкой. Попробуй позже."
        default: "Ошибка сервера (\(status))"
        }
        return APIError(status: status, code: "http_\(status)", message: message)
    }

    /// Пустое тело.
    struct Empty: Codable, Sendable {}
}
