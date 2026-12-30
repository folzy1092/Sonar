import XCTest
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import Sonar

/// Сервер для тестов аккаунта: ответы по «МЕТОД путь», запросы записываются.
final class FakeAPI: @unchecked Sendable {
    private let lock = NSLock()
    private var routes: [String: [(Int, String)]] = [:]
    private(set) var requests: [URLRequest] = []

    /// Ответ на запрос; несколько — по очереди (последний повторяется).
    func on(_ route: String, _ status: Int = 200, _ body: String) {
        lock.lock()
        routes[route, default: []].append((status, body))
        lock.unlock()
    }

    var fetch: APIClient.Fetch {
        { [self] request in handle(request) }
    }

    private func handle(_ request: URLRequest) -> (Data, Int) {
        do {
            lock.lock()
            defer { lock.unlock() }
            requests.append(request)
            let route = FakeAPI.route(request)
            guard var queue = routes[route], !queue.isEmpty else {
                return (Data(#"{"error":{"code":"not_found","message":"нет"}}"#.utf8), 404)
            }
            let (status, body) = queue.count > 1 ? queue.removeFirst() : queue[0]
            routes[route] = queue
            return (Data(body.utf8), status)
        }
    }

    /// «POST /auth/login»: адрес API — `https://try-sonar.ru/api`, маршруты в тестах — без префикса, как в API.md.
    static func route(_ request: URLRequest) -> String {
        let path = request.url?.path ?? ""
        return "\(request.httpMethod ?? "GET") \(path.hasPrefix("/api/") ? String(path.dropFirst(4)) : path)"
    }

    func count(_ route: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return requests.filter { FakeAPI.route($0) == route }.count
    }

    func body(_ route: String) -> JSONValue? {
        lock.lock()
        defer { lock.unlock() }
        guard let r = requests.last(where: { FakeAPI.route($0) == route }), let data = r.httpBody else { return nil }
        return try? JSONValue(data: data)
    }
}

let userJSON = #"{"id":"u_1","login":"folzy","username":"folzy","display_name":"Folzy","number":104633,"avatar_url":null,"created_at":1791590400000,"telegram":{"id":123,"username":"cocainemodel"},"has_password":true}"#

@MainActor
final class AccountTests: XCTestCase {
    private func settings(enabled: Bool) -> SettingsStore {
        let store = SettingsStore(storage: UserDefaults(suiteName: "acc-\(UUID().uuidString)")!)
        store.set(AccountStore.enabledKey, enabled)
        return store
    }

    private func makeStore(enabled: Bool = true, api: FakeAPI = FakeAPI(), secrets: MemorySecrets = MemorySecrets()) -> AccountStore {
        AccountStore(settings: settings(enabled: enabled), secrets: secrets, plistURL: "https://try-sonar.ru/api",
                     fetch: api.fetch, pollInterval: .milliseconds(1),
                     device: { DeviceDescriptor(id: $0, name: "iPhone 15 Pro", platform: .ios, os: "iOS 18.1", appVersion: "0.1.0", build: 7) })
    }

    func testServerOffByDefault() async {
        let api = FakeAPI()
        let store = makeStore(enabled: false, api: api)
        XCTAssertFalse(store.enabled())
        await store.checkServer()
        XCTAssertFalse(store.needsGate, "без сервера ворот входа нет")
        XCTAssertFalse(store.reachable)
        do {
            try await store.login("folzy", password: "12345678")
            XCTFail("без флага вход невозможен")
        } catch {
            XCTAssertEqual(error as? APIError, .serverOff)
        }
        XCTAssertTrue(api.requests.isEmpty, "ни одного запроса без флага")
        XCTAssertNil(store.sessionToken)
    }

    func testServerOnByDefault() {
        let fresh = SettingsStore(storage: UserDefaults(suiteName: "acc-\(UUID().uuidString)")!)
        XCTAssertTrue(AccountStore.isEnabled(settings: fresh, plistURL: "https://try-sonar.ru/api"), "сервер включён по умолчанию")
    }

    func testEnabledNeedsFlagAndAddress() {
        let on = settings(enabled: true)
        XCTAssertTrue(AccountStore.isEnabled(settings: on, plistURL: "https://try-sonar.ru/api"))
        XCTAssertFalse(AccountStore.isEnabled(settings: on, plistURL: nil), "нет адреса — выключено")
        XCTAssertFalse(AccountStore.isEnabled(settings: on, plistURL: "не адрес"))
        on.set(AccountStore.urlKey, .string("https://test.example/"))
        XCTAssertEqual(AccountStore.baseURL(settings: on, plistURL: "https://try-sonar.ru/api")?.absoluteString, "https://test.example")
        XCTAssertFalse(AccountStore.isEnabled(settings: settings(enabled: false), plistURL: "https://try-sonar.ru/api"))
        XCTAssertFalse(SyncPolicy.settingSyncs(AccountStore.enabledKey), "флаг сервера — только на этом устройстве")
        XCTAssertFalse(SyncPolicy.settingSyncs(AccountStore.urlKey))
    }

    func testLoginStoresSessionInSecretsAndSendsDevice() async throws {
        let api = FakeAPI()
        api.on("POST /auth/login", 200, #"{"session":"tok_1","user":\#(userJSON)}"#)
        api.on("GET /me", 200, userJSON)
        let secrets = MemorySecrets()
        api.on("GET /health", 200, "{}")
        let store = makeStore(api: api, secrets: secrets)
        XCTAssertFalse(store.needsGate, "пока не спросили сервер, ворот нет")
        await store.checkServer()
        XCTAssertTrue(store.needsGate, "сервер отвечает, входа нет — ворота")
        try await store.login(" Folzy ", password: "12345678")
        XCTAssertFalse(store.needsGate, "вошли — ворота ушли")
        XCTAssertTrue(store.signedIn)
        XCTAssertEqual(store.user?.number, 104633)
        XCTAssertEqual(store.user?.telegram?.username, "cocainemodel")
        XCTAssertEqual(secrets.string(SessionVault.tokenAccount), "tok_1")
        let body = try XCTUnwrap(api.body("POST /auth/login"))
        XCTAssertEqual(body["login"].string, "folzy", "логин без пробелов и в нижнем регистре")
        XCTAssertEqual(body["device"]["name"].string, "iPhone 15 Pro")
        XCTAssertEqual(body["device"]["platform"].string, "ios")
        XCTAssertEqual(body["device"]["app_version"].string, "0.1.0")
        XCTAssertEqual(body["device"]["id"].string, store.vault.deviceId)

        try await store.refreshMe()
        XCTAssertEqual(api.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer tok_1")

        // новый запуск — вход сохранился
        let again = makeStore(api: api, secrets: secrets)
        XCTAssertTrue(again.signedIn)
        XCTAssertEqual(again.user?.login, "folzy")
    }

    func testUnreadableListeningCredentialsNeverBecomeGuest() {
        final class LockedSecrets: SecretStore, @unchecked Sendable {
            private let lock = NSLock()
            private var locked = true
            func unlock() { lock.withLock { locked = false } }
            func string(_ account: String) -> String? { nil }
            func has(_ account: String) -> Bool { lock.withLock { locked && account == SessionVault.tokenAccount } }
            func set(_ value: String?, _ account: String) {}
        }
        let secrets = LockedSecrets()
        let store = AccountStore(settings: settings(enabled: true), secrets: secrets, plistURL: "https://fixture.example/api", fetch: FakeAPI().fetch)
        XCTAssertEqual(store.listeningOwner, .unverified, "inaccessible credential is not an absent credential")
        let stamp = store.listeningSessionStamp
        secrets.unlock()
        store.refreshListeningIdentity()
        XCTAssertEqual(store.listeningOwner, .guest)
        XCTAssertNotEqual(store.listeningSessionStamp, stamp)
    }

    func testListeningScopeUsesNoSecretsOnWarmReadsAndRejectsSessionABA() async throws {
        final class CountingSecrets: SecretStore, @unchecked Sendable {
            let storage = MemorySecrets([SessionVault.tokenAccount: "old-fixture", SessionVault.userAccount: userJSON])
            private let lock = NSLock()
            private var count = 0
            var reads: Int { lock.withLock { count } }
            func string(_ account: String) -> String? {
                lock.withLock { count += 1 }
                return storage.string(account)
            }
            func set(_ value: String?, _ account: String) { storage.set(value, account) }
        }
        let api = FakeAPI(), secrets = CountingSecrets(), config = settings(enabled: true)
        api.on("GET /me", 200, userJSON)
        api.on("POST /auth/login", 200, #"{"session":"fixture","user":\#(userJSON)}"#)
        let store = AccountStore(settings: config, secrets: secrets, plistURL: "https://fixture.example/api", fetch: api.fetch)
        XCTAssertEqual(store.listeningOwner, .unverified)
        try await store.refreshMe()
        let owner = store.listeningOwner, stamp = store.listeningSessionStamp, reads = secrets.reads
        guard case .account = owner else { return XCTFail("Expected confirmed owner") }
        for _ in 0..<1000 {
            XCTAssertEqual(store.listeningOwner, owner)
            XCTAssertEqual(store.listeningSessionStamp, stamp)
        }
        XCTAssertEqual(secrets.reads, reads)
        config.set(AccountStore.urlKey, .string("https://other.example/api"))
        XCTAssertEqual(store.listeningOwner, .unverified)
        config.set(AccountStore.urlKey, .string("https://fixture.example/api"))
        XCTAssertEqual(store.listeningOwner, owner)
        XCTAssertNotEqual(store.listeningSessionStamp, stamp)
        let previous = store.listeningSessionStamp
        try await store.login("fixture", password: "fixture-password")
        XCTAssertEqual(store.listeningOwner, owner)
        XCTAssertNotEqual(store.listeningSessionStamp, previous)
        store.signedOut()
        XCTAssertEqual(store.listeningOwner, .guest)
    }

    func testSmartLibraryScopeIsBoundToConfirmedServerAndSession() async throws {
        let api = FakeAPI()
        api.on("GET /me", 200, userJSON)
        api.on("POST /auth/login", 200, #"{"session":"fixture","user":\#(userJSON)}"#)
        let secrets = MemorySecrets([SessionVault.tokenAccount: "old-fixture", SessionVault.userAccount: userJSON])
        let config = settings(enabled: true)
        let base = "https://fixture.example/api"
        func makeStore() -> AccountStore {
            AccountStore(settings: config, secrets: secrets, plistURL: base, fetch: api.fetch)
        }

        let store = makeStore()
        XCTAssertTrue(store.signedIn)
        XCTAssertEqual(store.smartPlaylistScope, .device, "старый кэш профиля сам по себе не подтверждает сервер")
        try await store.refreshMe()
        let first = store.smartPlaylistScope
        XCTAssertNotEqual(first, .device)
        XCTAssertEqual(makeStore().smartPlaylistScope, first, "проверенный ключ доступен при запуске без сети")

        config.set(AccountStore.urlKey, .string("https://other.example/api"))
        XCTAssertEqual(store.smartPlaylistScope, .device, "изменение адреса не приписывает ему локальные списки")
        try await store.login("fixture", password: "fixture-password")
        let second = store.smartPlaylistScope
        XCTAssertNotEqual(second, .device)
        XCTAssertNotEqual(second, first, "одинаковый user id на двух серверах не определяет одну область")
        store.signedOut()
        XCTAssertEqual(makeStore().smartPlaylistScope, .device)
        XCTAssertEqual(store.smartPlaylistScope, .device)
    }

    func testServerErrorMessageAndUnauthorizedSignsOut() async throws {
        let api = FakeAPI()
        api.on("POST /auth/login", 401, #"{"error":{"code":"bad_password","message":"Неверный пароль"}}"#)
        let store = makeStore(api: api)
        do {
            try await store.login("folzy", password: "wrongpass")
            XCTFail()
        } catch let error as APIError {
            XCTAssertEqual(error.code, "bad_password")
            XCTAssertEqual(error.localizedDescription, "Неверный пароль")
        }

        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "old", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        api.on("GET /me", 401, "")
        let signed = makeStore(api: api, secrets: secrets)
        var events: [Bool] = []
        signed.onSessionChange = { events.append($0) }
        XCTAssertTrue(signed.signedIn)
        do { try await signed.refreshMe() } catch {}
        XCTAssertFalse(signed.signedIn, "сессию завершили — выходим")
        XCTAssertNil(secrets.string(SessionVault.tokenAccount))
        XCTAssertEqual(events, [false])
    }

    func testRegisterValidatesLikeBot() async {
        let api = FakeAPI()
        let store = makeStore(api: api)
        XCTAssertNil(AccountValidation.loginProblem("folzy_1.x"))
        XCTAssertNotNil(AccountValidation.loginProblem("ab"))
        XCTAssertNotNil(AccountValidation.loginProblem("фолзи"))
        XCTAssertNotNil(AccountValidation.passwordProblem("1234567"))
        do {
            try await store.register("ab", password: "12345678")
            XCTFail()
        } catch {
            XCTAssertEqual((error as? APIError)?.code, "invalid")
        }
        XCTAssertEqual(api.count("POST /auth/register"), 0, "неверное не уходит на сервер")
    }

    func testQuickLinkLoginPollsUntilApproved() async throws {
        let api = FakeAPI()
        let expires = Int64(Date().timeIntervalSince1970 * 1000) + 300_000
        api.on("POST /auth/link", 200, #"{"code":"abc","url":"https://try-sonar.ru/auth/abc","expires_at":\#(expires)}"#)
        api.on("GET /auth/link/abc/poll", 200, #"{"status":"pending"}"#)
        api.on("GET /auth/link/abc/poll", 200, #"{"status":"pending"}"#)
        api.on("GET /auth/link/abc/poll", 200, #"{"status":"approved","session":"tok_q","user":\#(userJSON)}"#)
        let store = makeStore(api: api)
        let link = try await store.createLoginLink()
        XCTAssertEqual(link.telegramURL?.absoluteString, "https://t.me/SonarMusicApp?start=link_abc")
        XCTAssertEqual(link.appURL?.absoluteString, "sonar://auth/abc")
        XCTAssertNil(api.requests.last?.value(forHTTPHeaderField: "Authorization"), "без авторизации")
        let status = try await store.waitForLink(link)
        XCTAssertEqual(status, .approved)
        XCTAssertTrue(store.signedIn)
        XCTAssertEqual(store.vault.token, "tok_q")
        XCTAssertEqual(api.count("GET /auth/link/abc/poll"), 3)
    }

    func testQuickLinkExpiresAndRejects() async throws {
        let api = FakeAPI()
        let store = makeStore(api: api)
        let old = AuthLink(code: "x", url: "", botURL: nil, expiresAt: 1)
        let expired = try await store.waitForLink(old)
        XCTAssertEqual(expired, .expired)
        XCTAssertEqual(api.count("GET /auth/link/x/poll"), 0)
        api.on("GET /auth/link/y/poll", 200, #"{"status":"rejected"}"#)
        api.on("POST /auth/link", 200, #"{"code":"y","url":"https://fixture.example/auth/y","expires_at":9999999999999}"#)
        let fresh = try await store.createLoginLink()
        let rejected = try await store.waitForLink(fresh)
        XCTAssertEqual(rejected, .rejected)
        XCTAssertFalse(store.signedIn)
    }

    func testApproveFromDeepLinkOnlyWhenSignedIn() async throws {
        let api = FakeAPI()
        let secrets = MemorySecrets()
        let out = makeStore(api: api, secrets: secrets)
        out.handleAuthLink("abc")
        XCTAssertNil(out.pendingApproval, "не вошли — подтверждать нечем")
        XCTAssertNotNil(out.message)

        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        let store = makeStore(api: api, secrets: secrets)
        store.handleAuthLink("/abc")
        XCTAssertEqual(store.pendingApproval, "abc")
        api.on("GET /auth/link/abc", 200, #"{"for":{"kind":"telegram","name":"Telegram @cocainemodel"},"created_at":1,"expires_at":2}"#)
        let info = try await store.linkInfo("abc")
        XCTAssertEqual(info.requester.kind, .telegram)
        XCTAssertEqual(info.requester.name, "Telegram @cocainemodel")
        api.on("POST /auth/link/abc/approve", 204, "")
        try await store.approve("abc")
        XCTAssertNil(store.pendingApproval)
        XCTAssertEqual(api.count("POST /auth/link/abc/approve"), 1)
    }

    func testDevicesSortedAndRevokeRules() async throws {
        let api = FakeAPI()
        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        api.on("GET /me/devices", 200, """
        [{"id":"pc","name":"Windows 10 (Folzy)","platform":"windows","app_version":"0.1.40","created_at":1,"last_seen_at":\(now - 1000),"current":false},
         {"id":"me","name":"iPhone 15 Pro","platform":"ios","app_version":"0.1.0","created_at":\(now - 3_600_000),"last_seen_at":\(now - 5000),"current":true},
         {"id":"old","name":"iPhone 11","platform":"ios","created_at":1,"last_seen_at":5}]
        """)
        let store = makeStore(api: api, secrets: secrets)
        try await store.loadDevices()
        XCTAssertEqual(store.devices.map(\.id), ["me", "pc", "old"], "это устройство первым, дальше — кто был позже")
        XCTAssertEqual(store.devices[1].platform, .windows)
        XCTAssertFalse(store.canRevokeOthers(), "вошли час назад — рано")
        XCTAssertTrue(store.canRevokeOthers(now: Date().addingTimeInterval(24 * 3600)))
        XCTAssertFalse(DeviceRules.canRevokeOthers(currentSessionCreatedAt: 0, now: DeviceRules.revokeDelayMs - 1))
        XCTAssertTrue(DeviceRules.canRevokeOthers(currentSessionCreatedAt: 0, now: DeviceRules.revokeDelayMs))

        api.on("DELETE /me/devices/pc", 403, #"{"error":{"code":"session_too_new","message":"Вход был недавно — завершать другие сессии можно через 24 часа"}}"#)
        do {
            try await store.revokeDevice("pc")
            XCTFail()
        } catch let error as APIError {
            XCTAssertEqual(error.code, APIError.sessionTooNewCode)
        }
        XCTAssertEqual(store.devices.count, 3, "не завершили — строка осталась")
        api.on("DELETE /me/devices/old", 204, "")
        try await store.revokeDevice("old")
        XCTAssertEqual(store.devices.map(\.id), ["me", "pc"])

        api.on("PATCH /me/devices/pc", 200, #"{"id":"pc","name":"Домашний ПК","platform":"windows","created_at":1,"last_seen_at":2}"#)
        try await store.renameDevice("pc", name: "  Домашний ПК ")
        XCTAssertEqual(api.body("PATCH /me/devices/pc")?["name"].string, "Домашний ПК")
        XCTAssertEqual(store.devices.first { $0.id == "pc" }?.name, "Домашний ПК")
    }

    func testLaunchReportsVersion() async {
        let api = FakeAPI()
        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        api.on("PUT /me/device", 200, #"{"id":"me","name":"iPhone 15 Pro","platform":"ios","app_version":"0.1.0","created_at":1,"last_seen_at":2,"current":true}"#)
        let store = makeStore(api: api, secrets: secrets)
        await store.reportLaunch()
        XCTAssertEqual(api.body("PUT /me/device")?["device"]["app_version"].string, "0.1.0")
        XCTAssertEqual(api.body("PUT /me/device")?["device"]["build"].int, 7)

        let off = makeStore(enabled: false, api: api, secrets: secrets)
        await off.reportLaunch()
        XCTAssertEqual(api.count("PUT /me/device"), 1, "без сервера ничего не шлём")
    }

    func testLogoutClearsEvenIfServerDown() async {
        let api = FakeAPI()
        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        api.on("POST /auth/logout", 503, "")
        let store = makeStore(api: api, secrets: secrets)
        await store.logout()
        XCTAssertFalse(store.signedIn)
        XCTAssertNil(secrets.string(SessionVault.tokenAccount))
    }

    func testLogoutErasesPrivacySettingsButKeepsOthers() async {
        let secrets = MemorySecrets()
        SessionVault(secrets: secrets).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy", displayName: "F")))
        let settings = settings(enabled: true)
        settings.set(PrivacyKey.friendRequests, .string("nobody"))
        settings.set("privacy.likes", .string("friends"))
        settings.set("appearance.cover_theme", .bool(false))
        let api = FakeAPI()
        api.on("POST /auth/logout", 200, "{}")
        let store = AccountStore(settings: settings, secrets: secrets, plistURL: "https://try-sonar.ru/api", fetch: api.fetch,
                                 pollInterval: .milliseconds(1),
                                 device: { DeviceDescriptor(id: $0, name: "iPhone 15 Pro", platform: .ios, os: "iOS 18.1", appVersion: "0.1.0", build: 7) })

        await store.logout()

        XCTAssertNil(settings.storedValues[PrivacyKey.friendRequests])
        XCTAssertNil(settings.storedValues["privacy.likes"])
        XCTAssertEqual(settings.storedValues["appearance.cover_theme"], .bool(false), "чужие настройки не трогаем")
        XCTAssertEqual(PrivacyKey.all.count, 12)
    }

    private func channelStore(api: FakeAPI, secrets: MemorySecrets, defaults: UserDefaults) -> AccountStore {
        AccountStore(settings: settings(enabled: true), secrets: secrets, plistURL: "https://try-sonar.ru/api", fetch: api.fetch,
                     pollInterval: .milliseconds(1),
                     device: { DeviceDescriptor(id: $0, name: "iPhone 15 Pro", platform: .ios, os: "iOS 18.1", appVersion: "0.1.0", build: 7) },
                     channelDefaults: defaults)
    }

    /// docs/UPDATE_CHANNELS.md «Видимость каналов»: `build_channels` из /me кэшируется, без сессии не показывается,
    /// при выходе стирается; /me без поля — только релиз.
    func testBuildChannelsCacheFollowsMeAndLogout() async throws {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "channels-\(UUID().uuidString)"))
        let withChannels = userJSON.replacingOccurrences(of: #""has_password":true}"#,
                                                         with: #""has_password":true,"build_channels":["release","junk","beta"]}"#)
        XCTAssertNotEqual(withChannels, userJSON)
        let api = FakeAPI()
        api.on("POST /auth/login", 200, #"{"session":"tok_1","user":\#(withChannels)}"#)
        api.on("GET /me", 200, withChannels)
        api.on("POST /auth/logout", 200, "{}")
        let store = channelStore(api: api, secrets: MemorySecrets(), defaults: defaults)
        XCTAssertNil(store.buildChannels)

        try await store.login("folzy", password: "12345678")
        XCTAssertEqual(store.buildChannels, ["beta", "release"], "только известные каналы, от старшего")
        XCTAssertEqual(BuildChannelsCache.load(defaults), ["beta", "release"])

        // новый запуск без сети: профиль в связке без поля, каналы — из кэша
        let offline = MemorySecrets()
        SessionVault(secrets: offline).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy",
                                                                                       displayName: "F")))
        XCTAssertEqual(channelStore(api: FakeAPI(), secrets: offline, defaults: defaults).buildChannels, ["beta", "release"])
        // без сессии кэш не показывается
        XCTAssertNil(channelStore(api: FakeAPI(), secrets: MemorySecrets(), defaults: defaults).buildChannels)

        await store.logout()
        XCTAssertNil(store.buildChannels)
        XCTAssertNil(BuildChannelsCache.load(defaults), "выход стирает кэш")

        // /me без поля: кэш стирается, остаётся только релиз
        BuildChannelsCache.save(["beta"], to: defaults)
        let me = FakeAPI()
        me.on("GET /me", 200, userJSON)
        let signed = MemorySecrets()
        SessionVault(secrets: signed).save(AuthResult(session: "t", user: AccountUser(id: "u_1", login: "folzy", username: "folzy",
                                                                                      displayName: "F")))
        let refreshed = channelStore(api: me, secrets: signed, defaults: defaults)
        XCTAssertEqual(refreshed.buildChannels, ["beta"])
        try await refreshed.refreshMe()
        XCTAssertNil(refreshed.buildChannels)
        XCTAssertNil(BuildChannelsCache.load(defaults))
        XCTAssertEqual(UpdateFeed.allowedChannels(refreshed.buildChannels), ["release"])
    }
}

/// Запрос уже дошёл до тестового транспорта, ответ разрешаем после следующего входа.
private actor LateAccountReply {
    var started = false
    private var returned = false
    func suspend() async throws {
        started = true
        while !returned { try await Task.sleep(for: .milliseconds(2)) }
    }
    func finish() { returned = true }
}

extension AccountTests {
    private func delayed(_ route: String, status: Int = 200, body: String,
                         perform: @escaping @MainActor (AccountStore) async throws -> Void) async throws -> AccountStore {
        let api = FakeAPI()
        let latch = LateAccountReply()
        let secrets = MemorySecrets([SessionVault.tokenAccount: "old-fixture", SessionVault.userAccount: userJSON])
        let fetch: APIClient.Fetch = { request in
            if FakeAPI.route(request) == route {
                try await latch.suspend()
                return (Data(body.utf8), status)
            }
            return try await api.fetch(request)
        }
        let store = AccountStore(settings: settings(enabled:true), secrets: secrets,
                                 plistURL: "https://fixture.example/api", fetch: fetch)
        api.on("POST /auth/login", 200, #"{"session":"new-fixture","user":\#(userJSON)}"#)
        api.on("POST /auth/link", 200, #"{"code":"abc","url":"https://fixture.example/auth/abc","expires_at":9999999999999}"#)
        let pending = Task { try await perform(store) }
        defer { pending.cancel() }
        for _ in 0..<1000 {
            if await latch.started { break }
            try await Task.sleep(for:.milliseconds(2))
        }
        guard await latch.started else { XCTFail("не было запроса \(route)"); return store }
        try await store.login("fixture", password:"fixture-password")
        await latch.finish()
        do {
            try await pending.value
            if route != "POST /auth/logout" { XCTFail("старому запросу нужна отмена") }
        } catch is CancellationError {}
        XCTAssertTrue(store.signedIn, route)
        XCTAssertEqual(store.sessionToken, "new-fixture", route)
        return store
    }

    func testLateSuccessfulProfileDoesNotReplaceReopenedSession() async throws {
        let old = userJSON.replacingOccurrences(of: "Folzy", with: "Previous")
        let store = try await delayed("GET /me", body: old) { try await $0.refreshMe() }
        XCTAssertEqual(store.user?.displayName, "Folzy")
    }

    func testLateAccountResponsesCannotEndNewSession() async throws {
        _ = try await delayed("GET /me", status:401, body:"") { try await $0.refreshMe() }
        _ = try await delayed("POST /auth/logout", body:"{}") { await $0.logout() }
    }

    func testLateDevicesCannotPopulateNewSession() async throws {
        let store = try await delayed("GET /me/devices", body:
          #"[{"id":"old","name":"Previous","platform":"ios","created_at":1,"last_seen_at":5}]"#) {
            try await $0.loadDevices()
        }
        XCTAssertTrue(store.devices.isEmpty)
    }

    func testLateLinkApprovalCannotReplaceNewSession() async throws {
        _ = try await delayed("GET /auth/link/abc/poll", body:
          #"{"status":"approved","session":"late-fixture","user":\#(userJSON)}"#) { store in
            let link = try await store.createLoginLink()
            _ = try await store.waitForLink(link)
        }
    }

    func testLinkCreatedBeforeSwitchCannotEvenStartPolling() async throws {
        for kind in ["login", "server", "enabled", "decoded"] {
            let api = FakeAPI()
            api.on("POST /auth/link", 200, #"{"code":"abc","url":"https://fixture.example/auth/abc","expires_at":9999999999999}"#)
            api.on("GET /auth/link/abc/poll", 200, #"{"status":"approved","session":"late-fixture","user":\#(userJSON)}"#)
            api.on("POST /auth/login", 200, #"{"session":"new-fixture","user":\#(userJSON)}"#)
            let config = settings(enabled: true)
            let store = AccountStore(settings: config, secrets: MemorySecrets(),
                                     plistURL: "https://fixture.example/api", fetch: api.fetch)
            let link = try await store.createLoginLink()
            let body = try JSONEncoder().encode(link)
            XCTAssertFalse(String(decoding: body, as: UTF8.self).contains("localAttempt"))
            switch kind {
            case "login":
                try await store.login("fixture", password:"fixture-password")
            case "decoded": break
            case "server":
                config.set(AccountStore.urlKey, .string("https://other.example/api"))
                config.remove(AccountStore.urlKey)
            default:
                config.set(AccountStore.enabledKey, false)
                config.set(AccountStore.enabledKey, true)
            }
            do {
                let input = kind == "decoded" ? try JSONDecoder().decode(AuthLink.self, from: body) : link
                _ = try await store.waitForLink(input)
                XCTFail("устаревшая ссылка после \(kind)")
            } catch is CancellationError {}
            XCTAssertEqual(api.count("GET /auth/link/abc/poll"), 0, kind)
            XCTAssertEqual(store.sessionToken, kind == "login" ? "new-fixture" : nil)
        }
    }
}
