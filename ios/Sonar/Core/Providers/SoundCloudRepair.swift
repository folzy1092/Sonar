import Foundation

/// Зеркало на Android: `android/app/src/main/java/com/folzy/sonar/core/providers/SoundCloudRepair.kt` — порядок шагов и правило двух отказов менять в обоих местах.
/// SoundCloud ответил 401/403 на своих ключах (docs/POLISH_PROMPT.md п. 8, как ПК `services/sc_repair.rs` — **порядок
/// шагов менять в обоих местах**). Ключи при входе — публичный client_id с soundcloud.com и cookie `oauth_token`;
/// SoundCloud время от времени меняет публичный client_id, и старый начинает отвечать 401. Порядок починки:
/// 1. взять публичный client_id заново и повторить запрос — помогло, сохраняем новый id;
/// 2. не помогло — тихо обновить вход: скрытый WKWebView с постоянным хранилищем входа SoundCloud
///    отдаёт свежий `oauth_token` (`SoundCloudSilentLogin`);
/// 3. не помогло — взять вход с сервера (`GET /services/credentials`, IOS_COMPACT Э9): ПК освежает свой вход сам, и
///    свежий токен почти всегда уже там (у iPhone своей сессии soundcloud.com может и не быть — вход пришёл синком);
/// 4. и это не помогло — запрос отклонён. Плашка «Войди в SoundCloud заново» (`SoundCloudRepair.reloginNeeded`) —
///    после отказа проверки аккаунта и полного безуспешного восстановления; отказ одного трека не меняет вход.
/// Каждый шаг — строка в журнале сбоев, без значений ключей.
enum SoundCloudRepair {
    struct ResourceDenied: LocalizedError, Sendable {
        let status: Int
        var errorDescription: String? { "Нет доступа (HTTP \(status))" }
    }

    /// Повтор гостевого запроса не нужен. Только при неполной карточке того же трека
    /// с известной политикой доступна отдельная проверка через подключённый аккаунт.
    struct PublicAdmissionDenied: LocalizedError, Sendable {
        var canCheckAccount = false
        var widget: SoundCloudWidgetRequest?
        var errorDescription: String? { "SoundCloud: у трека нет доступного потока" }
    }

    /// We reached the end of the account repair after a verified refusal, but the login
    /// window couldn't be opened. Other failures (transport, 429/5xx) are inconclusive.
    static func confirmedWindowFailure(_ notes: [String]) -> Bool {
        notes.contains(SilentNote.windowFailed.rawValue) &&
            (notes.last == journalServerNone || notes.last == journalServerStill401)
    }

    /// The personal account is a distinct, already-authorized access route. Never turn
    /// transport or throttling into a second stream request using a different identity.
    static func mayTryPersonalPlayback(after error: any Error) -> Bool {
        if let guest = error as? PublicAdmissionDenied { return guest.canCheckAccount }
        if let denied = error as? Unplayable {
            return denied.reason == .unavailable || denied.reason == .preview
        }
        if let status = (error as? ServiceError)?.httpStatus {
            return [401, 403, 404].contains(status)
        }
        return false
    }

    /// Что обновили — для строки журнала.
    enum Fix: Equatable, Sendable {
        case clientId
        case token
        case server

        var journal: String {
            switch self {
            case .clientId: "SoundCloud: 401 — взял новый публичный client_id, профиль подтверждён"
            case .token: "SoundCloud: 401 — вход обновлён тихо (новый oauth_token), профиль подтверждён"
            case .server: "SoundCloud: 401 — взял вход с сервера, профиль подтверждён"
            }
        }
    }

    /// Как прошёл тихий вход — строкой в журнал (Б3: по ней видно, на каком шаге ломается). Строки — как ПК `NOTE_*`.
    enum SilentNote: String, Sendable {
        case noCookie = "SoundCloud: тихий вход — cookie нет"
        case deviceCheck = "SoundCloud: тихий вход — SoundCloud просит проверку устройства"
        case windowFailed = "SoundCloud: тихий вход — скрытое окно не открылось"
        case sameCookie = "SoundCloud: тихий вход — cookie та же"
        case newCookieStill401 = "SoundCloud: тихий вход — новая cookie, но 401"
    }

    /// Чем кончился тихий вход (`SoundCloudSilentLogin`, ПК — `sc_repair::Silent`).
    enum Silent: Equatable, Sendable {
        /// Новый `oauth_token`, не тот, что отклонили.
        case fresh(String)
        /// На сайте та же cookie, что отклонили.
        case same
        /// Cookie входа нет вовсе.
        case noCookie
        /// SoundCloud показал «Проверку устройства» (антибот) — в скрытом окне её не пройти.
        case deviceCheck
        /// Скрытое окно не открылось (нет окна приложения, офлайн).
        case windowFailed

