import Foundation
import CryptoKit
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Ключи SoundCloud: client_id и необязательный OAuth-токен (без него играют только открытые треки).
struct SoundCloudCreds: Codable, Sendable, Equatable {
    var clientId: String
    var oauthToken: String?
}

/// Токен Яндекс Музыки `y0_…`.
struct YandexCreds: Codable, Sendable, Equatable {
    var token: String
}

/// Подключённый сервис: ключи и аккаунт.
struct StoredService<Creds: Codable & Sendable>: Codable, Sendable {
    var creds: Creds
    var account: ServiceAccount
}

/// Что нашлось по ссылке из строки поиска.
enum LinkItem: Sendable {
    case track(Track)
    case album(Album)
    case artist(Artist)
    case playlist(ServicePlaylist)
}

/// Общее ядро сервисов (порт `windows/src-tauri/src/services.rs`): ключи (Keychain), поиск, ссылки на
/// поток с кэшем, резервный сервис (`MusicCore+Fallback.swift`): трек не играет — тот же из другого,
/// трек SoundCloud → тот же на Яндексе ради FLAC / 320. Экраны и плеер ходят в сервисы
/// только через него. В сервисы ходит сам телефон, со своего IP (SPEC §9).
/// Android-порт: `android/app/src/main/java/com/folzy/sonar/core/providers/MusicCore.kt` (+ `SoundCloudSession.kt`, `Links.kt`; `myPlaylists` / `playlist(_ ref)` — `MusicCorePlaylists.kt`) — **менять в обоих местах**.
/// The UI can synchronously fence an import commit against a provider/account replacement.
private final class ServiceEpochBox: @unchecked Sendable {
    private let lock = NSLock()
    private var epoch = UUID()
    func value() -> UUID { lock.withLock { epoch } }
    func rotate() { lock.withLock { epoch = UUID() } }
}

