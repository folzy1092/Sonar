import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

// Канал «Только мне» (`dev`) — сборки main прямо из GitHub Releases, сервер Sonar не участвует ни в проверке, ни в
// скачивании (docs/UPDATE_CHANNELS.md «Только мне — напрямую с GitHub»). Запросы анонимные: ни токена, ни cookies.
// Правило общее — менять во всех местах сразу: Windows, iPhone (этот файл), Android.
//
// Изоляция: всё здесь nonisolated. `GitHubBuilds` — enum с чистыми функциями; `GitHubBuild`, `GitHubReply`,
// `GitHubBuilds.Candidate`, `GitHubBuilds.Failure`, `GitHubBuildSource` — Sendable-значения; `GitHubRedirectPolicy` —
// неизменяемый делегат URLSession (@unchecked Sendable, как `SignedUpdateRedirectPolicy`).

/// Ошибка с ключом для `t()` и параметрами: экран переводит её целиком, а не готовую русскую строку.
protocol UpdateMessage {
    var messageKey: String { get }
    var messageParams: [String: String] { get }
}

/// Сборка с GitHub, прошедшая выбор: тег, ветка, `digest`, а при вшитых ключах CI — и `sonar-artifact.jws`.
struct GitHubBuild: Equatable, Sendable {
    let tag: String
    let build: Int
    /// `target_commitish` релиза — коммит, из которого собрана сборка (уже проверен: он в main).
    let commit: String
    let size: Int
    /// SHA-256 файла, строчные hex — из `digest` ассета.
    let sha256: String
    let downloadURL: URL
    let pageURL: URL
    let version: String?
    let title: String?
    let notes: String
    /// Подпись CI проверена (ключи вшиты в сборку). Без ключей — false: подлинность держится на HTTPS и `digest`.
    let ciVerified: Bool

    /// Скачанный файл до распаковки: размер и SHA-256 из ответа GitHub. Вызывать вне главного потока.
    func verifyIPA(at url: URL) throws {
        try ArtifactDigest.verify(at: url, size: size, sha256: sha256)
    }
}

/// Ответ GitHub без `HTTPURLResponse`: код, заголовки (имена строчными) и тело.
struct GitHubReply: Equatable, Sendable {
    var status: Int
    var headers: [String: String] = [:]
    var data: Data = Data()
}

enum GitHubBuilds {
    static let api = "https://api.github.com/repos/folzy1092/Sonar"
    static let ipaName = "Sonar.ipa"
    static let signatureName = "sonar-artifact.jws"
    static let userAgent = "Sonar-Updater"
    /// Один запрос — не дольше 15 с, вся проверка — не дольше 45 с.
    static let requestTimeout: TimeInterval = 15
    static let checkBudget: TimeInterval = 45
    /// Сколько кандидатов проверять на ветку (compare), прежде чем сдаться.
    static let maxBranchChecks = 3
    static let maxIPASize = 200 * 1024 * 1024
    static let maxSignatureSize = 16 * 1024
    /// Куда можно идти за файлом: сам GitHub и его хранилища ассетов. Только HTTPS.
    static let downloadHosts: Set<String> = ["github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"]
    /// Для API ещё и сам api.github.com (переименованный репозиторий отвечает редиректом на него же).
    static let apiHosts: Set<String> = downloadHosts.union(["api.github.com"])

    static var releasesURL: URL { URL(string: "\(api)/releases?per_page=30")! }

    /// `compare/main...<коммит>`: `identical` / `behind` — коммит уже в main.
    static func compareURL(commit: String) -> URL? {
        guard isPlainRef(commit), let encoded = commit.addingPercentEncoding(withAllowedCharacters: InstallLinks.unreserved) else {
            return nil
        }
        return URL(string: "\(api)/compare/main...\(encoded)?per_page=1")
    }

    /// `https://github.com/folzy1092/Sonar/releases/download/<tag>/<file>` — тег уже проверен (`ios-build-N`).
    static func downloadURL(tag: String, file: String) -> URL {
        URL(string: "\(UpdateFeed.repo)/releases/download/\(tag)/\(file)")!
    }

