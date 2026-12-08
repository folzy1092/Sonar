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
///    только когда токен отклонён так на двух разных запросах подряд (PACK_3 §2.4): один отказ бывает случайным.
/// Каждый шаг — строка в журнале сбоев, без значений ключей.
enum SoundCloudRepair {
    /// Что обновили — для строки журнала.
    enum Fix: Equatable, Sendable {
        case clientId
        case token
        case server

        var journal: String {
            switch self {
            case .clientId: "SoundCloud: 401 — взял новый публичный client_id, запрос прошёл"
            case .token: "SoundCloud: 401 — вход обновлён тихо (новый oauth_token), запрос прошёл"
            case .server: "SoundCloud: 401 — взял вход с сервера, запрос прошёл"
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

    /// Сколько отказов токена подряд (на разных запросах) нужно для плашки.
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
    static let journalDeferred = "SoundCloud: 401 в фоне — новый client_id не помог, тихий вход отложен до открытия Sonar"
    static let journalRelogin = "SoundCloud: 401 — ни новый client_id, ни тихий вход, ни вход с сервера не помогли, нужен вход заново"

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

    /// Ключи сработали, если ответ — не 401/403 (404 и прочее — уже не про ключи).
    static func passed<T>(_ result: Result<T, any Error>) -> Bool {
        if case .failure(let error) = result { return !MusicCore.isAuthError(error) }
        return true
    }

    /// Починка после 401/403 на ключах `old`. `call` — сам запрос; `freshId` — публичный client_id с
    /// сайта; `relogin` — тихий вход (прежний токен → `Silent`); `server` — вход SoundCloud с сервера Sonar
    /// (нет сервера, входа или сети — nil).
    static func repair<T: Sendable>(old: SoundCloudCreds, error: any Error,
                          call: @Sendable (SoundCloudCreds) async throws -> T,
                          freshId: @Sendable () async throws -> String,
                          relogin: @Sendable (String?) async -> Silent,
                          server: @Sendable () async -> SoundCloudCreds? = { nil }) async -> Outcome<T> {
        var notes: [String] = []
        let id = (try? await freshId()) ?? old.clientId
        if id != old.clientId {
            let creds = SoundCloudCreds(clientId: id, oauthToken: old.oauthToken)
            let result = await attempt(call, creds)
            if passed(result) { return Outcome(result: result, save: (creds, .clientId), relogin: false) }
        }
        guard let oldToken = old.oauthToken else {
            // без токена входить нечем — ошибка как есть
            return Outcome(result: .failure(error), save: nil, relogin: false)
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
            if passed(result) { return Outcome(result: result, save: (creds, .token), relogin: false) }
            notes.append(SilentNote.newCookieStill401.rawValue)
        } else if let note = silent.note {
            notes.append(note.rawValue)
        }
        if let remote = await server(), let token = remote.oauthToken, !token.isEmpty, !tried.contains(token) {
            // client_id — свежий, если он у нас есть; иначе тот, что пришёл с сервера
            let creds = SoundCloudCreds(clientId: id != old.clientId ? id : (remote.clientId.isEmpty ? id : remote.clientId),
                                        oauthToken: token)
            let result = await attempt(call, creds)
            if passed(result) { return Outcome(result: result, save: (creds, .server), relogin: false, notes: notes) }
            notes.append(journalServerStill401)
        } else {
            notes.append(journalServerNone)
        }
        return Outcome(result: .failure(ServiceError(message: reloginMessage)), save: nil, relogin: true, notes: notes)
    }

    private static func attempt<T: Sendable>(_ call: @Sendable (SoundCloudCreds) async throws -> T,
                                   _ creds: SoundCloudCreds) async -> Result<T, any Error> {
        do { return .success(try await call(creds)) } catch { return .failure(error) }
    }
}