actor MusicCore {
    /// «Все треки» исполнителей, открытых последними (IOS_COMPACT Э6).
    var artistTracksCache: [String: [ArtistTrack]] = [:]
    static let shared = MusicCore()

    /// Ссылки SoundCloud и Яндекса живут минуты — держим чуть меньше, при 403 берём заново.
    static let streamTTL: TimeInterval = 240

    private var soundCloud: StoredService<SoundCloudCreds>?
    /// Яндекс, сырой JSON SoundCloud, `withSoundCloud` — ещё и для резерва в `MusicCore+Fallback.swift` (не private).
    var yandex: StoredService<YandexCreds>?
    private nonisolated let yandexEpochBox = ServiceEpochBox()
    /// A pending verification cannot resurrect a disconnected account or overwrite a later login.
    private var yandexLoginAttempt = UUID()

    nonisolated func yandexSessionEpoch() -> UUID { yandexEpochBox.value() }

    private func resetYandexSession() {
        yandexEpochBox.rotate()
        editionLookup = YandexEditions.LookupCache()
        // Metadata and aliases are session-scoped, but never touch an active audio deck.
        artistTracksCache = artistTracksCache.filter { !$0.key.hasPrefix("yma:") }
        var staleAliases = Set<String>()
        for (ref, pairs) in aliases {
            for (provider, target) in pairs where ServiceRegistry.service(of: ref) == .ym || provider == .ym {
                if let target { staleAliases.insert(target) }
            }
        }
        aliases = aliases.filter { ServiceRegistry.service(of: $0.key) != .ym }
            .mapValues { $0.filter { $0.key != .ym } }
        aliasURLs = aliasURLs.filter { ServiceRegistry.service(of: $0.key) != .ym && !staleAliases.contains($0.key) }
        routed = routed.filter { ServiceRegistry.service(of: $0.key) != .ym && $0.value.service != .ym && $0.value.from != .ym }
    }

    /// Публичный client_id с soundcloud.com — когда своих ключей нет (поиск и открытые треки).
    private let guestIDs = SoundCloudPublicIDs()
    private let soundCloudSession: URLSession
    private var accountForegroundCheckAt: Date?
    private static let soundCloudPendingKey = "sonar.soundcloud.account_check_pending"
    private static let soundCloudStaleKey = "sonar.soundcloud.account_rejected"
    private static let soundCloudScopeKey = "sonar.soundcloud.account_health_scope"
    /// Local-only opaque binding to the exact saved credential; never expose or synchronize it.
    private static func healthScope(_ stored: StoredService<SoundCloudCreds>?) -> String? {
        guard let stored, let token = stored.creds.oauthToken, !token.isEmpty else { return nil }
        let bytes = Data(((stored.account.uid ?? "") + "|" + token).utf8)
        return Data(SHA256.hash(data: bytes)).base64EncodedString()
    }
    private func persistSoundCloudHealthScope() {
        let defaults = UserDefaults.standard
        let scope = Self.healthScope(soundCloud)
        if defaults.string(forKey: Self.soundCloudScopeKey) != scope {
            defaults.set(false, forKey: Self.soundCloudPendingKey)
            defaults.set(false, forKey: Self.soundCloudStaleKey)
            defaults.set(scope, forKey: Self.soundCloudScopeKey)
        }
    }
    private var soundCloudPending: Bool {
        get {
            guard let scope = Self.healthScope(soundCloud),
                  UserDefaults.standard.string(forKey: Self.soundCloudScopeKey) == scope else { return false }
            return UserDefaults.standard.bool(forKey: Self.soundCloudPendingKey)
        }
        set {
            persistSoundCloudHealthScope()
            UserDefaults.standard.set(newValue, forKey: Self.soundCloudPendingKey)
        }
    }
    private func clearSoundCloudPlaybackCaches() {
        soundCloudRaw.removeAll()
        streams = streams.filter { !$0.key.hasPrefix("sc:") }
        aliases.removeAll()
        routed.removeAll()
    }
    /// Тихий вход SoundCloud (скрытый WKWebView, `SoundCloudSilentLogin`) — ставит приложение, у ядра
    /// нет WebView. Прежний `oauth_token` → исход (`SoundCloudRepair.Silent`).
    private var soundCloudRelogin: (@Sendable (String?) async -> SoundCloudRepair.Silent)?
    /// Sonar на экране. Тихий вход пробуем всегда (в фоне музыка играет — процесс жив, раньше вход в фоне не
    /// пробовали вовсе, и SoundCloud на iPhone «отваливался» на заблокированном экране); но если в фоне он не
    /// вышел — «Войди заново» не показываем, а ждём, пока Sonar откроют.
    private var soundCloudReloginReady: (@Sendable () async -> Bool)?
    /// Тихий вход уже идёт — остальные 401 ждут его же, второе окно не открываем.
    private var soundCloudReloginTask: Task<SoundCloudRepair.Silent, Never>?
    /// Последний исход тихого входа: следующий 401 на том же токене в ближайшие `silentReuse` секунд берёт его же,
    /// а не открывает окно ещё на 20 с (как ПК `login::soundcloud_silent`).
    private var lastSilent: (at: Date, old: String?, outcome: SoundCloudRepair.Silent)?
    private static let silentReuse: TimeInterval = 30
    /// Починить не вышло — до нового входа плашку не повторяем и тихий вход не зовём.
    private var soundCloudStale = false
    private var soundCloudPendingWarning = false
    private enum RepairDecision: Sendable {
        case retry(SoundCloudCreds), profileValid, failure(any Error)
    }
    private nonisolated let soundCloudEpochBox = ServiceEpochBox()
    private var soundCloudEpoch: UUID { soundCloudEpochBox.value() }
    private var repairFlight = SoundCloudRepair.Flight<RepairDecision>()
    private var repairBackoff: (at: ContinuousClock.Instant, foreground: Bool, decision: RepairDecision)?

    private func resetSoundCloudSession() {
        soundCloudEpochBox.rotate()
        repairFlight = .init()
        repairBackoff = nil
        soundCloudReloginTask?.cancel()
        soundCloudReloginTask = nil
        lastSilent = nil
        soundCloudStale = false
        UserDefaults.standard.set(false, forKey: Self.soundCloudStaleKey)
        soundCloudPending = false
        soundCloudPendingWarning = false
        accountForegroundCheckAt = nil
        clearSoundCloudPlaybackCaches()
    }
    /// Сырой JSON треков SoundCloud — в нём варианты потока.
    var soundCloudRaw: [String: JSONValue] = [:]
    var streams: [String: (source: StreamSource, at: Date)] = [:]
    /// Резерв: найденные пары ref → (сервис → ref того же трека; nil — искали, нет), на сеанс.
    var aliases: [String: [ServiceID: String?]] = [:]
    var editionLookup = YandexEditions.LookupCache()
    /// Ссылки карточек замен из поиска: ref замены → https-адрес трека на её сервисе (для `played.url`).
    var aliasURLs: [String: String] = [:]
    /// Что сейчас играет вместо исходного трека (повтор и свежая ссылка берут ту же замену).
    var routed: [String: FallbackVia] = [:]
    /// `audio.fallback` и `audio.fallback_order`.
    var fallback = FallbackSettings()
    /// Трек SoundCloud играть с Яндекса, если там есть тот же (`audio.sc_via_yandex`).
    var soundCloudViaYandex = false
    /// Cookie YouTube Music: без него каталог и поток работают гостем, нужен для «Лайков» и плейлистов.
    private var youtube: StoredService<YouTubeCreds>?
    /// `visitorData` гостя YouTube на сеанс (без неё `player` чаще просит «подтверди, что ты не бот»).
    private var youTubeVisitor: String?
    #if DEBUG
    /// Проверка выбора источника на локальных ответах без обращения к хранилищу аккаунтов.
    init(testSoundCloud: SoundCloudCreds, session: URLSession, stale: Bool = false) {
        soundCloudSession = session
        soundCloud = StoredService(creds: testSoundCloud, account: ServiceAccount())
        soundCloudStale = stale
        fallback.order = [.ym]
    }
    #endif

    init() {
        soundCloudSession = .shared
        let stored: StoredService<SoundCloudCreds>? = ServiceVault.load(Service.soundcloud.info.key)
        soundCloud = stored
        let scope = Self.healthScope(stored)
        soundCloudStale = scope != nil && UserDefaults.standard.string(forKey: Self.soundCloudScopeKey) == scope &&
            UserDefaults.standard.bool(forKey: Self.soundCloudStaleKey)
        yandex = ServiceVault.load(Service.yandex.info.key)
        youtube = ServiceVault.load(Service.youtube.info.key)
    }

    // MARK: - Подключение

    struct Status: Sendable, Equatable {
        var soundCloud: ServiceAccount?
        var yandex: ServiceAccount?
        var youtube: ServiceAccount?
    }

    func status() -> Status {
        Status(soundCloud: soundCloud?.account, yandex: yandex?.account, youtube: youtube?.account)
    }

    /// Свои ключи для обмена с сервером (`CredentialSync`): имена полей — как в `GET /services/credentials`.
    func credentialSnapshot() -> [String: CredentialSync.Local] {
        var out: [String: CredentialSync.Local] = [:]
        func put(_ svc: String, _ raw: [String: String?], _ account: ServiceAccount) {
            let fields = CredentialSync.clean(raw)
            if !fields.isEmpty { out[svc] = CredentialSync.Local(fields: fields, name: account.name) }
        }
        if let s = soundCloud { put("soundcloud", ["client_id": s.creds.clientId, "oauth_token": s.creds.oauthToken], s.account) }
        if let s = yandex { put("yandex", ["token": s.creds.token], s.account) }
        if let s = youtube { put("youtube", ["cookie": s.creds.cookie], s.account) }
        return out
    }

    func configure(soundCloudViaYandex: Bool, fallback: FallbackSettings? = nil) {
        let fallback = fallback ?? self.fallback
        // замены выбраны по старым правилам — следующий трек решит заново
        if soundCloudViaYandex != self.soundCloudViaYandex || fallback != self.fallback { routed.removeAll() }
        self.soundCloudViaYandex = soundCloudViaYandex
        self.fallback = fallback
    }

    func connectSoundCloud(_ creds: SoundCloudCreds) async throws -> ServiceAccount {
        let creds = SoundCloudCreds(clientId: creds.clientId.trimmingCharacters(in: .whitespacesAndNewlines),
                                    oauthToken: creds.oauthToken?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty)
        guard creds.clientId.count >= 20 else { throw ServiceError(message: "client_id SoundCloud — строка из 32 символов") }
        let epoch = soundCloudEpoch
        let account = try await HTTP.$fresh.withValue(true) { try await SoundCloud(clientId: creds.clientId, oauthToken: creds.oauthToken).account() }
        guard epoch == soundCloudEpoch else { throw CancellationError() }
        guard creds.oauthToken?.isEmpty != false || account.uid?.isEmpty == false else {
            throw SoundCloudRepair.VerificationPending()
        }
        let stored = StoredService(creds: creds, account: account)
        ServiceVault.save("soundcloud", stored)
        soundCloud = stored
        resetSoundCloudSession()
        streams.removeAll()
        return account
    }

    /// Живой ли вход SoundCloud: профиль с починкой ключей (свежий client_id, тихий вход). false — только
    /// когда SoundCloud отверг вход; без токена, без сети и при прочих ошибках — true (не пугаем зря).
    func soundCloudSignedIn() async -> Bool {
        guard let stored = soundCloud, stored.creds.oauthToken?.isEmpty == false else { return true }
        let epoch = soundCloudEpoch
        do {
            let profile = try await HTTP.$fresh.withValue(true) { try await self.withSoundCloud { try await $0.account() } }
            guard epoch == soundCloudEpoch, let uid = profile.uid, !uid.isEmpty,
                  stored.account.uid == nil || stored.account.uid == uid else { return !soundCloudStale }
            soundCloudStale = false
            UserDefaults.standard.set(false, forKey: Self.soundCloudStaleKey)
            soundCloudPending = false
            if soundCloudPendingWarning {
                soundCloudPendingWarning = false
                NotificationCenter.default.post(name: .servicesChanged, object: nil)
            }
            repairBackoff = nil
            return true
        } catch { return !soundCloudStale }
    }

    func soundCloudNeedsLogin() -> Bool { soundCloudStale }
    func soundCloudShouldShowWarning() -> Bool { soundCloudStale || soundCloudPendingWarning }
    func soundCloudAccountRefreshPending() -> Bool { soundCloud?.creds.oauthToken?.isEmpty == false && soundCloudPending && !soundCloudStale }
    nonisolated func soundCloudSessionEpoch() -> UUID { soundCloudEpochBox.value() }
    /// A failed background account check is replayed on foreground independently of guest playback.
    func recheckSoundCloudOnForeground() async {
        guard !soundCloudStale, let stored = soundCloud,
              stored.creds.oauthToken?.isEmpty == false else { return }
        if !soundCloudPending, let last = accountForegroundCheckAt, Date().timeIntervalSince(last) < 300 { return }
        accountForegroundCheckAt = Date()
        let epoch = soundCloudEpoch
        let entry = repairFlight.join { await self.recoverSoundCloud(stored.creds, epoch: epoch) }
        _ = await entry.task.value
        repairFlight.finish(entry.id)
    }

    func setSoundCloudRelogin(_ hook: @escaping @Sendable (String?) async -> SoundCloudRepair.Silent,
                              ready: @escaping @Sendable () async -> Bool) {
        soundCloudRelogin = hook
        soundCloudReloginReady = ready
    }

    /// Токен входа SoundCloud, который сейчас сохранён (окно входа не берёт эту же устаревшую cookie).
    func soundCloudToken() -> String? { soundCloud?.creds.oauthToken }

    func connectYandex(token: String, syncedScope: CredentialSessionScope? = nil) async throws -> ServiceAccount {
        let token = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !token.isEmpty else { throw ServiceError(message: "Вставь токен Яндекс Музыки") }
        try Task.checkCancellation()
        guard syncedScope?.isCurrent() ?? true else { throw CancellationError() }
        let attempt = UUID()
        yandexLoginAttempt = attempt
        let account: ServiceAccount
        do {
            account = try await Yandex(token: token).account()
        } catch {
            guard !Task.isCancelled, yandexLoginAttempt == attempt, syncedScope?.isCurrent() ?? true else { throw CancellationError() }
            throw error
        }
        guard !Task.isCancelled, yandexLoginAttempt == attempt else { throw CancellationError() }
        let stored = StoredService(creds: YandexCreds(token: token), account: account)
        func install() {
            ServiceVault.save("yandex", stored)
            yandex = stored
            resetYandexSession()
            streams.removeAll()
        }
        if let syncedScope {
            guard syncedScope.commit({ install() }) else { throw CancellationError() }
        } else {
            install()
        }
        Task { @MainActor in NotificationCenter.default.post(name: .servicesChanged, object: nil) }
        return account
    }

    func disconnectSyncedYandex(_ scope: CredentialSessionScope) throws {
        try Task.checkCancellation()
        guard scope.commit({ disconnect(.yandex) }) else { throw CancellationError() }
    }

    /// Cookie music.youtube.com (из окна входа или вставленный) → проверка аккаунтом → Keychain.
    func connectYouTube(cookie: String) async throws -> ServiceAccount {
        let creds = YouTubeCreds(cookie: try YouTubeAuth.normalize(cookie))
        let account = try await YouTube(creds: creds).account()
        let stored = StoredService(creds: creds, account: account)
        ServiceVault.save(Service.youtube.info.key, stored)
        youtube = stored
        streams.removeAll()
        return account
    }

    func disconnect(_ service: Service) {
        switch service {
        case .soundcloud:
            soundCloud = nil
            resetSoundCloudSession()
        case .yandex:
            yandexLoginAttempt = UUID()
            yandex = nil
            resetYandexSession()
        case .youtube: youtube = nil
        }
        ServiceVault.delete(service.info.key)
        streams.removeAll()
        aliases.removeAll()
        routed.removeAll()
        if service == .yandex {
            Task { @MainActor in NotificationCenter.default.post(name: .servicesChanged, object: nil) }
        }
    }

    // MARK: - Клиенты

    private func publicSoundCloudClient(rejected: String? = nil) async throws -> SoundCloud {
        let id = try await guestIDs.resolve(fallback: soundCloud?.creds.clientId, rejected: rejected) {
            try await SoundCloud.publicClientId()
        }
        return SoundCloud(clientId: id, oauthToken: nil, session: soundCloudSession)
    }

    func withPublicSoundCloud<T: Sendable>(_ call: @Sendable (SoundCloud) async throws -> T) async throws -> T {
        let epoch = soundCloudEpoch
        func run(_ client: SoundCloud) async throws -> T {
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            let value = try await HTTP.$fresh.withValue(true) { try await call(client) }
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            return value
        }
        let client = try await publicSoundCloudClient()
        do { return try await run(client) }
        catch where Self.isAuthError(error) {
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            let refreshed = try await publicSoundCloudClient(rejected: client.clientId)
            guard refreshed.clientId != client.clientId else { throw error }
            return try await run(refreshed)
        }
    }

    /// Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои ключи —
    /// свежий client_id, тихий вход, иначе плашка «Войди заново» (`SoundCloudRepair`).
    func withSoundCloud<T: Sendable>(_ call: @Sendable (SoundCloud) async throws -> T) async throws -> T {
        let epoch = soundCloudEpoch, stored = soundCloud?.creds
        if soundCloudStale, stored?.oauthToken?.isEmpty == false {
            throw ServiceError(message: SoundCloudRepair.reloginMessage)
        }
        func run(_ client: SoundCloud) async throws -> T {
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            let value = try await call(client)
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            return value
        }
        func replayAfterAccountCheck(_ client: SoundCloud) async throws -> T {
            HTTP.playbackObserver?(.init(stage: "sc.auth.retry"))
            do {
                return try await HTTP.$fresh.withValue(true) { try await run(client) }
            } catch let scoped where Self.isAuthError(scoped) {
                guard epoch == soundCloudEpoch else { throw CancellationError() }
                HTTP.playbackObserver?(.init(stage: "sc.auth.resource_denied"))
                throw SoundCloudRepair.ResourceDenied(status: (scoped as? ServiceError)?.httpStatus ?? 403)
            }
        }
        guard let stored, stored.oauthToken?.isEmpty == false else {
            return try await withPublicSoundCloud(call)
        }
        let client = SoundCloud(clientId: stored.clientId, oauthToken: stored.oauthToken, session: soundCloudSession)
        do {
            return try await run(client)
        } catch let error where Self.isAuthError(error) {
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            if let current = soundCloud?.creds, current != stored {
                return try await replayAfterAccountCheck(SoundCloud(clientId: current.clientId, oauthToken: current.oauthToken, session: soundCloudSession))
            }
            // Only the account check is shared. Each waiter retries its own original operation.
            let entry = repairFlight.join { await self.recoverSoundCloud(stored, epoch: epoch) }
            let decision = await entry.task.value
            repairFlight.finish(entry.id)
            try Task.checkCancellation()
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            switch decision {
            case .retry(let creds):
                return try await replayAfterAccountCheck(SoundCloud(clientId: creds.clientId, oauthToken: creds.oauthToken, session: soundCloudSession))
            case .profileValid:
                // A one-off denial is not proof the track is private either. Replay this request exactly
                // once, outside withSoundCloud, with cache bypass. Tag it as scoped only if it rejects again.
                return try await replayAfterAccountCheck(client)
            case .failure(let reason):
                HTTP.playbackObserver?(.init(stage: "sc.auth.failed"))
                throw reason
            }
        }
    }

    private func recoverSoundCloud(_ failed: SoundCloudCreds, epoch: UUID) async -> RepairDecision {
        let ready = await soundCloudReloginReady?() ?? true
        guard soundCloudEpoch == epoch, let stored = soundCloud, stored.creds == failed else {
            return .failure(CancellationError())
        }
        // Real original requests always run first. Throttle only the separate repair, including when
        // the login window cannot run. A foreground transition can retry immediately.
        if let hold = repairBackoff, hold.foreground == ready, hold.at.duration(to: .now) < .seconds(30) {
            return hold.decision
        }
        func hold(_ decision: RepairDecision) -> RepairDecision {
            repairBackoff = (.now, ready, decision)
            return decision
        }
        if soundCloudStale { return .failure(ServiceError(message: SoundCloudRepair.reloginMessage)) }
        let verify: @Sendable (SoundCloudCreds) async throws -> Void = { creds in
            let account = try await HTTP.$fresh.withValue(true) {
                try await SoundCloud(clientId: creds.clientId, oauthToken: creds.oauthToken).account()
            }
            guard let uid = account.uid, !uid.isEmpty else { throw SoundCloudRepair.VerificationPending() }
            // Legacy unknown owner may validate the same credential, never import a different account token.
            guard stored.account.uid == uid ||
                  (stored.account.uid == nil && creds.oauthToken == failed.oauthToken) else {
                throw SoundCloudRepair.VerificationPending()
            }
        }
        // A private/blocked track or expired CDN URL does not establish an expired account.
        let refusal: any Error
        do {
            try await verify(failed)
            guard soundCloudEpoch == epoch, soundCloud?.creds == failed else { return .failure(CancellationError()) }
            soundCloudPending = false
            if soundCloudPendingWarning {
                soundCloudPendingWarning = false
                NotificationCenter.default.post(name: .servicesChanged, object: nil)
            }
            return hold(.profileValid)
        } catch {
            guard soundCloudEpoch == epoch, soundCloud?.creds == failed else { return .failure(CancellationError()) }
            guard Self.isAuthError(error) else { return hold(.failure(SoundCloudRepair.inconclusive(error))) }
            refusal = error
            soundCloudPending = true
            clearSoundCloudPlaybackCaches()
        }
        let out = await SoundCloudRepair.repair(
            old: failed, error: refusal, call: verify, freshId: { try await SoundCloud.publicClientId() },
            relogin: { ready ? await self.silentSoundCloudLogin($0) : .windowFailed },
            server: { try await Self.soundCloudFromServer() })
        let stillReady = await soundCloudReloginReady?() ?? true
        guard soundCloudEpoch == epoch, soundCloud?.creds == failed else { return .failure(CancellationError()) }
        for note in out.notes { CrashLog.note(note) }
        if let save = out.save {
            let updated = StoredService(creds: save.creds, account: stored.account)
            ServiceVault.save("soundcloud", updated)
            soundCloud = updated
            UserDefaults.standard.set(false, forKey: Self.soundCloudStaleKey)
            soundCloudPending = false
            if soundCloudPendingWarning {
                soundCloudPendingWarning = false
                NotificationCenter.default.post(name: .servicesChanged, object: nil)
            }
            repairBackoff = nil
            clearSoundCloudPlaybackCaches()
            CrashLog.note(save.fix.journal)
            return .retry(save.creds)
        }
        // The /me refusal and completed repair chain establish account rejection (not a track
        // denial). If the login window cannot run, persist the deferred check and replay on active.
        if !ready || !stillReady {
            CrashLog.note(SoundCloudRepair.journalDeferred)
            return hold(.failure(SoundCloudRepair.VerificationPending()))
        }
        if SoundCloudRepair.confirmedWindowFailure(out.notes) {
            // Account access was rejected, but the window didn't open. Make this actionable
            // without freezing the account into a permanent stale state.
            if !soundCloudPendingWarning {
                soundCloudPendingWarning = true
                NotificationCenter.default.post(name: SoundCloudRepair.reloginNeeded, object: nil)
            }
            return hold(.failure(SoundCloudRepair.VerificationPending()))
        }
        guard out.relogin else {
            if case .failure(let reason) = out.result { return hold(.failure(reason)) }
            return hold(.failure(SoundCloudRepair.VerificationPending()))
        }
        CrashLog.warn(SoundCloudRepair.journalRelogin)
        soundCloudStale = true
        UserDefaults.standard.set(true, forKey: Self.soundCloudStaleKey)
        clearSoundCloudPlaybackCaches()
        NotificationCenter.default.post(name: SoundCloudRepair.reloginNeeded, object: nil)
        return .failure(ServiceError(message: SoundCloudRepair.reloginMessage))
    }

    /// nil: no configured server/saved alternative. A failed request is unknown, not "none".
    static func soundCloudFromServer() async throws -> SoundCloudCreds? {
        let (base, token) = await MainActor.run { (AccountStore.shared.apiBaseURL, AccountStore.shared.sessionToken) }
        guard !OfflineFlag.isOn else { throw URLError(.notConnectedToInternet) }
        guard let base, let token else { return nil }
        let client = APIClient(base: base, token: token)
        let all = try await client.send("GET", "services/credentials", as: [String: CredentialSync.Fields].self)
        guard let fields = all["soundcloud"], let oauth = fields["oauth_token"], !oauth.isEmpty else { return nil }
        return SoundCloudCreds(clientId: fields["client_id"] ?? "", oauthToken: oauth)
    }

    /// Когда последний раз тихо освежали вход (UserDefaults, переживает перезапуск).
    private static let refreshedKey = "sonar.soundcloud.refreshed_at"

    /// Sonar открыли: если вход SoundCloud не освежали больше `maxAge`, тихо берём свежий `oauth_token`
    /// заранее — чтобы в фоне (экран заблокирован, играют треки) он не протух. Сайт отдал тот же токен —
    /// ничего не меняем. Ошибки молча: это профилактика, не починка.
    func refreshSoundCloudIfOld(maxAge: TimeInterval = 6 * 3600) async {
        if soundCloudPending { return }
        guard let stored = soundCloud, let old = stored.creds.oauthToken, !old.isEmpty, !soundCloudStale else { return }
        let epoch = soundCloudEpoch
        let last = UserDefaults.standard.double(forKey: Self.refreshedKey)
        guard Date().timeIntervalSince1970 - last > maxAge else { return }
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Self.refreshedKey)
        guard case .fresh(let token) = await silentSoundCloudLogin(old), !token.isEmpty, token != old,
              soundCloud?.creds.oauthToken == old else { return }
        let creds = SoundCloudCreds(clientId: stored.creds.clientId, oauthToken: token)
        // новый токен сохраняем, только если он рабочий
        guard let verified = try? await HTTP.$fresh.withValue(true, operation: {
            try await SoundCloud(clientId: creds.clientId, oauthToken: token).account()
        }), let uid = verified.uid, !uid.isEmpty, stored.account.uid == uid,
            epoch == soundCloudEpoch, soundCloud?.creds == stored.creds else { return }
        ServiceVault.save("soundcloud", StoredService(creds: creds, account: stored.account))
        soundCloud = StoredService(creds: creds, account: stored.account)
        soundCloudPending = false
        clearSoundCloudPlaybackCaches()
        CrashLog.note("SoundCloud: вход освежён заранее при открытии Sonar")
    }

    private func silentSoundCloudLogin(_ old: String?) async -> SoundCloudRepair.Silent {
        if let running = soundCloudReloginTask { return await running.value }
        if let last = lastSilent, last.old == old, Date().timeIntervalSince(last.at) < Self.silentReuse { return last.outcome }
        guard let hook = soundCloudRelogin else { return .windowFailed }
        let epoch = soundCloudEpoch
        let task = Task { await hook(old) }
        soundCloudReloginTask = task
        let outcome = await task.value
        guard epoch == soundCloudEpoch else { return .windowFailed }
        soundCloudReloginTask = nil
        lastSilent = (Date(), old, outcome)
        return outcome
    }

    func yandexClient() throws -> Yandex {
        guard let yandex else { throw ServiceError(message: "Яндекс Музыка не подключена — открой Профиль → Сервисы") }
        return Yandex(token: yandex.creds.token)
    }

    /// Metadata queries must belong to the same committed Yandex account even if an actor
    /// resumes after a simultaneous login/logout. Keep the existing playback path separate.
    func withYandexMetadata<T: Sendable>(_ call: @Sendable (Yandex) async throws -> T) async throws -> T {
        try Task.checkCancellation()
        guard !OfflineFlag.isOn else { throw CancellationError() }
        let epoch = yandexSessionEpoch()
        let client = try yandexClient()
        do {
            let value = try await call(client)
            guard !Task.isCancelled, !OfflineFlag.isOn, epoch == yandexSessionEpoch() else { throw CancellationError() }
            return value
        } catch {
            guard !Task.isCancelled, !OfflineFlag.isOn, epoch == yandexSessionEpoch() else { throw CancellationError() }
            throw error
        }
    }

    /// YouTube Music: с cookie, если подключён, иначе гостем.
    func youTubeClient() -> YouTube {
        YouTube(creds: youtube?.creds)
    }

    /// 401/403 — ключ не подошёл (публичный client_id SoundCloud время от времени меняется).
    static func isAuthError(_ error: Error) -> Bool {
        guard let provider = error as? ServiceError, provider.httpService == "SoundCloud" else { return false }
        return provider.httpStatus == 401 || provider.httpStatus == 403
    }

    /// Сырой JSON SoundCloud → модели; JSON запоминаем для потока.
    func keep(_ raw: [JSONValue]) -> [Track] {
        if soundCloudRaw.count > 5000 { soundCloudRaw.removeAll() }
        return raw.compactMap { json in
            guard let track = SoundCloud.parseTrack(json) else { return nil }
            soundCloudRaw[track.ref] = json
            return track
        }
    }

    // MARK: - Поиск

    func search(_ query: String, in service: Service, limit: Int = 30) async throws -> [Track] {
        switch service {
        case .soundcloud:
            let found = try await withPublicSoundCloud { try await $0.search(query, limit: limit) }
            return keep(found.map(\.json))
        case .yandex:
            return try await withYandexMetadata { try await $0.search(query, limit: limit) }
        case .youtube:
            return try await youTubeClient().search(query, limit: limit)
        }
    }

    func searchMore(_ query: String, in service: Service, limit: Int = 12) async throws -> SearchResults {
        let found = switch service {
        case .soundcloud: try await withPublicSoundCloud { try await $0.searchMore(query, limit: limit) }
        case .yandex: try await withYandexMetadata { try await $0.searchMore(query, limit: limit) }
        case .youtube: try await youTubeClient().searchMore(query, limit: limit)
        }
        return SearchResults(tracks: [], artists: found.artists, albums: found.albums, playlists: found.playlists)
    }

    /// Ссылка из строки поиска → что за ней.
    func resolveLink(_ text: String) async throws -> LinkItem {
        guard let link = ServiceLink.parse(text) else {
            throw ServiceError(message: "Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса")
        }
        switch link {
        case let .ref(ref):
            // как `resolve_link` на ПК: альбом, исполнитель и плейлист — любого сервиса, трек — Яндекса и Spotify
            let parts = ref.split(separator: ":", maxSplits: 1).map(String.init)
            switch parts[0] {
            case "ym":
                let rows = try await withYandexMetadata { try await $0.tracks([parts[1]]) }
                guard let track = rows.first(where: { $0.ref == ref }) else { throw ServiceError(message: "Яндекс Музыка: трек не найден") }
                return .track(track)
            case "sp":
                return .track(try await SpotifyCore.shared.track(parts[1]))
            case "yt":
                let name = ServiceRegistry.info(.yt).name
                throw ServiceError(message: "\(name): ссылки на отдельные треки пока не открываются — вставь ссылку на плейлист или альбом")
            case "ymalb", "spalb", "ytalb": return .album(try await album(ref).album)
            case "yma", "spa", "yta": return .artist(try await artist(ref).artist)
            default: return .playlist(try await playlist(ref).head)
            }
        case .apple:
            throw ServiceError(message: "Перенести можно только плейлист или альбом")
        case let .soundCloud(short):
            let url = try await expandedSoundCloud(short)
            let json = try await withPublicSoundCloud { try await $0.resolve(url) }
            let nothing = ServiceError(message: "SoundCloud: по ссылке ничего не нашлось")
            switch json["kind"].string {
            case "track":
                guard let track = keep([json]).first else { throw nothing }
                return .track(track)
            case "playlist":
                let isAlbum = ["album", "ep", "single", "compilation"].contains(json["set_type"].string ?? "") || json["is_album"].bool == true
                if isAlbum {
                    guard let album = SoundCloud.parseAlbum(json) else { throw nothing }
                    return .album(album)
                }
                guard let playlist = SoundCloud.parsePlaylist(json) else { throw nothing }
                return .playlist(playlist)
            case "user":
                guard let artist = SoundCloud.parseArtist(json) else { throw nothing }
                return .artist(artist)
            default:
                throw nothing
            }
        }
    }

    /// Короткая `on.soundcloud.com/<код>` → адрес страницы: `/resolve` на неё отвечает 404 (раньше это читалось как
    /// «удалено»). Тело страницы не качаем — хватает заголовков перехода. Остальные ссылки — как есть.
    private func expandedSoundCloud(_ url: String) async throws -> String {
        guard ServiceLink.isShortSoundCloud(url), let start = URL(string: url) else { return url }
        var request = URLRequest(url: start)
        request.setValue(HTTP.desktopAgent, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 15
        let session = URLSession(configuration: Net.configuration())
        defer { session.finishTasksAndInvalidate() }
        let (bytes, response) = try await session.bytes(for: request)
        bytes.task.cancel()
        guard let landed = response.url.flatMap({ ServiceLink.expandedSoundCloud($0.absoluteString) }) else {
            throw ServiceError(message: "SoundCloud: по ссылке ничего не нашлось")
        }
        return landed
    }

    /// Похожие на трек — для «Авто похожих» и волны.
    func similar(to ref: String, limit: Int = 20) async throws -> [Track] {
        let parts = ref.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return [] }
        switch parts[0] {
        case "sc": return keep(try await withPublicSoundCloud { try await $0.related(parts[1], limit: limit) })
        case "ym": return try await withYandexMetadata { try await $0.similar(parts[1]) }
        case "yt": return Array(try await youTubeClient().similar(parts[1]).prefix(limit))
        default: return []
        }
    }

    // MARK: - Страницы: исполнитель, альбом, плейлисты

    private static func split(_ ref: String) throws -> (kind: String, id: String) {
        let parts = ref.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2, !parts[1].isEmpty else { throw ServiceError(message: "Неверная ссылка \(ref)") }
        try rejectRetired(ref)
        return (parts[0], parts[1])
    }

    /// Убранный сервис (VK, 2026-11-25): старые ссылки разбираются, но не открываются — «нет на сервисе»,
    /// поэтому трек сыграет резервный сервис (как `retired` в `services.rs`).
    static func retiredError(_ ref: String) -> Unplayable? {
        guard let id = ServiceRegistry.service(of: ref), ServiceRegistry.retired.contains(id) else { return nil }
        return Unplayable(reason: .unavailable, message: "\(ServiceRegistry.info(id).name) убрана из Sonar")
    }

    private static func rejectRetired(_ ref: String) throws {
        if let gone = retiredError(ref) { throw gone }
    }

    /// One metadata lookup, never playback, discography, or a name search.
    func profileArtistHeader(_ ref: String) async throws -> String? {
        guard !OfflineFlag.isOn else { return nil }
        let (kind, id) = try Self.split(ref)
        let artist: Artist?
        switch kind {
        case "sca":
            let raw = try await withPublicSoundCloud { try await $0.user(id) }
            artist = SoundCloud.parseArtist(raw)
        case "yma": artist = try await withYandexMetadata { try await $0.artist(id).artist } // one brief-info response
        default: return nil
        }
        guard artist?.ref == ref else { return nil }
        return artist?.avatarURL
    }

    /// Страница исполнителя (`sca:` / `yma:` / `yta:` / `spa:`): шапка, популярные треки, альбомы и синглы.
    func artist(_ ref: String) async throws -> (artist: Artist, tracks: [Track], albums: [Album]) {
        let (kind, id) = try Self.split(ref)
        switch kind {
        case "sca":
            let (user, top, albums) = try await withPublicSoundCloud { client in
                async let user = client.user(id)
                async let top = try? client.topTracks(id, limit: 10)
                async let albums = try? client.userAlbums(id)
                return (try await user, await top ?? [], await albums ?? [])
            }
            guard let artist = SoundCloud.parseArtist(user) else { throw ServiceError(message: "SoundCloud: исполнитель не найден") }
            return (artist, keep(top), albums)
        case "yma":
            let page = try await withYandexMetadata { try await $0.artist(id) }
            return (page.artist, page.top, page.albums)
        case "yta":
            let page = try await youTubeClient().artist(id)
            return (page.artist, page.top, page.albums)
        case "spa":
            return try await SpotifyCore.shared.artist(id)
        default:
            throw ServiceError(message: "Неизвестный исполнитель \(ref)")
        }
    }

    /// Альбом или релиз (`scalb:` / `ymalb:` / `ytalb:` / `spalb:`) с треками.
    func album(_ ref: String) async throws -> (album: Album, tracks: [Track]) {
        let (kind, id) = try Self.split(ref)
        switch kind {
        case "scalb":
            let epoch = soundCloudEpoch
            let (head, raw): (head: JSONValue, tracks: [JSONValue])
            do { (head, raw) = try await withPublicSoundCloud { try await $0.playlist(id) } }
            catch {
                guard epoch == soundCloudEpoch else { throw CancellationError() }
                guard !soundCloudStale, !soundCloudPending, soundCloud?.creds.oauthToken?.isEmpty == false,
                      SoundCloudRepair.mayTryPersonalPlayback(after: error) else { throw error }
                (head, raw) = try await withSoundCloud { try await $0.playlist(id) }
            }
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            guard head["id"].idString == id, let album = SoundCloud.parseAlbum(head) else { throw ServiceError(message: "SoundCloud: альбом не найден") }
            return (album, keep(raw))
        case "ymalb":
            return try await withYandexMetadata { try await $0.album(id) }
        case "ytalb":
            return try await youTubeClient().album(id)
        case "spalb":
            return try await SpotifyCore.shared.album(id)
        default:
            throw ServiceError(message: "Неизвестный альбом \(ref)")
        }
    }

    /// Популярные треки исполнителя — «знакомое» для волны и «Для вас».
    func artistTop(_ ref: String, limit: Int) async throws -> [Track] {
        let (kind, id) = try Self.split(ref)
        switch kind {
        case "sca": return keep(try await withPublicSoundCloud { try await $0.topTracks(id, limit: limit) })
        case "yma": return try await withYandexMetadata { Array(try await $0.artist(id).top.prefix(limit)) }
        case "yta": return Array(try await youTubeClient().artist(id).top.prefix(limit))
        case "spa": return Array(try await SpotifyCore.shared.artist(id).tracks.prefix(limit))
        default: throw ServiceError(message: "Неизвестный исполнитель \(ref)")
        }
    }

    /// Репосты исполнителя — есть только у SoundCloud, у остальных сервисов пусто.
    func artistReposts(_ ref: String, limit: Int) async throws -> [Track] {
        let (kind, id) = try Self.split(ref)
        guard kind == "sca" else { return [] }
        return keep(try await withPublicSoundCloud { try await $0.userReposts(id, limit: limit) })
    }

    /// Альбомы и синглы исполнителя — для «Релизов».
    func artistAlbums(_ ref: String) async throws -> [Album] {
        let (kind, id) = try Self.split(ref)
        switch kind {
        case "sca": return try await withPublicSoundCloud { try await $0.userAlbums(id) }
        case "yma": return try await withYandexMetadata { try await $0.artist(id).albums }
        case "yta": return try await youTubeClient().artist(id).albums
        case "spa": return try await SpotifyCore.shared.artistAlbums(id)
        default: throw ServiceError(message: "Неизвестный исполнитель \(ref)")
        }
    }

    /// Новинки Яндекса; не подключён — пусто.
    func newReleases(limit: Int) async throws -> [Album] {
        guard yandex != nil else { return [] }
        return try await withYandexMetadata { try await $0.newReleases(limit: limit) }
    }

    var hasYandex: Bool { yandex != nil }

    /// Первая страница «Лайков» для стартового выбора; не читаем всю медиатеку.
    func starterLikes(_ service: ServiceID, limit: Int = 20) async throws -> [Track] {
        switch service {
        case .sc:
            guard let soundCloud, soundCloud.creds.oauthToken?.isEmpty == false, let uid = soundCloud.account.uid else { return [] }
            let raw = try await withSoundCloud { try await $0.userLikesFirst(uid, limit: limit) }
            return keep(raw.filter { track in
                let uploader = track["user"]["username"].string?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
                let credit = track["publisher_metadata"]["artist"].string?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
                return !uploader.isEmpty && (credit.isEmpty || credit == uploader)
            })
        case .ym:
            guard let yandex, let uid = yandex.account.uid else { return [] }
            return try await withYandexMetadata { try await $0.likes(uid: uid, max: limit) }
        case .yt:
            guard let youtube else { return [] }
            return try await YouTube(creds: youtube.creds).likesFirst(limit: limit)
        case .sp:
            return try await SpotifyCore.shared.likesFirst(limit: limit)
        default:
            return []
        }
    }

    /// Лайков сервиса в плейлисте «Лайки» — не больше.
    static let maxServiceLikes = 2000

    /// Свои плейлисты подключённых сервисов для Медиатеки: сначала SoundCloud (первым — «Лайки
    /// SoundCloud», нужен OAuth-токен), потом Яндекс («Мне нравится» первым), потом YouTube Music
    /// («Лайки YouTube Music» первыми, нужен вход), Spotify («Любимые треки» первыми) — последним. Ошибка одного сервиса не мешает другому.
    struct ServicePlaylistsSnapshot: Sendable {
        let playlists: [ServicePlaylist]
        let failures: [ServiceID: String]
    }

    func myPlaylists() async -> [ServicePlaylist] { await myPlaylistsSnapshot().playlists }

    func myPlaylistsSnapshot() async -> ServicePlaylistsSnapshot {
        var out: [ServicePlaylist] = []
        var failures: [ServiceID: String] = [:]
        if let soundCloud, soundCloud.creds.oauthToken?.isEmpty == false, let uid = soundCloud.account.uid {
            do {
                let lists = try await withSoundCloud { try await $0.userPlaylists(uid) }
                out.append(ServicePlaylist(ref: "scpl:likes", title: "Лайки SoundCloud", owner: soundCloud.account.name ?? "", coverURL: nil, trackCount: 0))
                out += lists
            } catch {
                failures[.sc] = "SoundCloud: обновление библиотеки приостановлено"
            }
        }
        var yandexSnapshotEpoch: UUID?
        if let yandex, let uid = yandex.account.uid {
            yandexSnapshotEpoch = yandexSessionEpoch()
            out.append(ServicePlaylist(ref: "ympl:likes", title: "Мне нравится", owner: yandex.account.name ?? "", coverURL: nil, trackCount: 0))
            // «Мне нравится» в Яндексе — kind 3, он уже есть строкой выше
            let lists = (try? await withYandexMetadata { try await $0.userPlaylists(uid) }) ?? []
            // «Мне нравится» бывает и под другим kind — второй раз не показываем
            out += lists.filter { !$0.ref.hasSuffix(":3") && $0.title != "Мне нравится" }
        }
        if let youtube {
            out.append(ServicePlaylist(ref: Self.youTubeLikesRef, title: YouTube.likesTitle, owner: youtube.account.name ?? "", coverURL: nil, trackCount: 0))
            out += (try? await YouTube(creds: youtube.creds).libraryPlaylists()) ?? []
        }
        let spotify = await SpotifyCore.shared.playlists()
        if let yandexSnapshotEpoch, yandexSnapshotEpoch != yandexSessionEpoch() {
            out.removeAll { ServiceRegistry.service(of: $0.ref) == .ym }
        }
        return ServicePlaylistsSnapshot(playlists: out + spotify, failures: failures)
    }

    /// «Лайки YouTube Music» («Понравившиеся», нужен вход).
    static let youTubeLikesRef = "ytpl:\(YouTube.likesID)"
    /// Обычный плейлист YouTube Music — не больше стольких треков.
    static let maxYouTubePlaylist = 1000

    /// Плейлист сервиса с треками: `scpl:<id>`, `scpl:likes`, `ympl:<uid>:<kind>`, `ympl:likes`,
    /// `ytpl:<id>`, `ytpl:likes`, `sppl:<id>`, `sppl:likes`.
    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track]) {
        let (kind, id) = try Self.split(ref)
        switch (kind, id) {
        case ("scpl", "likes"):
            guard let soundCloud, soundCloud.creds.oauthToken?.isEmpty == false, let uid = soundCloud.account.uid else {
                throw ServiceError(message: "Для лайков SoundCloud нужен OAuth-токен — Профиль → Сервисы")
            }
            // через withSoundCloud: на 401 — свежий client_id и тихий вход, а не голая ошибка
            let tracks = keep(try await withSoundCloud { try await $0.userLikes(uid, max: Self.maxServiceLikes) })
            return (ServicePlaylist(ref: ref, title: "Лайки SoundCloud", owner: soundCloud.account.name ?? "",
                                    coverURL: tracks.first?.coverURL, trackCount: tracks.count), tracks)
        case ("scpl", _):
            let epoch = soundCloudEpoch
            let (head, raw): (head: JSONValue, tracks: [JSONValue])
            do { (head, raw) = try await withPublicSoundCloud { try await $0.playlist(id) } }
            catch {
                guard epoch == soundCloudEpoch else { throw CancellationError() }
                guard !soundCloudStale, !soundCloudPending, soundCloud?.creds.oauthToken?.isEmpty == false,
                      SoundCloudRepair.mayTryPersonalPlayback(after: error) else { throw error }
                (head, raw) = try await withSoundCloud { try await $0.playlist(id) }
            }
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            guard head["id"].idString == id, let playlist = SoundCloud.parsePlaylist(head) else { throw ServiceError(message: "SoundCloud: плейлист не найден") }
            return (playlist, keep(raw))
        case ("ympl", "likes"):
            guard let yandex, let uid = yandex.account.uid else { throw ServiceError(message: "Яндекс Музыка не подключена — открой Профиль → Сервисы") }
            let tracks = try await withYandexMetadata { try await $0.likes(uid: uid, max: Self.maxServiceLikes) }
            return (ServicePlaylist(ref: ref, title: "Мне нравится", owner: yandex.account.name ?? "",
                                    coverURL: tracks.first?.coverURL, trackCount: tracks.count), tracks)
        case ("ympl", _):
            let ids = id.split(separator: ":").map(String.init)
            guard ids.count == 2 else { throw ServiceError(message: "Неверная ссылка на плейлист") }
            return try await withYandexMetadata { try await $0.playlist(uid: ids[0], kind: ids[1]) }
        case ("ytpl", YouTube.likesID):
            guard let youtube else { throw ServiceError(message: "YouTube Music не подключён — открой Профиль → Сервисы") }
            var (head, tracks) = try await YouTube(creds: youtube.creds).playlist(id, max: Self.maxServiceLikes)
            head.owner = youtube.account.name ?? ""
            if head.coverURL == nil { head.coverURL = tracks.first?.coverURL }
            return (head, tracks)
        case ("ytpl", _):
            let page = try await youTubeClient().playlist(id, max: Self.maxYouTubePlaylist)
            return (page.playlist, page.tracks)
        case ("sppl", _):
            return try await SpotifyCore.shared.playlist(id, max: Self.maxServiceLikes)
        default:
            throw ServiceError(message: "Неизвестный плейлист \(ref)")
        }
    }

    // MARK: - Скачивание

    /// Откуда скачать трек файлом. Яндекс — mp3 / FLAC как для плеера. SoundCloud: Яндекс-двойник (если
    /// включено «SoundCloud в качестве Яндекса»), иначе прямой mp3 SoundCloud, иначе HLS склейкой
    /// (`CoreDownloadFetcher.fetchHLS`), иначе двойник всё равно; ничего — «Этот трек нельзя скачать».
    func downloadSource(_ ref: String) async throws -> DownloadSource {
        let (kind, id) = try Self.split(ref)
        let cannot = ServiceError(message: "Этот трек нельзя скачать")
        switch kind {
        case "sp":
            throw Unplayable(reason: .premium, message: Spotify.needsFallback)
        case "ym":
            let epoch = yandexSessionEpoch()
            let resolved: StreamSource
            do { resolved = try await yandexClient().stream(id) }
            catch {
                guard !Task.isCancelled, epoch == yandexSessionEpoch() else { throw CancellationError() }
                throw error
            }
            guard !Task.isCancelled, epoch == yandexSessionEpoch() else { throw CancellationError() }
            guard let source = DownloadSource.from(resolved) else { throw cannot }
            return source
        case "yt":
            // свежая ссылка googlevideo, качается кусками (`CoreDownloadFetcher.fetch` → `GVideo`); менять в обоих местах
            // (Android `MusicCoreDownload.kt`). Автоскачивание лайков YouTube не трогает (`LikedAutoDownload.canDownload`).
            guard let source = DownloadSource.from(try await youTubeStream(id, fresh: true)) else { throw cannot }
            return source
        case "sc":
            if soundCloudViaYandex, let source = await twinDownload(ref, id: id) { return source }
            if let source = try await withSoundCloud({ client -> DownloadSource? in
                let json = try await HTTP.$fresh.withValue(true) { try await client.trackJSON(id) }
                if let progressive = SoundCloud.pickProgressive(json) {
                    do {
                        if let source = DownloadSource.from(try await client.stream(json, transcoding: progressive)) { return source }
                    } catch where !Self.isAuthError(error) {
                        let again = try await HTTP.$fresh.withValue(true) { try await client.trackJSON(id) }
                        if let transcoding = SoundCloud.pickProgressive(again) {
                            do {
                                if let source = DownloadSource.from(try await client.stream(again, transcoding: transcoding)) { return source }
                            } catch where !Self.isAuthError(error) { }
                        }
                    }
                }
                guard let transcoding = SoundCloud.pickTranscoding(json),
                      transcoding["format"]["protocol"].string == "hls", transcoding["snipped"].bool != true else { return nil }
                do {
                    guard case let .hls(url, quality) = try await client.stream(json, transcoding: transcoding) else { return nil }
                    let mpeg = transcoding["format"]["mime_type"].string == "audio/mpeg"
                    return DownloadSource(url: url, fileExtension: mpeg ? "mp3" : "m4a", quality: quality, isHLS: true)
                } catch where !Self.isAuthError(error) { return nil }
            }) { return source }
            if !soundCloudViaYandex, let source = await twinDownload(ref, id: id) { return source }
            throw cannot
        default:
            throw ServiceError(message: "Неизвестный источник в \(ref)")
        }
    }

    /// Тот же трек на Яндексе файлом (сверка и память пар — общие с резервом).
    private func twinDownload(_ ref: String, id: String) async -> DownloadSource? {
        let epoch = yandexSessionEpoch()
        guard !Task.isCancelled, yandex != nil, let wanted = await fallbackMatch(ref: ref, meta: nil),
              epoch == yandexSessionEpoch(),
              let alias = await aliasRef(ref, wanted: wanted, in: .ym, expectedYandexEpoch: epoch),
              epoch == yandexSessionEpoch(), let stream = try? await stream(alias),
              !Task.isCancelled, epoch == yandexSessionEpoch() else { return nil }
        return DownloadSource.from(stream)
    }

    // MARK: - Поток

    /// Свой поток трека `sc:123` / `ym:456` / `yt:<videoId>` — без резерва (его даёт
    /// `playable`). fresh — не брать из кэша (ссылка протухла). safe — запасной путь, если поток не открылся:
    /// без FLAC (Яндекс — MP3), YouTube — с новой visitorData. Не играет — `Unplayable` с причиной.
    func stream(_ ref: String, fresh: Bool = false, safe: Bool = false) async throws -> StreamSource {
        try Task.checkCancellation()
        // Spotify на iPhone не играет — трек сыграет резервный сервис
        if ServiceRegistry.service(of: ref) == .sp { throw Unplayable(reason: .premium, message: Spotify.needsFallback) }
        try Self.rejectRetired(ref)
        let yandexEpoch = ServiceRegistry.service(of: ref) == .ym ? yandexSessionEpoch() : nil
        if yandexEpoch != nil, yandex == nil { _ = try yandexClient() } // reject cached URL after disconnect
        if safe {
            let parts = ref.split(separator: ":", maxSplits: 1).map(String.init)
            guard parts.count == 2 else { throw ServiceError(message: "Неверный трек \(ref)") }
            let source = switch parts[0] {
            case "ym": try await yandexResolvedStream(parts[1], allowLossless: false)
            case "yt": try await youTubeStream(parts[1], fresh: true)
            default: try await soundCloudStream(ref, id: parts[1], fresh: true)
            }
            try Task.checkCancellation()
            if let yandexEpoch, yandexEpoch != yandexSessionEpoch() { throw CancellationError() }
            if !ref.hasPrefix("sc:") { streams[ref] = (source, Date()) }
            return source
        }
        if !fresh, !ref.hasPrefix("sc:"), let cached = streams[ref], Date().timeIntervalSince(cached.at) < Self.streamTTL {
            return cached.source
        }
        let parts = ref.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { throw ServiceError(message: "Неверный трек \(ref)") }
        let source: StreamSource
        switch parts[0] {
        case "sc":
            source = try await soundCloudStream(ref, id: parts[1], fresh: fresh)
        case "ym":
            source = try await yandexResolvedStream(parts[1])
        case "yt":
            source = try await youTubeStream(parts[1], fresh: fresh)
        default:
            throw ServiceError(message: "Неизвестный источник в \(ref)")
        }
        try Task.checkCancellation()
        if let yandexEpoch, yandexEpoch != yandexSessionEpoch() { throw CancellationError() }
        if !ref.hasPrefix("sc:") { streams[ref] = (source, Date()) }
        return source
    }

    /// A delayed provider error belongs to the old session just as a successful handle does.
    /// Do not turn that error into a new account's retry.
    private func yandexResolvedStream(_ id: String, allowLossless: Bool = true) async throws -> StreamSource {
        let epoch = yandexSessionEpoch()
        let client = try yandexClient()
        do {
            let source = try await client.stream(id, allowLossless: allowLossless)
            guard !Task.isCancelled, epoch == yandexSessionEpoch() else { throw CancellationError() }
            return source
        } catch {
            guard !Task.isCancelled, epoch == yandexSessionEpoch() else { throw CancellationError() }
            throw error
        }
    }

    /// Поток SoundCloud. Только отрывок (`policy: SNIP`, обрезанный вариант) — `Unplayable` с превью:
    /// резерв найдёт полный трек, а нет — сыграет отрывок.
    private func soundCloudStream(_ ref: String, id: String, fresh: Bool) async throws -> StreamSource {
        let epoch = soundCloudEpoch
        // Guest resolution never reads account-derived raw track JSON, authorizations or stream URLs.
        do {
            let played = try await withPublicSoundCloud { try await $0.publicPlayback(id) }
            return try played.fullSource()
        } catch {
            // Access-restricted tracks retain the existing authenticated route only if the
            // user actually has a connected, non-rejected account. No guest denial is bypassed.
            try Task.checkCancellation()
            guard epoch == soundCloudEpoch else { throw CancellationError() }
            guard !soundCloudStale, !soundCloudPending, soundCloud?.creds.oauthToken?.isEmpty == false,
                  SoundCloudRepair.mayTryPersonalPlayback(after: error) else { throw error }
            let guestError = error
            do {
                HTTP.playbackObserver?(.init(stage: "sc.track.account", endpoint: "tracks", service: "sc"))
                let played = try await withSoundCloud { try await $0.accountPlayback(id) }
                try Task.checkCancellation()
                guard epoch == soundCloudEpoch else { throw CancellationError() }
                return try played.fullSource()
            } catch {
                // A failed personal path cannot invalidate an already authorized public preview.
                guard epoch == soundCloudEpoch else { throw CancellationError() }
                try Task.checkCancellation()
                if let preview = guestError as? Unplayable, preview.reason == .preview, preview.preview != nil {
                    throw guestError
                }
                if error is SoundCloudRepair.VerificationPending || soundCloudStale || soundCloudPending {
                    throw guestError
                }
                throw error
            }
        }
    }

    /// Поток YouTube Music берётся гостем (клиент VISIONOS cookie не принимает). Не открылся — ещё
    /// раз с новой visitorData; вторая ошибка уходит наверх с причиной от YouTube.
    private func youTubeStream(_ videoID: String, fresh: Bool) async throws -> StreamSource {
        let guest = YouTube(creds: nil)
        do {
            return try await guest.stream(videoID, visitor: try await youTubeVisitor(fresh: fresh))
        } catch where !fresh && !Task.isCancelled {
            return try await guest.stream(videoID, visitor: try await youTubeVisitor(fresh: true))
        }
    }

    private func youTubeVisitor(fresh: Bool) async throws -> String {
        if !fresh, let youTubeVisitor { return youTubeVisitor }
        let visitor = try await YouTube.visitorData()
        try Task.checkCancellation()
        youTubeVisitor = visitor
        return visitor
    }
}

