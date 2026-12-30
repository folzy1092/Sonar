import Foundation
import Observation

/// Аккаунт Sonar на телефоне: вход логином и паролем, регистрация, вход быстрой ссылкой (бот или другое
/// устройство), подтверждение чужого входа, профиль и устройства.
///
/// `serverEnabled` = задан адрес (Info.plist `SonarAPIBaseURL` = `https://try-sonar.ru/api` или настройка
/// `server.url`) **и** флаг `server.enabled` (с 2026-11-25 умолчание true). Вход обязателен, как на ПК (решение владельца
/// 2026-11-26): `needsGate` — сервер включён, отвечает на `/health`, а входа нет; тогда `RootView` закрывает приложение
/// воротами `AuthGateView`. Сервер лёг или офлайн-режим — ворот нет. Выключить флаг — ни одного запроса, синк не стартует.
///
/// Заблокированный аккаунт (`403 account_banned`): сессия стирается, `banned` хранит срок и причину — ворота показывают их
/// вместо обычного приглашения, а `onBanned` останавливает музыку.
@MainActor
@Observable
final class AccountStore {
    static let shared = AccountStore()

    /// Ключ флага в настройках (не синхронизируется — префикс `server.`).
    static let enabledKey = "server.enabled"
    /// Свой адрес сервера поверх Info.plist (для проверки на тестовом сервере).
    static let urlKey = "server.url"
    static let plistKey = "SonarAPIBaseURL"

    /// Включён ли сервер — всё аккаунтное и синк только при true.
    static var serverEnabled: Bool { isEnabled(settings: .shared, plistURL: plistURL) }

    static var plistURL: String? { Bundle.main.object(forInfoDictionaryKey: plistKey) as? String }

    static func isEnabled(settings: SettingsStore, plistURL: String?) -> Bool {
        settings.bool(enabledKey) && baseURL(settings: settings, plistURL: plistURL) != nil
    }

    /// Адрес API: настройка `server.url`, иначе Info.plist. Пусто / не https — nil.
    static func baseURL(settings: SettingsStore, plistURL: String?) -> URL? {
        let custom = settings.string(urlKey).trimmingCharacters(in: .whitespaces)
        let raw = custom.isEmpty ? (plistURL ?? "") : custom
        guard let url = URL(string: raw.hasSuffix("/") ? String(raw.dropLast()) : raw),
              let scheme = url.scheme, scheme == "https" || scheme == "http", url.host != nil else { return nil }
        return url
    }

    // MARK: состояние

    private(set) var user: AccountUser?
    /// Инвалидирует допуск установленной сборки без чтения Keychain из аудиотаймера.
    private(set) var buildAccessSessionEpoch = 0
    /// `build_channels` последнего удачного /me (UserDefaults): каналы обновлений видны и без связи с сервером.
    /// Стирается при выходе. nil — ещё не было ни одного /me с этим полем.
    private(set) var cachedBuildChannels: [String]?
    /// Каналы обновлений аккаунта для переключателя и выбора пути проверки: кэш /me, иначе профиль из связки.
    var buildChannels: [String]? { cachedBuildChannels ?? user?.buildChannels }
    private var smartPlaylistScopeKey: String?
    // Only presence, never the token itself. Keychain access belongs at session boundaries, not in SwiftUI body.
    private var listeningTokenPresence: Bool? // nil = inaccessible, not a guest
    @ObservationIgnored private var listeningIdentity: (revision: UInt64, id: String?, confirmed: String?, owner: ListeningOwner)?
    @ObservationIgnored private var listeningEndpoint: (revision: UInt64, base: URL?, enabled: Bool)?

    private func readListeningTokenPresence() -> Bool? {
        if vault.token != nil { return true }
        return vault.secrets.has(SessionVault.tokenAccount) ? nil : false
    }

    private var listeningServer: (base: URL?, enabled: Bool) {
        let revision = settings.serverRevision
        if let cached = listeningEndpoint, cached.revision == revision { return (cached.base, cached.enabled) }
        let base = apiBaseURL, enabled = settings.bool(Self.enabledKey) && base != nil
        listeningEndpoint = (revision, base, enabled)
        return (base, enabled)
    }