    static func pageURL(tag: String) -> URL {
        URL(string: "\(UpdateFeed.repo)/releases/tag/\(tag)")!
    }

    /// Номер сборки из тега `ios-build-<N>`; другой тег (`ios-latest`, Windows, Android) — nil.
    nonisolated static func build(fromTag tag: String) -> Int? {
        guard tag.range(of: #"\Aios-build-[0-9]{1,9}\z"#, options: .regularExpression) != nil,
              let build = Int(tag.dropFirst(UpdateFeed.tagPrefix.count)), build > 0 else { return nil }
        return build
    }

    /// `sha256:<64 hex>` → hex строчными; другой алгоритм или мусор — nil (такой файл не ставим).
    nonisolated static func sha256(fromDigest digest: String?) -> String? {
        guard let digest, digest.lowercased().hasPrefix("sha256:") else { return nil }
        let hex = digest.dropFirst("sha256:".count).lowercased()
        guard hex.range(of: #"\A[0-9a-f]{64}\z"#, options: .regularExpression) != nil else { return nil }
        return hex
    }

    /// Коммит или ветка для пути compare: без слэшей в начале, пробелов и `..`.
    nonisolated static func isPlainRef(_ ref: String) -> Bool {
        ref.range(of: #"\A[A-Za-z0-9][A-Za-z0-9._/-]{0,99}\z"#, options: .regularExpression) != nil && !ref.contains("..")
    }

    /// Редирект при скачивании: только HTTPS, только хосты из списка, без логина и чужого порта.
    nonisolated static func allowsRedirect(to url: URL?, hosts: Set<String> = downloadHosts) -> Bool {
        guard let url, url.scheme?.lowercased() == "https", let host = url.host?.lowercased(), hosts.contains(host),
              url.user == nil, url.password == nil, url.port == nil || url.port == 443 else { return false }
        return true
    }

    // MARK: - Разбор ответов

    /// Релиз iPhone, годный в кандидаты: не черновик, тег `ios-build-N`, `Sonar.ipa` загружен и с `digest`.
    struct Candidate: Equatable, Sendable {
        let tag: String
        let build: Int
        let commit: String
        let size: Int
        let sha256: String
        /// В релизе есть загруженный `sonar-artifact.jws`.
        let hasSignature: Bool
        let name: String?
        let notes: String
    }

    private struct ReleaseDTO: Decodable {
        let tagName: String?
        let draft: Bool?
        let targetCommitish: String?
        let name: String?
        let body: String?
        let assets: [AssetDTO]?
    }

    private struct AssetDTO: Decodable {
        let name: String?
        let size: Int?
        let state: String?
        let digest: String?
    }

    /// Все годные сборки iPhone из ответа `GET /releases`, новые сверху. Ответ не список — GitHub ответил не то.
    nonisolated static func candidates(fromReleases data: Data) throws -> [Candidate] {
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        guard let releases = try? decoder.decode([ReleaseDTO].self, from: data) else { throw Failure.unavailable }
        var result: [Candidate] = []
        for release in releases {
            guard release.draft != true, let tag = release.tagName, let build = build(fromTag: tag),
                  let commit = release.targetCommitish, isPlainRef(commit) else { continue }
            let assets = release.assets ?? []
            guard let ipa = assets.first(where: { $0.name == ipaName && $0.state == "uploaded" }),
                  let size = ipa.size, size > 0, size <= maxIPASize,
                  let sha256 = sha256(fromDigest: ipa.digest) else { continue }
            let hasSignature = assets.contains { $0.name == signatureName && $0.state == "uploaded" }
            let name = release.name?.trimmingCharacters(in: .whitespacesAndNewlines)
            result.append(Candidate(tag: tag, build: build, commit: commit, size: size, sha256: sha256,
                                    hasSignature: hasSignature, name: (name?.isEmpty ?? true) ? nil : name,
                                    notes: release.body ?? ""))
        }
        // один тег мог попасть дважды (не бывает, но) — берём первый
        var seen = Set<Int>()
        return result.sorted { $0.build > $1.build }.filter { seen.insert($0.build).inserted }
    }

    /// Ответ compare: подходит только коммит, который уже в main.
    nonisolated static func branchAllows(_ data: Data) -> Bool {
        struct Compare: Decodable { let status: String? }
        guard let status = (try? JSONDecoder().decode(Compare.self, from: data))?.status else { return false }
        return status == "identical" || status == "behind"
    }

    /// Г.О.Ф из названия релиза («Sonar 1.2.0 (1461)») — для показа рядом со сборкой.
    nonisolated static func version(fromName name: String?) -> String? {
        guard let name, let range = name.range(of: #"[0-9]+\.[0-9]+\.[0-9]+"#, options: .regularExpression) else { return nil }
        return String(name[range])
    }

    /// Код ответа → ошибка; nil — 2xx. 403/429 с `X-RateLimit-Remaining: 0` (или 429) — лимит, через сколько минут
    /// повторить — из `X-RateLimit-Reset` (Unix-секунды) или `Retry-After`.
    nonisolated static func failure(for reply: GitHubReply, now: Date) -> Failure? {
        if (200 ..< 300).contains(reply.status) { return nil }
        if reply.status == 403 || reply.status == 429 {
            let remaining = reply.headers["x-ratelimit-remaining"]?.trimmingCharacters(in: .whitespaces)
            if remaining == "0" || reply.status == 429 {
                return .rateLimited(minutes: retryMinutes(reply.headers, now: now))
            }
        }
        return .unavailable
    }

    nonisolated static func retryMinutes(_ headers: [String: String], now: Date) -> Int? {
        let seconds: Double
        if let reset = headers["x-ratelimit-reset"].flatMap({ Double($0.trimmingCharacters(in: .whitespaces)) }) {
            seconds = reset - now.timeIntervalSince1970
        } else if let after = headers["retry-after"].flatMap({ Double($0.trimmingCharacters(in: .whitespaces)) }) {
            seconds = after
        } else {
            return nil
        }
        return max(1, Int((seconds / 60).rounded(.up)))
    }

    /// Сбой запроса (не ответ) → ошибка для экрана.
    nonisolated static func failure(transport error: Error) -> Failure {
        if let failure = error as? Failure { return failure }
        if OfflineFlag.isOn { return .offline }
        switch (error as? URLError)?.code {
        case .timedOut?: return .timeout
        case .notConnectedToInternet?, .dataNotAllowed?, .internationalRoamingOff?: return .offline
        default: return .unavailable
        }
    }

    /// Что различает экран (UPDATE_CHANNELS.md «Ошибки, которые клиент различает»).
    enum Failure: LocalizedError, Equatable, Sendable, UpdateMessage {
        case offline
        /// GitHub не ответил, ответил 5xx или не то.
        case unavailable
        /// Лимит анонимных запросов; minutes — через сколько повторить (nil — неизвестно).
        case rateLimited(minutes: Int?)
        case noBuilds
        /// Размер, SHA-256 или подпись CI не сошлись — не ставим.
        case verification
        /// Вся проверка не уложилась в 45 с.
        case timeout

        var messageKey: String {
            switch self {
            case .offline: "Нет сети — проверь подключение"
            case .unavailable: "GitHub недоступен — попробуй позже"
            case .rateLimited(minutes: .none): "GitHub ограничил запросы — повтори позже"
            case .rateLimited: "GitHub ограничил запросы — повтори через {minutes} мин."
            case .noBuilds: "Подходящих сборок на GitHub нет"
            case .verification: "Сборка с GitHub не прошла проверку — не установлена"
            case .timeout: "GitHub не ответил вовремя — попробуй позже"
            }
        }

        var messageParams: [String: String] {
            if case let .rateLimited(minutes: minutes?) = self { return ["minutes": String(minutes)] }
            return [:]
        }

        var errorDescription: String? { I18n.fill(messageKey, messageParams) }

        /// Фоновая проверка про такое молчит: прошлый статус остаётся, повтор — при следующей проверке.
        var isTransient: Bool {
            switch self {
            case .offline, .unavailable, .rateLimited, .timeout: true
            case .noBuilds, .verification: false
            }
        }
    }

    // MARK: - Сеть

    /// Конфигурация сессии GitHub: сторож офлайна (`Net.configuration`), без cookies, кэша и сохранённых паролей.
    nonisolated static func sessionConfiguration(timeout: TimeInterval) -> URLSessionConfiguration {
        let configuration = Net.configuration(.ephemeral)
        configuration.timeoutIntervalForRequest = timeout
        configuration.timeoutIntervalForResource = timeout
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.httpAdditionalHeaders = ["User-Agent": userAgent]
        return configuration
    }

    /// Настоящая сеть: своя сессия на запрос, редиректы — только на `hosts`.
    nonisolated static func liveFetch(hosts: Set<String> = apiHosts) -> GitHubBuildSource.Fetch {
        { request in
            // конфигурация — `sessionConfiguration`, она строится из Net.configuration(.ephemeral)
            let session = URLSession(configuration: GitHubBuilds.sessionConfiguration(timeout: request.timeoutInterval),
                                     delegate: GitHubRedirectPolicy(hosts: hosts), delegateQueue: nil)
            defer { session.finishTasksAndInvalidate() }
            let (data, response) = try await session.data(for: request)
            let http = response as? HTTPURLResponse
            var headers: [String: String] = [:]
            for (key, value) in http?.allHeaderFields ?? [:] {
                if let name = key as? String, let text = value as? String { headers[name.lowercased()] = text }
            }
            return GitHubReply(status: http?.statusCode ?? 0, headers: headers, data: data)
        }
    }
}

/// Поиск сборки «Только мне». Сеть — замыкание `fetch`, чтобы тесты подставляли свой GitHub.
struct GitHubBuildSource: Sendable {
    typealias Fetch = @Sendable (URLRequest) async throws -> GitHubReply

    var fetch: Fetch
    var now: @Sendable () -> Date
    /// Открытые ключи CI из Info.plist; nil — не вшиты (тогда `sonar-artifact.jws` не требуется).
    var ciKeys: [String]?

    init(fetch: @escaping Fetch = GitHubBuilds.liveFetch(), now: @escaping @Sendable () -> Date = { Date() },
         ciKeys: [String]? = SignedUpdateVerifier.ciPublicKeys()) {
        self.fetch = fetch
        self.now = now
        self.ciKeys = ciKeys
    }

    /// Самая новая сборка новее установленной, коммит которой уже в main; nil — обновлений нет.
    /// Бросает `GitHubBuilds.Failure`.
    func latest(installedBuild: Int) async throws -> GitHubBuild? {
        let deadline = now().addingTimeInterval(GitHubBuilds.checkBudget)
        let list = try await get(GitHubBuilds.releasesURL, accept: "application/vnd.github+json", deadline: deadline)
        if let failure = GitHubBuilds.failure(for: list, now: now()) { throw failure }
        let all = try GitHubBuilds.candidates(fromReleases: list.data)
        guard !all.isEmpty else { throw GitHubBuilds.Failure.noBuilds }
        let newer = all.filter { $0.build > installedBuild }
        guard !newer.isEmpty else { return nil }
        for candidate in newer.prefix(GitHubBuilds.maxBranchChecks) {
            guard let url = GitHubBuilds.compareURL(commit: candidate.commit) else { continue }
            let reply = try await get(url, accept: "application/vnd.github+json", deadline: deadline)
            if let failure = GitHubBuilds.failure(for: reply, now: now()) {
                // лимит и сбой GitHub — стоп; 404 / 422 (коммита нет в репозитории) — следующий кандидат
                if failure != .unavailable || reply.status >= 500 || reply.status == 0 { throw failure }
                continue
            }
            guard GitHubBuilds.branchAllows(reply.data) else { continue }
            let verified = try await verifyCI(candidate, deadline: deadline)
            return GitHubBuild(
                tag: candidate.tag, build: candidate.build, commit: candidate.commit, size: candidate.size,
                sha256: candidate.sha256, downloadURL: GitHubBuilds.downloadURL(tag: candidate.tag, file: GitHubBuilds.ipaName),
                pageURL: GitHubBuilds.pageURL(tag: candidate.tag), version: GitHubBuilds.version(fromName: candidate.name),
                title: candidate.name, notes: candidate.notes, ciVerified: verified
            )
        }
        throw GitHubBuilds.Failure.noBuilds
    }

    /// Ключи CI вшиты — `sonar-artifact.jws` обязателен и должен совпасть с тегом, размером и SHA-256 ассета.
    private func verifyCI(_ candidate: GitHubBuilds.Candidate, deadline: Date) async throws -> Bool {
        guard let ciKeys else { return false }
        guard candidate.hasSignature else { throw GitHubBuilds.Failure.verification }
        let url = GitHubBuilds.downloadURL(tag: candidate.tag, file: GitHubBuilds.signatureName)
        let reply = try await get(url, accept: "application/octet-stream", deadline: deadline)
        if let failure = GitHubBuilds.failure(for: reply, now: now()) {
            // лимит и 5xx — сбой GitHub; остальное (404, редирект на чужой хост) — файла подписи нет
            if case .rateLimited = failure { throw failure }
            throw reply.status >= 500 ? GitHubBuilds.Failure.unavailable : GitHubBuilds.Failure.verification
        }
        guard reply.data.count <= GitHubBuilds.maxSignatureSize else { throw GitHubBuilds.Failure.verification }
        let token = String(decoding: reply.data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            try SignedUpdateVerifier.verifyCIArtifact(token, ciKeys: ciKeys, platform: "ios", tag: candidate.tag,
                                                      size: candidate.size, sha256: candidate.sha256)
        } catch {
            throw GitHubBuilds.Failure.verification
        }
        return true
    }

    private func get(_ url: URL, accept: String, deadline: Date) async throws -> GitHubReply {
        guard !OfflineFlag.isOn else { throw GitHubBuilds.Failure.offline }
        let remaining = deadline.timeIntervalSince(now())
        guard remaining >= 1 else { throw GitHubBuilds.Failure.timeout }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: min(GitHubBuilds.requestTimeout, remaining))
        request.setValue(accept, forHTTPHeaderField: "Accept")
        request.setValue(GitHubBuilds.userAgent, forHTTPHeaderField: "User-Agent")
        request.httpShouldHandleCookies = false
        do {
            return try await fetch(request)
        } catch {
            throw GitHubBuilds.failure(transport: error)
        }
    }
}

/// Редиректы GitHub: только на разрешённые хосты по HTTPS; авторизация и cookies не переносятся.
final class GitHubRedirectPolicy: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let hosts: Set<String>

    init(hosts: Set<String>) {
        self.hosts = hosts
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        guard GitHubBuilds.allowsRedirect(to: request.url, hosts: hosts) else {
            completionHandler(nil)
            return
        }
        var clean = request
        clean.setValue(nil, forHTTPHeaderField: "Authorization")
        clean.setValue(nil, forHTTPHeaderField: "Cookie")
        clean.httpShouldHandleCookies = false
        completionHandler(clean)
    }
}

extension UpdateRelease {
    /// Сборка «Только мне»: ставится только по `github` (размер и SHA-256 из GitHub), без решения сервера.
    init(github build: GitHubBuild) {
        self.init(build: build.build, version: build.version, title: build.title, pageURL: build.pageURL,
                  notes: build.notes, downloadURL: build.downloadURL, github: build, channel: "dev")
    }
}
