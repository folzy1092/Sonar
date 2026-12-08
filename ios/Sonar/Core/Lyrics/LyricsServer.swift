import Foundation

/// Тексты с сервера Sonar (docs/PACK_1.md §5, API.md «Тексты») — как ПК `lyrics/server.rs`, правила менять в обоих
/// местах: до lrclib → Genius спросить свой текст (`GET /lyrics/<ref>` — для этого пользователя или общий), не нашлось
/// нигде — сказать серверу (`POST /lyrics/misses`, только ссылка, исполнитель и название), правила разбора перезаливов —
/// `GET /lyrics/rules` (файл из репо — запасной, `LyricsRules`). Без входа и в офлайне — ничего не спрашиваем.
/// Третье место — Android `core/lyrics/LyricsServer.kt`: менять во всех местах — ПК, iOS, Android.
enum LyricsServer {
    /// Подпись источника: меню текста пишет «Текст добавлен в Sonar».
    static let source = "Sonar"
    /// Сервер молчит дольше — ищем как обычно: lrclib не должен ждать зависшее соединение.
    static let timeout: TimeInterval = 2
    /// После сетевого сбоя столько сервер про тексты не спрашиваем (404 — не сбой).
    static let pause: TimeInterval = 5 * 60
    /// Текст из кэша сверяем с сервером не чаще (свой текст могли добавить, поменять или снять).
    static let recheck: TimeInterval = 6 * 3600

    /// Локальные файлы на сервер не отправляем: текст никто не увидит, а имя файла может быть личным.
    static func asksServer(_ ref: String) -> Bool { !ref.isEmpty && !ref.hasPrefix("local:") }

    /// Пора ли сверить кэш с сервером (раз в `recheck`; часы назад — сверяем).
    static func recheckDue(last: Date?, now: Date) -> Bool {
        guard let last else { return true }
        return now.timeIntervalSince(last) >= recheck || last > now
    }

    /// Что ответил сервер.
    enum Own: Equatable {
        case found(Lyrics)
        /// Своего текста нет (404).
        case missing
        /// Сбой, пауза после сбоя — не знаем.
        case unknown
    }

    /// Ответ `GET /lyrics/<ref>` → текст. Пустой или битый — nil.
    static func lyrics(from data: Data, duration: Double) -> Lyrics? {
        guard let json = try? JSONValue(data: data), let raw = json["text"].string else { return nil }
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        let synced = json["synced"].bool ?? false
        let lines = synced ? LyricsParser.parseLRC(text, trackLength: duration) : LyricsParser.plainLines(text)
        guard !lines.isEmpty else { return nil }
        return Lyrics(lines: lines, synced: synced && lines.contains { $0.start > 0 }, source: source)
    }

    struct Miss: Encodable, Equatable {
        let ref: String
        let artist: String
        let title: String
    }

    struct MissBody: Encodable, Equatable {
        let misses: [Miss]
    }

    static func missBody(_ query: LyricsQuery) -> MissBody {
        MissBody(misses: [Miss(ref: query.key, artist: query.artist, title: query.title)])
    }

    /// Адрес API и сессия, если вошли и не в офлайне.
    @MainActor
    static func credentials() -> (base: URL, token: String)? {
        let account = AccountStore.shared
        guard !OfflineFlag.isOn, let base = account.apiBaseURL, let token = account.sessionToken else { return nil }
        return (base, token)
    }
}

/// Пауза после сетевого сбоя: общая на все запросы текстов.
actor LyricsServerHealth {
    static let shared = LyricsServerHealth()
    private var downUntil = Date.distantPast

    var isDown: Bool { Date() < downUntil }
    func failed() { downUntil = Date().addingTimeInterval(LyricsServer.pause) }
}

/// Поиск с сервером впереди: свой текст Sonar → обычный поиск (`LyricsFinder`) → промах серверу.
struct ServerFirstLyrics: LyricsProviding {
    typealias Credentials = @Sendable () async -> (base: URL, token: String)?

    var inner: LyricsProviding = LyricsFinder()
    var transport: LyricsTransport = URLSessionLyricsTransport()
    var rules: LyricsRules = .shared
    var credentials: Credentials = { await LyricsServer.credentials() }
    var health: LyricsServerHealth = .shared

    /// Вошли, не офлайн, сервер не в паузе после сбоя и трек не локальный — тогда спрашиваем.
    private func reachable(_ query: LyricsQuery) async -> (base: URL, token: String)? {
        guard LyricsServer.asksServer(query.key), !(await health.isDown) else { return nil }
        return await credentials()
    }

    func find(_ query: LyricsQuery) async throws -> Lyrics? {
        let creds = await reachable(query)
        await rules.use(server: creds?.base)
        if let creds, case let .found(own) = await ask(query, creds) { return own }
        let found = try await inner.find(query)
        if found == nil, let creds {
            let ignored = await rules.current.isIgnored(query.key)
            // инструментал из правил — не промах; «не найдено» показываем сразу, промах уходит фоном
            if !ignored { Task { await reportMiss(query, creds) } }
        }
        return found
    }

    /// Сверка текста из кэша со своим на сервере: новый или поменялся — он; свой сняли — обычный поиск (ничего —
    /// пустой текст); сервер не ответил или всё как было — nil.
    func recheckOwn(_ query: LyricsQuery, cached: Lyrics) async -> Lyrics? {
        guard let creds = await reachable(query) else { return nil }
        switch await ask(query, creds) {
        case let .found(own):
            return own == cached ? nil : own
        case .missing where cached.source == LyricsServer.source:
            do {
                return try await inner.find(query) ?? Lyrics(lines: [], synced: false, source: "")
            } catch {
                return nil // сеть не ответила — пусть остаётся прежний
            }
        default:
            return nil
        }
    }

    func ask(_ query: LyricsQuery, _ creds: (base: URL, token: String)) async -> LyricsServer.Own {
        var url = creds.base
        url.append(path: "lyrics")
        url.append(path: query.key)
        var request = URLRequest(url: url, timeoutInterval: LyricsServer.timeout)
        request.setValue("Bearer \(creds.token)", forHTTPHeaderField: "Authorization")
        guard let response = try? await transport.send(request) else {
            await health.failed()
            return .unknown
        }
        switch response.status {
        case 200: return LyricsServer.lyrics(from: response.body, duration: query.duration).map { .found($0) } ?? .missing
        case 404: return .missing
        default: return .unknown
        }
    }

    func reportMiss(_ query: LyricsQuery, _ creds: (base: URL, token: String)) async {
        var request = URLRequest(url: creds.base.appending(path: "lyrics/misses"), timeoutInterval: LyricsServer.timeout)
        request.httpMethod = "POST"
        request.setValue("Bearer \(creds.token)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONEncoder().encode(LyricsServer.missBody(query))
        _ = try? await transport.send(request)
    }

    func annotations(_ query: LyricsQuery) async throws -> [LyricsAnnotation] { try await inner.annotations(query) }

    func translate(_ lines: [String], to language: String) async throws -> (lines: [String], source: String) {
        try await inner.translate(lines, to: language)
    }

    func recheck(_ key: String) async { await inner.recheck(key) }
}