    var listeningOwner: ListeningOwner {
        let presence = listeningTokenPresence, id = user?.id
        guard presence == true, let id else {
            return presence == false && id == nil ? .guest : .unverified
        }
        let revision = settings.serverRevision, confirmed = smartPlaylistScopeKey
        if let cached = listeningIdentity, cached.revision == revision, cached.id == id, cached.confirmed == confirmed {
            return cached.owner
        }
        let owner: ListeningOwner
        if let base = listeningServer.base, let key = SmartPlaylistScope.accountKey(base: base, userID: id), key == confirmed {
            owner = .account(key)
        } else { owner = .unverified }
        listeningIdentity = (revision, id, confirmed, owner)
        return owner
    }

    var listeningSessionStamp: SessionStamp {
        let endpoint = listeningServer
        return SessionStamp(epoch: buildAccessSessionEpoch, serverRevision: settings.serverRevision, base: endpoint.base, enabled: endpoint.enabled)
    }

    /// Recheck an unavailable credential on foreground without letting an unreadable vault appear as a guest.
    func refreshListeningIdentity() {
        let presence = readListeningTokenPresence()
        guard listeningTokenPresence != presence else { return }
        let wasInaccessible = listeningTokenPresence == nil
        listeningTokenPresence = presence
        if wasInaccessible, presence == true, user == nil {
            // First unlock after launch can make the original cached identity available again.
            user = vault.user
            smartPlaylistScopeKey = vault.smartPlaylistScopeKey
        }
        listeningIdentity = nil
        buildAccessSessionEpoch &+= 1
    }

    private(set) var devices: [AccountDevice] = []
    /// Код быстрой ссылки, открытой на этом устройстве (`sonar://auth/<code>`) — показать `ApproveLoginSheet`.
    var pendingApproval: String?
    /// Сообщение для тоста.
    var message: String?

    var signedIn: Bool { user != nil && vault.token != nil }

    /// Профиль без подтверждения адреса (в том числе старая сессия после обновления) не владеет smart.json.
    var smartPlaylistScope: SmartPlaylistScope {
        guard signedIn, let base = apiBaseURL, let user,
              let key = SmartPlaylistScope.accountKey(base: base, userID: user.id),
              key == smartPlaylistScopeKey else { return .device }
        return .account(key)
    }

    private func bindSmartPlaylistScope(base: URL, userID: String) {
        let key = SmartPlaylistScope.accountKey(base: base, userID: userID)
        vault.smartPlaylistScopeKey = key
        smartPlaylistScopeKey = key
    }
    /// Сервер ответил на `/health` при последней проверке (`checkServer`).
    private(set) var reachable = false
    /// nil до первого ответа, после успеха или при выключенной настройке.
    private(set) var healthError: String?
    private(set) var healthChecked = false
    private(set) var healthChecking = false
    @ObservationIgnored private var healthProbe = UUID()
    /// Аккаунт заблокирован: срок и причина для ворот. Входом в другой аккаунт сбрасывается.
    private(set) var banned: BanInfo?
    /// Ворота входа: сервер включён и отвечает, а входа нет. Офлайн-режим учитывает `RootView` (он наблюдаемый).
    var needsGate: Bool { enabled() && reachable && !signedIn }
    /// Блокировка пришла — остановить музыку (`SonarApp`).
    @ObservationIgnored var onBanned: (@MainActor () -> Void)?
    /// Сессия закончилась — плеер останавливается и забывает очередь (ставит `PlaybackEngine`), чтобы она не досталась
    /// следующему пользователю.
    @ObservationIgnored var onSignedOut: (@MainActor () -> Void)?
    /// Вошли: ключ аккаунта (id пользователя) — плеер решает, оставить очередь или забыть (`AccountChange`).
    @ObservationIgnored var onAccountKey: (@MainActor (String) -> Void)?

    /// Это устройство в списке (после `loadDevices`).
    var currentDevice: AccountDevice? { devices.first(where: \.current) }