/// Ключи сервисов в Keychain — одним JSON на сервис.
enum ServiceVault {
    private static let keychainService = "SonarServices"

    static func load<C: Codable & Sendable>(_ account: String) -> StoredService<C>? {
        guard let data = Keychain.data(service: keychainService, account: account) else { return nil }
        return try? JSONDecoder().decode(StoredService<C>.self, from: data)
    }

    static func save<C: Codable & Sendable>(_ account: String, _ value: StoredService<C>) {
        guard let data = try? JSONEncoder().encode(value) else { return }
        Keychain.set(String(decoding: data, as: UTF8.self), service: keychainService, account: account)
    }

    /// Запись есть, даже если сейчас не читается (телефон ещё не разблокировали после перезагрузки).
    static func has(_ account: String) -> Bool {
        Keychain.has(service: keychainService, account: account)
    }

    static func delete(_ account: String) {
        Keychain.set(nil, service: keychainService, account: account)
    }
}

// MARK: - Исполнитель: все треки и похожие (IOS_COMPACT Э6)

extension MusicCore {
    /// Сколько треков исполнителя тянем для «Все треки» — как ПК (`services.rs` `MAX`).
    static let artistTracksMax = 1000

    /// Есть ли у сервиса полный список треков исполнителя («Все треки · N»): SoundCloud и Яндекс.
    nonisolated static func hasAllTracks(_ ref: String) -> Bool {
        ref.hasPrefix("sca:") || ref.hasPrefix("yma:")
    }

