import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Пара проверок только для диагностики: не открывает ворота входа, не меняет сессию и не решает,
/// можно ли слушать музыку. Google не получает адрес Sonar, токен, ref трека или ID устройства.
actor SonarConnectionProbe {
    static let shared = SonarConnectionProbe()
    static let control = URL(string: "https://www.google.com/generate_204")!

    enum Reply: Sendable { case http(Int, Data), route, offline, other, cancelled }
    enum Report: Equatable, Sendable {
        case sonarOK, controlOnlyRestrictedRU, controlOnly, bothUnreachable, serverError, noInternet, unverified
        var message: String {
            switch self {
            case .sonarOK: "Сервер Sonar доступен с этого устройства."
            case .controlOnlyRestrictedRU: "Интернет работает, но связаться с Sonar не удалось. Попробуй другую сеть или VPN. Если VPN уже включен, проверь, не идут ли домены .ru напрямую."
            case .controlOnly: "Интернет работает, но связаться с Sonar не удалось. Попробуй другую сеть или VPN."
            case .bothUnreachable: "Не удалось подтвердить доступ к Sonar и контрольному сайту. Проверь подключение к интернету."
            case .serverError: "Сервер Sonar ответил с ошибкой. Попробуй позже."
            case .noInternet: "Нет доступа к интернету. Проверь Wi-Fi или мобильные данные."
            case .unverified: "Не удалось подтвердить доступность Sonar. Повтори проверку позже."
            }
        }
    }

    typealias Fetch = @Sendable (URL, Bool) async -> Reply
    private let fetch: Fetch
    private let offline: @Sendable () -> Bool
    private let clock: @Sendable () -> TimeInterval
    private var running: (base: URL, id: UUID, task: Task<Report?, Never>)?
    private var cache: (base: URL, at: TimeInterval, result: Report)?

    init(fetch: @escaping Fetch = { await ProbeHTTP.get($0, health: $1) },
         offline: @escaping @Sendable () -> Bool = { OfflineFlag.isOn },
         clock: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.fetch = fetch; self.offline = offline; self.clock = clock
    }

    func run(base: URL) async -> Report? {
        guard !offline(), !Task.isCancelled, base.scheme?.lowercased() == "https",
              let host = base.host, base.user == nil, base.password == nil, base.query == nil, base.fragment == nil else { return nil }
        if let running, running.base == base { return await running.task.value }
        if let cache, cache.base == base, clock() - cache.at < 30 { return cache.result }
        running?.task.cancel()
        let id = UUID()
        let task = Task<Report?, Never> { [fetch, offline] in
            guard !offline(), !Task.isCancelled else { return nil }
            let control = await fetch(Self.control, false)
            if case .cancelled = control { return nil }
            guard !offline(), !Task.isCancelled else { return nil }
            let sonar = await fetch(base.appendingPathComponent("health"), true)
            guard !offline(), !Task.isCancelled else { return nil }
            switch sonar {
            case .cancelled: return nil
            case let .http(200, data):
                struct Health: Decodable { let ok: Bool }
                return (try? JSONDecoder().decode(Health.self, from: data).ok) == true ? .sonarOK : .unverified
            case .http(500...599, _): return .serverError
            case .offline: return .noInternet
            case .http, .other: return .unverified
            case .route:
                guard case let .http(204, data) = control, data.isEmpty else { return .bothUnreachable }
                return host.lowercased().hasSuffix(".ru") ? .controlOnlyRestrictedRU : .controlOnly
            }
        }
        running = (base, id, task)
        let result = await task.value
        guard running?.id == id else { return nil }
        running = nil
        guard !offline(), let result else { return nil }
        cache = (base, clock(), result)
        return result
    }
}

/// One GET, no redirects/auth/cookies/cache. The serial URLSession delegate reads at most 1 KiB;
/// even a portal returning a movie instead of JSON cannot fill a diagnostic buffer.
private final class ProbeHTTP: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let health: Bool
    private let url: URL
    private let done: CheckedContinuation<SonarConnectionProbe.Reply, Never>
    private var status: Int?
    private var body = Data()
    private var invalidBody = false

    private init(url: URL, health: Bool, done: CheckedContinuation<SonarConnectionProbe.Reply, Never>) {
        self.url = url; self.health = health; self.done = done
    }

    static func get(_ url: URL, health: Bool) async -> SonarConnectionProbe.Reply {
        guard !OfflineFlag.isOn, !Task.isCancelled else { return .cancelled }
        return await withCheckedContinuation { done in
            let delegate = ProbeHTTP(url: url, health: health, done: done)
            var request = URLRequest(url: url)
            request.httpShouldHandleCookies = false
            let config = Net.configuration(.ephemeral)
            config.httpCookieStorage = nil; config.httpShouldSetCookies = false
            config.urlCredentialStorage = nil; config.urlCache = nil
            config.requestCachePolicy = .reloadIgnoringLocalCacheData
            config.timeoutIntervalForRequest = 7; config.timeoutIntervalForResource = 8
            let session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
            let id = UUID()
            let task = session.dataTask(with: request)
            delegate.onFinish = { APIClient.LiveSessions.remove(id); session.finishTasksAndInvalidate() }
            APIClient.LiveSessions.add(session, id: id)
            task.resume()
            if OfflineFlag.isOn { task.cancel() }
        }
    }

    private var onFinish: (() -> Void)?

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    #if !canImport(FoundationNetworking)
    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping @Sendable (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        // Keep the system's normal TLS trust evaluation; never answer a request for user credentials.
        completionHandler(challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust
                          ? .performDefaultHandling : .cancelAuthenticationChallenge, nil)
    }
    #endif

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse, http.url == url else {
            invalidBody = true; completionHandler(.cancel); return
        }
        status = http.statusCode
        if health && http.statusCode == 200 {
            invalidBody = response.expectedContentLength > 1024
            completionHandler(invalidBody ? .cancel : .allow)
        } else {
            // HTTP 204 never has a payload. Inspect only the headers on neutral/negative responses.
            invalidBody = !health && http.statusCode == 204 && response.expectedContentLength > 0
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        // Некоторые URLSession успевают выдать ещё один буфер после response(.cancel).
        // Большая HTML-страница 503 всё равно означает HTTP 503; не читаем её как JSON.
        guard health, status == 200, !invalidBody else { return }
        guard body.count + data.count <= 1024 else { invalidBody = true; dataTask.cancel(); return }
        body.append(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        defer { onFinish?(); onFinish = nil }
        let result: SonarConnectionProbe.Reply
        if OfflineFlag.isOn { result = .cancelled }
        else if invalidBody { result = .other }
        else if let status, !(health && status == 200 && error != nil) { result = .http(status, body) }
        else {
            switch (error as? URLError)?.code {
            case .cancelled: result = .cancelled
            case .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff: result = .offline
            case .timedOut, .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost, .networkConnectionLost: result = .route
            default: result = .other // TLS, malformed data, etc. are not evidence of a VPN issue.
            }
        }
        done.resume(returning: result)
    }
}