    /// Можно ли сейчас выходить на других устройствах (своя сессия старше 24 ч).
    func canRevokeOthers(now: Date = Date()) -> Bool {
        guard let current = currentDevice else { return false }
        return DeviceRules.canRevokeOthers(currentSessionCreatedAt: current.createdAt, now: Int64(now.timeIntervalSince1970 * 1000))
    }

    /// Вошли / вышли — `SyncService` запускается или останавливается.
    @ObservationIgnored var onSessionChange: (@MainActor (Bool) -> Void)?
    /// Первый обмен с сервером после входа в этом запуске (ставит `SyncService`, пока идёт `onSessionChange(true)`);
    /// nil — входа не было или синка нет. Его ждёт `OnboardingStore`: входы в сервисы с других устройств приезжают после него.
    @ObservationIgnored var firstSync: Task<Void, Never>?

    @ObservationIgnored let vault: SessionVault
    @ObservationIgnored private let settings: SettingsStore
    @ObservationIgnored private let plistURL: String?
    @ObservationIgnored private let diagnostic: SonarConnectionProbe?
    @ObservationIgnored private let fetch: APIClient.Fetch?
    @ObservationIgnored private let pollInterval: Duration
    @ObservationIgnored private let device: (String) -> DeviceDescriptor
    @ObservationIgnored private let channelDefaults: UserDefaults
    @ObservationIgnored private let importModel: ImportModel

    init(settings: SettingsStore? = nil, secrets: SecretStore? = nil, plistURL: String?? = nil,
         fetch: APIClient.Fetch? = nil, pollInterval: Duration = .seconds(2),
         device: ((String) -> DeviceDescriptor)? = nil, channelDefaults: UserDefaults? = nil, importModel: ImportModel? = nil, diagnostic: SonarConnectionProbe? = nil) {
        self.settings = settings ?? .shared
        self.vault = SessionVault(secrets: secrets ?? Self.defaultSecrets())
        self.plistURL = plistURL ?? Self.plistURL
        self.fetch = fetch
        self.diagnostic = diagnostic ?? (fetch == nil ? .shared : nil)
        self.pollInterval = pollInterval
        self.device = device ?? { DeviceInfo.descriptor(id: $0) }
        self.channelDefaults = channelDefaults ?? .standard
        self.importModel = importModel ?? .shared
        user = vault.token == nil ? nil : vault.user
        // без сессии кэш чужой (выход мог не дойти до конца) — не показываем
        cachedBuildChannels = vault.token == nil ? nil : BuildChannelsCache.load(self.channelDefaults)
        smartPlaylistScopeKey = vault.smartPlaylistScopeKey
        listeningTokenPresence = readListeningTokenPresence()
    }

    /// Кэш каналов из удачного /me или входа: поля нет — кэш стирается (сервер решил «только релиз»).
    private func rememberBuildChannels(_ channels: [String]?) {
        cachedBuildChannels = BuildChannelsCache.known(channels)
        BuildChannelsCache.save(channels, to: channelDefaults)
    }

    private static func defaultSecrets() -> SecretStore {
        #if canImport(Security)
        KeychainSecrets()
        #else
        MemorySecrets()
        #endif
    }

    func enabled() -> Bool {
        Self.isEnabled(settings: settings, plistURL: plistURL)
    }

    /// Описание этого устройства для сервера.
    var deviceDescriptor: DeviceDescriptor { device(vault.deviceId) }

    /// Клиент с текущей сессией. Сервер выключен — `APIError.serverOff`, без единого запроса.
    func api() throws -> AccountAPI {
        guard enabled(), let base = Self.baseURL(settings: settings, plistURL: plistURL) else { throw APIError.serverOff }
        return AccountAPI(client: APIClient(base: base, token: vault.token, fetch: fetch))
    }

    /// Токен для синка и других клиентов API (nil — не вошли или сервер выключен).
    var sessionToken: String? { enabled() ? vault.token : nil }

    var apiBaseURL: URL? { Self.baseURL(settings: settings, plistURL: plistURL) }