        var note: SilentNote? {
            switch self {
            case .fresh: nil
            case .same: .sameCookie
            case .noCookie: .noCookie
            case .deviceCheck: .deviceCheck
            case .windowFailed: .windowFailed
            }
        }

        /// Итог по наблюдениям за окном: новая cookie > проверка устройства > та же cookie > ничего.
        static func outcome(fresh: String?, deviceCheck: Bool, seenSame: Bool) -> Silent {
            if let fresh, !fresh.isEmpty { return .fresh(fresh) }
            if deviceCheck { return .deviceCheck }
            return seenSame ? .same : .noCookie
        }
    }

    /// Исторический счетчик двух отказов (совместимые тесты прежней стратегии). Новая клиентская
    /// политика использует подтверждение отдельного /me и завершенного восстановления.
    static let strikesToPlaque = 2
    /// Отказы в пределах этого окна после прошлого — та же пачка запросов одной страницы: заново не чиним и вторым
    /// отказом не считаем (как ПК `sc_repair::BURST`).
    static let burst: TimeInterval = 30

    /// Отказы токена подряд (ПК — `sc_repair::Strikes`, **правило менять в обоих местах**).
    struct Strikes: Equatable, Sendable {
        var count = 0
        var last: Date?

        /// Прошлый отказ был только что — этот запрос из той же пачки.
        func inBurst(_ now: Date) -> Bool {
            guard let last else { return false }
            return now.timeIntervalSince(last) < SoundCloudRepair.burst
        }

        func refused(_ now: Date) -> Strikes { Strikes(count: count + 1, last: now) }

        /// Пора ли показать плашку «Войди заново».
        var plaqueDue: Bool { count >= SoundCloudRepair.strikesToPlaque }
    }

    /// Первый отказ токена: плашку ещё не показываем.
    static let journalFirstStrike = "SoundCloud: 401 — токен отклонён, плашку покажу, если откажет и следующий запрос"
    static let journalServerNone = "SoundCloud: на сервере другого входа нет"
    static let journalServerStill401 = "SoundCloud: вход с сервера тоже отвечает 401"
    static let journalDeferred = "SoundCloud: 401 в фоне — плашка входа отложена до открытия Sonar"
    static let journalRelogin = "SoundCloud: 401 — ни новый client_id, ни тихий вход, ни вход с сервера не помогли, нужен вход заново"

    struct VerificationPending: LocalizedError, Sendable {
        var errorDescription: String? { "Не удалось проверить" }
    }

    /// The failing operation was an account check, not the track. Only known transport/cancellation
    /// keeps its original type; an HTTP error or invalid profile cannot classify the requested resource.
    static func inconclusive(_ error: any Error) -> any Error {
        if ServiceErrorText.networkLine(error) != nil || ServiceErrorText.isCancellation(error) { return error }
        return VerificationPending()
    }

    /// Текст ошибки, когда починить не вышло.
    static let reloginMessage = "SoundCloud: вход устарел — войди в SoundCloud заново"
    /// Первый отказ (или та же пачка запросов): звать перезаходить рано — как ПК `sc_repair::retry_error`.
    static let retryMessage = "SoundCloud не ответил — попробуй ещё раз"

    /// Ядро не починило ключи — показать плашку входа (слушает `SoundCloudRelogin`).
    static let reloginNeeded = Notification.Name("sonar.soundcloud.relogin")

    struct Outcome<T: Sendable>: Sendable {
        var result: Result<T, any Error>
        /// Новые ключи, которые сработали, — сохранить.
        var save: (creds: SoundCloudCreds, fix: Fix)?
        /// Починить не вышло — токен отклонён (плашка — по `Strikes.plaqueDue`).
        var relogin: Bool
        /// Строки журнала по шагам (без ключей).
        var notes: [String] = []
    }

    /// One shared check per credential generation. The result is a credential decision, never another
    /// request's track/playlist. The caller owns this value inside its actor and clears only its own flight.
    struct Flight<Value: Sendable> {
        private var active: (id: UUID, task: Task<Value, Never>)?
        mutating func join(_ work: @escaping @Sendable () async -> Value) -> (id: UUID, task: Task<Value, Never>) {
            if let active { return active }
            let entry = (id: UUID(), task: Task { await work() })
            active = entry
            return entry
        }

        mutating func finish(_ id: UUID) {
            if active?.id == id { active = nil }
        }
    }

