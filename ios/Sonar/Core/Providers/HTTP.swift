import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

// Зеркало Android: `android/app/src/main/java/com/folzy/sonar/core/net/Http.kt` — менять во всех местах.

/// Запросы к сервисам прямо с телефона (сервер Sonar аудио не трогает, SPEC §9): GET с параметрами и заголовками,
/// не-2xx → понятная ошибка сервиса.
enum HTTP {
    static let browserAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
    /// Десктопный браузер: сайты вроде soundcloud.com с айфонным агентом уводят на мобильную версию без нужных скриптов.
    static let desktopAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    static func url(_ base: String, query: [(String, String)]) throws -> URL {
        guard var components = URLComponents(string: base) else { throw ServiceError(message: "Неверный адрес: \(base)") }
        if !query.isEmpty {
            var items = components.queryItems ?? []
            items.append(contentsOf: query.map { URLQueryItem(name: $0.0, value: $0.1) })
            components.queryItems = items
            // «+» в значениях URLComponents не кодирует, а сервер прочитает его как пробел
            components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        guard let url = components.url else { throw ServiceError(message: "Неверный адрес: \(base)") }
        return url
    }

    /// Свежая загрузка (COMMUNITY Э9: «потянуть вниз» на странице исполнителя, альбома, плейлиста): запросы этой
    /// задачи идут мимо `URLCache` — `HTTP.$fresh.withValue(true) { … }`. Обычный путь кэш не теряет. Действует только
    /// на запросы через `HTTP.data` (SoundCloud, Яндекс, YouTube Music); Spotify ходит своей сессией мимо — флаг на него
    /// не действует (его GraphQL — POST, `URLCache` их и так не кэширует).
    @TaskLocal static var fresh = false

    /// A callback exists only inside the task resolving an actual playback attempt. Never pass the
    /// request, URL, payload, headers or response to the callback, even on failure.
    struct PlaybackObservation: Sendable {
        let stage: StaticString
        var endpoint: StaticString = "other"
        var service: StaticString = "other"
        var status: Int? = nil
        var elapsedMs: Int = 0
        var urlCode: Int? = nil
    }
    @TaskLocal static var playbackObserver: (@Sendable (PlaybackObservation) -> Void)?

    private static func endpoint(_ url: URL?) -> StaticString {
        switch url?.pathComponents.dropFirst().first {
        case "me": "account"
        case "tracks": "tracks"
        case "media", "stream", "streams": "stream"
        case "search": "search"
        case "resolve": "resolve"
        default: "other"
        }
    }

    static func data(_ request: URLRequest, service: String, session: URLSession = .shared) async throws -> Data {
        var request = request
        if fresh { request.cachePolicy = .reloadIgnoringLocalCacheData }
        let observer = playbackObserver
        let route: StaticString = observer == nil ? "other" : endpoint(request.url)
        let name: StaticString
        switch service {
        case "SoundCloud": name = "sc"
        case "Яндекс Музыка", "Яндекс", "Yandex Music": name = "ym"
        case "YouTube Music", "YouTube": name = "yt"
        default: name = "other"
        }
        let started = observer == nil ? 0 : ProcessInfo.processInfo.systemUptime
        func elapsed() -> Int { Int(max(0, ProcessInfo.processInfo.systemUptime - started) * 1000) }
        observer?(.init(stage: "http.begin", endpoint: route, service: name))
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch {
            let failure = error as NSError
            observer?(.init(stage: "http.transport", endpoint: route, service: name, elapsedMs: elapsed(),
                            urlCode: failure.domain == NSURLErrorDomain ? failure.code : nil))
            throw error
        }
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        observer?(.init(stage: "http.response", endpoint: route, service: name, status: status, elapsedMs: elapsed()))
        guard (200 ..< 300).contains(status) else { throw ServiceError.http(service, status) }
        return data
    }

    /// Тело `application/x-www-form-urlencoded`.
    static func form(_ fields: [(String, String)]) -> Data {
        // только ASCII unreserved: alphanumerics пропустил бы кириллицу как есть
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        let body = fields.map { "\($0.0)=\($0.1.addingPercentEncoding(withAllowedCharacters: allowed) ?? "")" }.joined(separator: "&")
        return Data(body.utf8)
    }
}