    /// Отличает и повторный вход с тем же id. В отметке нет данных авторизации.
    struct SessionStamp: Equatable, Sendable {
        let epoch: Int
        let serverRevision: UInt64
        let base: URL?
        let enabled: Bool
    }

    @ObservationIgnored private var loginLink: (id: UUID, stamp: SessionStamp)?
    @ObservationIgnored private var registration: UUID?

    var sessionStamp: SessionStamp {
        SessionStamp(epoch: buildAccessSessionEpoch, serverRevision: settings.serverRevision, base: apiBaseURL, enabled: enabled())
    }

    // MARK: вход

    /// Спросить сервер, жив ли он: ворота входа встают только тогда (при запуске, на возврате в приложение, после офлайна).
    func checkServer() async {
        let probe = UUID()
        healthProbe = probe
        guard enabled(), !OfflineFlag.isOn, let base = apiBaseURL else {
            reachable = false
            healthError = nil
            healthChecked = false
            healthChecking = false
            return
        }
        healthChecking = true
        defer {
            if healthProbe == probe {
                healthChecking = false
            }
        }
        // Настройки адреса могут измениться даже без следующего checkServer().
        func acceptsResult() -> Bool {
            guard healthProbe == probe, !Task.isCancelled else { return false }
            guard enabled(), apiBaseURL == base, !OfflineFlag.isOn else {
                reachable = false
                healthError = nil
                return false
            }
            return true
        }
        do {
            try await APIClient(base: base, fetch: fetch).checkHealth()
            guard acceptsResult() else { return }
            reachable = true
            healthError = nil
            healthChecked = true
        } catch is CancellationError {
            // Отмена старой проверки, а не новый результат диагностики.
        } catch {
            guard acceptsResult() else { return }
            reachable = false
            healthError = error.localizedDescription
            healthChecked = true
            if (error as? APIError)?.routeFailure == true, let diagnostic {
                Task {
                    guard let report = await diagnostic.run(base: base), acceptsResult() else { return }
                    healthError = report.message
                }
            }
        }
    }

    func login(_ login: String, password: String) async throws {
        try await entering { api in try await api.login(login: login, password: password, device: deviceDescriptor) }
    }

    func register(_ login: String, password: String) async throws {
        if let problem = AccountValidation.loginProblem(login) ?? AccountValidation.passwordProblem(password) {
            throw APIError(status: 400, code: "invalid", message: problem)
        }
        // метка «создан здесь» — до запроса: иначе поток первого запуска выберет шаг раньше, чем придёт ответ
        let attempt = UUID()
        registration = attempt
        OnboardingStore.shared.markCreatedHere()
        do {
            try await entering { api in try await api.register(login: login, password: password, device: deviceDescriptor) }
        } catch {
            if registration == attempt {
                registration = nil
                OnboardingStore.shared.unmarkCreatedHere()
            }
            throw error
        }
    }

    /// Вход или регистрация: заблокированному сервер отвечает `account_banned` — запоминаем срок и причину для ворот.
    private func entering(_ work: (AccountAPI) async throws -> AuthResult) async throws {
        do {
            let client = try api()
            let result = try await guarded(endOnRefusal: false) { try await work(client) }
            signedIn(result, at: client.client.base)
        } catch let error as APIError where error.isBanned {
            banned = BanInfo(error)
            throw APIError(status: error.status, code: error.code, message: t("Учётная запись заблокирована"),
                           until: error.until, reason: error.reason)
        }
    }

    /// Быстрая ссылка для входа этого устройства: показать её (бот / QR), потом `waitForLink`.
    func createLoginLink() async throws -> AuthLink {
        let attempt = UUID()
        loginLink = (attempt, sessionStamp)
        var link = try await guarded(endOnRefusal: false) { try await api().createLink(device: deviceDescriptor) }
        guard loginLink?.id == attempt else { throw CancellationError() }
        link.localAttempt = attempt
        return link
    }