    /// The caller validates the authenticated account, not the public track or a cached response.
    /// No response, malformed data, 404, 429 and 5xx are NOT evidence that credentials worked or expired.
    private static func candidate<T: Sendable>(_ result: Result<T, any Error>, _ creds: SoundCloudCreds,
                                                fix: Fix, notes: [String]) -> Outcome<T>? {
        switch result {
        case .success: return Outcome(result: result, save: (creds, fix), relogin: false, notes: notes)
        case .failure(let e) where MusicCore.isAuthError(e): return nil
        case .failure(let e): return Outcome(result: .failure(inconclusive(e)), save: nil, relogin: false, notes: notes)
        }
    }

    /// Починка после 401/403 на ключах `old`. `call` — проверка того же профиля; `freshId` — публичный client_id с
    /// сайта; `relogin` — тихий вход (прежний токен → `Silent`); `server` — вход SoundCloud с сервера Sonar
    /// (нет сервера, входа или сети — nil).
    static func repair<T: Sendable>(old: SoundCloudCreds, error originalError: any Error,
                          call: @Sendable (SoundCloudCreds) async throws -> T,
                          freshId: @Sendable () async throws -> String,
                          relogin: @Sendable (String?) async -> Silent,
                          server: @Sendable () async throws -> SoundCloudCreds? = { nil }) async -> Outcome<T> {
        var notes: [String] = []
        let id: String
        do { id = try await freshId() } catch {
            return Outcome(result: .failure(old.oauthToken == nil ? originalError : inconclusive(error)), save: nil, relogin: false,
                           notes: ["SoundCloud: проверка входа отложена — не удалось проверить client_id"])
        }
        if id != old.clientId {
            let creds = SoundCloudCreds(clientId: id, oauthToken: old.oauthToken)
            let result = await attempt(call, creds)
            if let out = candidate(result, creds, fix: .clientId, notes: notes) { return out }
        }
        guard let oldToken = old.oauthToken else {
            // без токена входить нечем — ошибка как есть
            return Outcome(result: .failure(originalError), save: nil, relogin: false)
        }
        var tried: Set<String> = [oldToken]
        var silent = await relogin(oldToken)
        if case .fresh(let token) = silent {
            if token.isEmpty { silent = .noCookie } else if token == oldToken { silent = .same }
        }
        if case .fresh(let token) = silent {
            tried.insert(token)
            let creds = SoundCloudCreds(clientId: id, oauthToken: token)
            let result = await attempt(call, creds)
            if let out = candidate(result, creds, fix: .token, notes: notes) { return out }
            notes.append(SilentNote.newCookieStill401.rawValue)
        } else if let note = silent.note {
            notes.append(note.rawValue)
        }
        let remote: SoundCloudCreds?
        do { remote = try await server() } catch {
            notes.append("SoundCloud: проверка входа на сервере Sonar недоступна")
            // An error from Sonar (even HTTP 401) is not an authentication verdict from SoundCloud.
            return Outcome(result: .failure(inconclusive(error)),
                           save: nil, relogin: false, notes: notes)
        }
        if let remote, let token = remote.oauthToken, !token.isEmpty, !tried.contains(token) {
            // client_id — свежий, если он у нас есть; иначе тот, что пришёл с сервера
            let creds = SoundCloudCreds(clientId: id != old.clientId ? id : (remote.clientId.isEmpty ? id : remote.clientId),
                                        oauthToken: token)
            let result = await attempt(call, creds)
            if let out = candidate(result, creds, fix: .server, notes: notes) { return out }
            notes.append(journalServerStill401)
        } else {
            notes.append(journalServerNone)
        }
        if silent == .windowFailed {
            return Outcome(result: .failure(VerificationPending()), save: nil, relogin: false, notes: notes)
        }
        return Outcome(result: .failure(ServiceError(message: reloginMessage)), save: nil, relogin: true, notes: notes)
    }

    private static func attempt<T: Sendable>(_ call: @Sendable (SoundCloudCreds) async throws -> T,
                                   _ creds: SoundCloudCreds) async -> Result<T, any Error> {
        do { return .success(try await call(creds)) } catch { return .failure(error) }
    }
}

/// Общий публичный ID для параллельных чтений каталога и плеера.
/// Начальная загрузка не расходует попытку обновления после 401.
actor SoundCloudPublicIDs {
    private var cached: String?
    private var refreshAt: Date?
    private var pending: Task<String, Error>?

    func resolve(fallback: String?, rejected: String? = nil, now: Date = Date(),
                 fetch: @escaping @Sendable () async throws -> String) async throws -> String {
        if let id = cached ?? fallback, id != rejected { return id }
        if let pending { return try await pending.value }
        if let rejected {
            if let refreshAt, (0..<30).contains(now.timeIntervalSince(refreshAt)) { return rejected }
            refreshAt = now
        }
        let task = Task { try await fetch() }
        pending = task
        defer { pending = nil }
        let id = try await task.value
        cached = id
        return id
    }
}