    /// Все треки исполнителя (до 1000), сначала самые прослушиваемые — порт `artist_tracks` ПК (SoundCloud, Яндекс).
    /// Последние несколько — в памяти: страница исполнителя и «Все треки» не качают одно и то же дважды.
    /// `fresh` — «потянуть вниз» (COMMUNITY Э9): мимо памяти и `URLCache`, результат заменяет запомненный.
    func artistTracks(_ ref: String, fresh: Bool = false) async throws -> [ArtistTrack] {
        if fresh { return try await HTTP.$fresh.withValue(true) { try await artistTracks(ref, cached: false) } }
        return try await artistTracks(ref, cached: true)
    }

    private func artistTracks(_ ref: String, cached useCache: Bool) async throws -> [ArtistTrack] {
        if useCache, let cached = artistTracksCache[ref] { return cached }
        let (kind, id) = try Self.split(ref)
        let list: [ArtistTrack]
        let yandexEpoch = kind == "yma" ? yandexSessionEpoch() : nil
        switch kind {
        case "sca":
            let raw = try await withPublicSoundCloud { try await $0.allUserTracks(id, max: Self.artistTracksMax) }
            // в `soundCloudRaw` не складываем: тысяча сырых ответов вытеснила бы JSON треков очереди
            list = ArtistTrackSort.popular.apply(raw.compactMap { json in
                SoundCloud.parseTrack(json).map { ArtistTrack(track: $0, released: SoundCloud.releaseDate(json)) }
            })
        case "yma":
            list = try await withYandexMetadata { try await $0.artistTracks(id, max: Self.artistTracksMax) }
        default:
            list = try await artist(ref).tracks.map { ArtistTrack(track: $0, released: nil) }
        }
        if let yandexEpoch, yandexEpoch != yandexSessionEpoch() { throw CancellationError() }
        if artistTracksCache.count >= 4 { artistTracksCache.removeAll() }
        artistTracksCache[ref] = list
        return list
    }

    /// Похожие исполнители от сервиса: Яндекс — `/artists/{id}/similar`, SoundCloud — `relatedartists`; у остальных — нет.
    func similarArtists(_ ref: String) async -> [Artist] {
        guard let (kind, id) = try? Self.split(ref) else { return [] }
        switch kind {
        case "sca": return (try? await withPublicSoundCloud { try await $0.relatedArtists(id) }) ?? []
        case "yma": return (try? await withYandexMetadata { try await $0.similarArtists(id) }) ?? []
        default: return []
        }
    }
}