    /// Ждать, пока ссылку подтвердят в боте или на другом устройстве. Вернёт итог: `approved` — уже вошли.
    func waitForLink(_ link: AuthLink, now: @escaping () -> Date = Date.init) async throws -> AuthLinkPoll.Status {
        let stamp = sessionStamp
        func current() -> Bool {
            guard !Task.isCancelled, stamp == sessionStamp else { return false }
            guard let attempt = link.localAttempt else { return false }
            return loginLink?.id == attempt && loginLink?.stamp == stamp
        }
        if Int64(now().timeIntervalSince1970 * 1000) > link.expiresAt { return .expired }
        guard current() else { throw CancellationError() }
        let api = try api()
        while current() {
            if Int64(now().timeIntervalSince1970 * 1000) > link.expiresAt { return .expired }
            // Мобильная сеть теряет ответы: таймаут одного опроса не конец ожидания — пробуем снова, пока не истечёт ссылка
            guard let poll = try await lenient({
                try await guarded(endOnRefusal: false) { try await api.pollLink(link.code) }
            }) else {
                try await Task.sleep(for: pollInterval)
                continue
            }
            guard current() else { throw CancellationError() }
            switch poll.status {
            case .pending:
                try await Task.sleep(for: pollInterval)
            case .approved:
                guard let session = poll.session, let user = poll.user else {
                    throw APIError(status: 200, code: "bad_response", message: "Сервер ответил непонятно")
                }
                signedIn(AuthResult(session: session, user: user), at: api.client.base)
                return .approved
            case .rejected, .expired:
                return poll.status
            }
        }
        throw CancellationError()
    }

    /// Один опрос по ненадёжной сети: сбой сети (`network`), 429 и 5xx (сервер перезапускается) — `nil`, «повтори позже»;
    /// всё остальное (отказ сервера, 401, бан) — ошибка.
    private func lenient<T: Sendable>(_ work: () async throws -> T) async throws -> T? {
        do {
            return try await work()
        } catch let error as APIError where error.code == "network" || error.status == 429 || error.status >= 500 {
            return nil
        }
    }

    func logout() async {
        // сервер мог быть недоступен — локально выходим всё равно
        let stamp = sessionStamp
        try? await api().logout()
        if stamp == sessionStamp { signedOut() }
    }

    private func signedIn(_ result: AuthResult, at base: URL) {
        importModel.accountChanged() // новый вход, даже под тем же id
        if user?.id != result.user.id { discardDiagnostics() }
        devices = []
        pendingApproval = nil
        loginLink = nil
        registration = nil
        vault.save(result)
        listeningTokenPresence = readListeningTokenPresence()
        buildAccessSessionEpoch &+= 1
        bindSmartPlaylistScope(base: base, userID: result.user.id)
        banned = nil
        user = result.user
        DeepAccess.shared.sync(user) // другой аккаунт — тест Free выключается
        rememberBuildChannels(result.user.buildChannels)
        onAccountKey?(PlaybackSnapshotStore.accountKey(result.user.id))
        onSessionChange?(true)
        ListShareLive.shared.flushPending()
    }

    private func discardDiagnostics() {
        Journal.shared.clearActions()
        CrashReportCenter.shared.close()
    }

    /// Сессия закончилась (выход, 401, завершили с другого устройства).
    func signedOut() {
        importModel.accountChanged()
        discardDiagnostics()
        loginLink = nil
        registration = nil
        vault.clear()
        listeningTokenPresence = readListeningTokenPresence()
        buildAccessSessionEpoch &+= 1
        smartPlaylistScopeKey = nil
        user = nil
        DeepAccess.shared.sync(nil) // тест Free — только для вошедшего Dev
        rememberBuildChannels(nil)
        firstSync = nil
        OnboardingStore.shared.reset()
        devices = []
        pendingApproval = nil
        GroupsCache.clear()
        DMStore.shared.disconnect()
        ListShareLive.shared.clear()
        ShareLinkClient.clearCodes()
        // очередь в памяти и снимки на диске — не следующему пользователю; снимки стираем и без плеера (он мог не подняться),
        // но не на главном: замок хранилища может держать идущая запись
        if let onSignedOut {
            onSignedOut()
        } else {
            Task.detached(priority: .utility) { PlaybackSnapshotStore().clearAll() }
        }
        onSessionChange?(false)
        // `privacy.*` — копия настроек аккаунта: стираем после того, как `SyncService` забыл журнал (иначе удаление ушло бы
        // на сервер); после входа pull вернёт настоящие. Android: `PrivacyStore.clear` в `SonarApp`.
        for key in PrivacyKey.all { settings.remove(key) }
        for key in MixOptions.keys { settings.remove(key) }
    }

    /// Сервер сказал, что сессии больше нет: 401 — отозвана, 403 `account_banned` — аккаунт заблокирован (тогда ещё
    /// запоминаем срок и причину и останавливаем музыку). Зовут и `SyncService`.
    func sessionEnded(_ error: APIError) {
        if let ban = BanInfo(error) {
            banned = ban
            onBanned?()
        }
        signedOut()
    }

    /// 401 / 403 `account_banned` — сессии больше нет.
    private func guarded<T: Sendable>(endOnRefusal: Bool = true, _ work: () async throws -> T) async throws -> T {
        try Task.checkCancellation()
        let stamp = sessionStamp
        do {
            let result = try await work()
            guard stamp == sessionStamp, !Task.isCancelled else { throw CancellationError() }
            return result
        } catch where stamp != sessionStamp || Task.isCancelled {
            // Ни данные, ни отказ прежней сессии не относятся к новому входу.
            throw CancellationError()
        } catch let error as APIError where endOnRefusal && error.endsSession {
            sessionEnded(error)
            throw error
        }
    }

    // MARK: подтверждение чужого входа (BOT.md §3)

    /// `sonar://auth/<code>` открыт здесь: показать окно подтверждения (только если вошли).
    func handleAuthLink(_ code: String) {
        let code = code.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard enabled(), !code.isEmpty else { return }
        if signedIn {
            pendingApproval = code
        } else {
            message = "Войди в Sonar, чтобы подтвердить вход"
        }
    }

    func linkInfo(_ code: String) async throws -> AuthLinkInfo {
        try await guarded { try await api().linkInfo(code) }
    }

    func approve(_ code: String) async throws {
        try await guarded { try await api().approveLink(code) }
        pendingApproval = nil
    }

    func reject(_ code: String) async throws {
        try await guarded { try await api().rejectLink(code) }
        pendingApproval = nil
    }

    // MARK: профиль, безопасность

    func refreshMe() async throws {
        let request = try api()
        let me = try await guarded { try await request.me() }
        // Ответ старой сессии/адреса после переключения не меняет ни профиль, ни область списков.
        guard let token = request.client.token, token == vault.token, request.client.base == apiBaseURL else { return }
        let idChanged = user?.id != me.id
        if idChanged {
            importModel.accountChanged()
            buildAccessSessionEpoch &+= 1
        }
        listeningTokenPresence = true // authenticated /me confirmed the current vault token above
        user = me
        DeepAccess.shared.sync(me) // `/me` без `dev` или с неверной подписью — тест Free выключается
        vault.saveUser(me)
        rememberBuildChannels(me.buildChannels)
        bindSmartPlaylistScope(base: request.client.base, userID: me.id)
        // токен был, а профиль в связке пуст: ключ очереди оставался `local` до выхода — сообщаем, когда id определился или сменился
        if idChanged { onAccountKey?(PlaybackSnapshotStore.accountKey(me.id)) }
    }

    func changePassword(old: String?, new: String) async throws {
        if let problem = AccountValidation.passwordProblem(new) { throw APIError(status: 400, code: "invalid", message: problem) }
        try await guarded { try await api().changePassword(old: old, new: new) }
        if user?.hasPassword == false {
            user?.hasPassword = true
            if let user { vault.saveUser(user) }
        }
    }

    /// Привязать Telegram: ссылка в бота (открыть), затем ждать подтверждения. true — привязан.
    func linkTelegram(open: @MainActor (URL) -> Void) async throws -> Bool {
        let api = try api()
        let stamp = sessionStamp
        let start = try await guarded { try await api.startTelegramLink() }
        if let url = URL(string: start.link) { open(url) }
        while !Task.isCancelled && stamp == sessionStamp {
            if Int64(Date().timeIntervalSince1970 * 1000) > start.expiresAt { return false }
            guard let poll = try await lenient({ try await guarded { try await api.telegramPoll(start.requestId) } }) else {
                try await Task.sleep(for: pollInterval)
                continue
            }
            guard !Task.isCancelled, stamp == sessionStamp else { throw CancellationError() }
            switch poll.status {
            case .pending: try await Task.sleep(for: pollInterval)
            case .approved:
                try await refreshMe()
                return true
            case .rejected, .expired: return false
            }
        }
        throw CancellationError()
    }

    func unlinkTelegram() async throws {
        try await guarded { try await api().unlinkTelegram() }
        user?.telegram = nil
        if let user { vault.saveUser(user) }
    }

    // MARK: устройства

    func handoff(_ request: HandoffRequest) async throws -> HandoffReply {
        try await guarded {
            try await api().client.send("POST", "player/handoff", body: request, as: HandoffReply.self)
        }
    }

    func loadDevices() async throws {
        devices = DeviceRules.sorted(try await guarded { try await api().devices() })
    }

    func renameDevice(_ id: String, name: String) async throws {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        let updated = try await guarded { try await api().renameDevice(id, name: String(name.prefix(48))) }
        if let i = devices.firstIndex(where: { $0.id == id }) { devices[i] = updated }
    }

    /// Выйти на устройстве. Своё — это обычный выход.
    func revokeDevice(_ id: String) async throws {
        if devices.first(where: { $0.id == id })?.current == true {
            await logout()
            return
        }
        try await guarded { try await api().revokeDevice(id) }
        devices.removeAll { $0.id == id }
    }

    // MARK: ключ API (Интеграции)

    func apiKey() async throws -> ApiKeyInfo {
        try await guarded { try await api().apiKey() }
    }

    func newApiKey() async throws -> ApiKeyInfo {
        try await guarded { try await api().newApiKey() }
    }

    func deleteApiKey() async throws {
        try await guarded { try await api().deleteApiKey() }
    }

    // MARK: вебхуки (Интеграции)

    func webhooks() async throws -> JSONValue {
        try await guarded { try await api().webhooks() }
    }

    func addWebhook(url: String, events: [String]) async throws -> JSONValue {
        try await guarded { try await api().addWebhook(url: url, events: events) }
    }

    func deleteWebhook(_ id: String) async throws {
        try await guarded { try await api().deleteWebhook(id) }
    }

    func testWebhook(_ id: String) async throws -> JSONValue {
        try await guarded { try await api().testWebhook(id) }
    }

    /// При каждом запуске (если вошли): сообщить серверу версию Sonar, ОС и имя устройства.
    func reportLaunch() async {
        guard signedIn, enabled() else { return }
        do {
            let me = try await guarded { try await api().reportDevice(deviceDescriptor) }
            if let i = devices.firstIndex(where: { $0.id == me.id }) { devices[i] = me }
        } catch {
            // не вышло — сообщим при следующем запуске
        }
    }
}

/// `build_channels` последнего удачного /me в UserDefaults (docs/UPDATE_CHANNELS.md «Видимость каналов»).
/// Хранятся только известные имена каналов; ничего личного. nonisolated: UserDefaults потокобезопасен.
enum BuildChannelsCache {
    static let key = "sonar.update.build_channels"

    /// Только известные каналы, от старшего к младшему; ни одного — nil.
    nonisolated static func known(_ channels: [String]?) -> [String]? {
        guard let channels else { return nil }
        let known = UpdateFeed.channelOrder.filter { channels.contains($0) }
        return known.isEmpty ? nil : known
    }

    nonisolated static func load(_ defaults: UserDefaults) -> [String]? {
        known(defaults.array(forKey: key) as? [String])
    }

    nonisolated static func save(_ channels: [String]?, to defaults: UserDefaults) {
        if let known = known(channels) { defaults.set(known, forKey: key) } else { defaults.removeObject(forKey: key) }
    }
}
