import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif
import Observation

/// Всплывашка «Доступно обновление»: что с ней можно делать — чистые правила. Обязательная сборка — без «Позже».
/// Менять в обоих местах: Android `UpdateChecker.kt` `UpdatePopupRules`.
enum UpdatePopupRules {
    /// Есть ли у всплывашки «Позже» (крестик).
    nonisolated static func canPostpone(_ release: UpdateRelease) -> Bool { !release.isRequired }

    /// Запоминать ли сборку как показанную при закрытии: обязательная возвращается при каждой проверке.
    nonisolated static func remembersOnDismiss(_ release: UpdateRelease) -> Bool { !release.isRequired }

    /// Показывать ли всплывашку: необязательную — один раз на сборку, обязательную — всегда.
    nonisolated static func shouldShow(_ release: UpdateRelease, dismissedBuild: Int) -> Bool {
        release.isRequired || dismissedBuild != release.build
    }
}

/// Что ответила подписанная лента — до разбора тела. Разбор по коду, а не «всё не 200 — подпись»:
/// сеть, 5xx и «нет сборок» не должны выглядеть как подмена. Менять в обоих местах: Android `UpdateChecker.kt` `fetchStatus`.
enum SignedFeedReply: Equatable, Sendable {
    /// 200: в теле подписанное решение, его ещё проверять.
    case decision
    /// 204: для этой сборки обновления нет.
    case noUpdate
    case failure(SelfUpdateError)

    /// `statusCode` nil — запрос не дошёл (сеть, таймаут, обрыв).
    nonisolated static func classify(statusCode: Int?) -> SignedFeedReply {
        guard let code = statusCode, code > 0 else { return .failure(.network) }
        switch code {
        case 200: return .decision
        case 204: return .noUpdate
        case 404: return .failure(.notFound)
        default: return .failure(.serverStatus(code))
        }
    }
}

/// Проверка обновлений (SETTINGS.md «Автообновление»): при запуске и раз в 6 часов, если включено
/// `update.auto_check`. Релиз, бета и выбранная владельцем сборка — с сервера Sonar. Нашлась новая сборка — всплывашка снизу
/// (один раз на сборку) и бейдж на «Обновлениях» в профиле.
@MainActor
@Observable
final class UpdateChecker {
    static let shared = UpdateChecker()
    static let interval: TimeInterval = 6 * 60 * 60

    private var lastStatus: UpdateStatus?
    @ObservationIgnored private var checkID = UUID()
    private var displayAccount: String?
    private var displayToken: String?
    private var displayReviewed: String?
    private var matchesDisplayScope: Bool {
        displayAccount == AccountStore.shared.user?.id && displayToken == AccountStore.shared.sessionToken
            && displayReviewed == Self.reviewedAccountID
    }
    var status: UpdateStatus? { matchesDisplayScope ? lastStatus : nil }
    private var shownPopup: UpdateRelease?
    private(set) var reviewedOptIn = UserDefaults.standard.string(forKey: "sonar.update.reviewed_account.v1")
    private var capabilityAccount: String?
    private var capabilityToken: String?
    var offersReviewedBeta: Bool {
        guard let account = Self.reviewScope else { return false }
        return account == capabilityAccount && capabilityToken == AccountStore.shared.sessionToken
    }
    private static var reviewScope: String? {
        let account = AccountStore.shared
        return UpdateFeed.reviewedScope(base: account.apiBaseURL, account: account.user?.id,
                                        hasSession: account.sessionToken != nil)
    }
    static var reviewedAccountID: String? {
        guard let optIn = shared.reviewedOptIn else { return nil }
        return UpdateFeed.optedInAccount(optIn, current: reviewScope)
    }
    func selectReviewed(_ on: Bool) {
        if on && !offersReviewedBeta { return }
        guard let scope = Self.reviewScope else { return }
        if !on && reviewedOptIn != scope { return }
        reviewedOptIn = on ? scope : nil
        defaults.set(reviewedOptIn, forKey: "sonar.update.reviewed_account.v1")
        lastStatus = nil; shownPopup = nil; archive = nil; lastChecked = nil; channelNotice = nil
    }
    func refreshReviewedCapability() async {
        capabilityAccount = nil; capabilityToken = nil
        guard let scope = Self.reviewScope, let token = AccountStore.shared.sessionToken else { return }
        let access = await Self.reviewedAccess(scope, token: token)
        guard !Task.isCancelled, Self.reviewScope == scope, AccountStore.shared.sessionToken == token else { return }
        if access == .allowed { capabilityAccount = scope; capabilityToken = token }
    }
    private static func reviewedAccess(_ scope: String, token: String, onRouteFailure: (() -> Void)? = nil) async -> UpdateBetaAccess {
        await UpdateFeed.loadReviewedCapability(isCurrent: {
            !OfflineFlag.isOn && scope == reviewScope && AccountStore.shared.sessionToken == token
        }, fetch: {
            await Self.fetch(UpdateFeed.capabilitiesURL, token: token, signed: true, onRouteFailure: onRouteFailure)
        })
    }
    private(set) var isChecking = false
    private(set) var lastChecked: Date?
    /// «Архив версий» — сборки iPhone с сервера (запасной путь — changelog.json на GitHub); nil — ещё не загружен.
    private(set) var archive: [ChangelogEntry]?
    /// Всплывашка «Доступно обновление».
    var popup: UpdateRelease? {
        guard let shownPopup, matchesDisplayScope else { return nil }
        return shownPopup
    }
    /// Пояснение к последней проверке (ключ для `t()`): «Бета недоступна для этого аккаунта» — проверен релиз.
    private(set) var channelNotice: String?
    /// Канал, который проверила последняя проверка: dev / beta / release.
    private(set) var checkedChannel: String?

    @ObservationIgnored private var timer: Task<Void, Never>?
    @ObservationIgnored private let defaults = UserDefaults.standard
    private static let dismissedKey = "sonar.update.dismissed_build"

    var available: UpdateRelease? {
        // При отрисовке корня сверяем аккаунт только для существующего предложения.
        if case let .available(release) = lastStatus, matchesDisplayScope { return release }
        return nil
    }

    static var installedBuild: Int? {
        (Bundle.main.infoDictionary?["CFBundleVersion"] as? String).flatMap { Int($0) }
    }

    static var installedVersion: String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "?"
    }

    /// "0.1.0 (12)"
    static var installedLabel: String {
        installedVersion + (installedBuild.map { " (\($0))" } ?? "")
    }

    /// Автопроверка: сразу и дальше раз в 6 часов, пока приложение живо.
    func startAutomatic(settings: SettingsStore) {
        timer?.cancel()
        timer = Task { [weak self] in
            while !Task.isCancelled {
                if settings.bool("update.auto_check") {
                    await self?.check(silent: true)
                }
                try? await Task.sleep(for: .seconds(UpdateChecker.interval))
            }
        }
    }

    /// Вернулись в приложение — проверить, если прошлая проверка старше интервала.
    func checkIfStale(settings: SettingsStore) {
        guard settings.bool("update.auto_check") else { return }
        if status != nil, let lastChecked, Date().timeIntervalSince(lastChecked) < Self.interval { return }
        Task { await check(silent: true) }
    }

    /// silent — фоновая: при находке показывает всплывашку (кроме уже закрытой для этой сборки).
    func check(silent: Bool = false) async {
        // офлайн-режим: проверки обновлений нет вовсе (OFFLINE.md §4.1)
        guard !isChecking, !OfflineFlag.isOn else { return }
        isChecking = true
        let requestID = UUID()
        checkID = requestID
        // Ошибку обновления показываем немедленно. Результат пары запросов уточняет её позже,
        // только для этой ручной проверки, этого аккаунта/канала и реальной ошибки транспорта.
        let originalSetting = SettingsStore.shared.string("update.channel")
        let originalBase = AccountStore.shared.apiBaseURL
        var failurePresented = false
        var failedBase: URL?
        let recordRouteFailure: () -> Void = { failedBase = URL(string: UpdateFeed.server + "/api") }
        defer {
            isChecking = false
            if !silent, failurePresented, let base = failedBase {
                Task {
                    guard let report = await SonarConnectionProbe.shared.run(base: base),
                          requestID == checkID, matchesDisplayScope, !OfflineFlag.isOn,
                          SettingsStore.shared.string("update.channel") == originalSetting,
                          AccountStore.shared.apiBaseURL == originalBase,
                          case let .failed(reason) = lastStatus else { return }
                    lastStatus = .failed(reason + "\n" + t(report.message))
                }
            }
        }
        let installed = Self.installedBuild
        var result: UpdateStatus
        var notice: String?
        // Какой канал доступен, решает сервер (`build_channels` из /me, кэш последнего ответа — `AccountStore`):
        // выбранный в настройках понижается до разрешённого. dev запрашивает только подписанный выбор владельца.
        let account = AccountStore.shared
        let startID = account.user?.id
        let startToken = account.sessionToken
        let reviewedScope = Self.reviewedAccountID
        let setting = SettingsStore.shared.string("update.channel")
        let route = UpdateFeed.route(setting: setting, allowed: UpdateFeed.allowedChannels(account.buildChannels))
        if reviewedScope == nil && route == .beta {
            // право на бету — по свежему /me при каждой проверке; без ответа сервера — честная ошибка, не релиз
            switch await Self.betaAccess(account, onRouteFailure: { failedBase = account.apiBaseURL }) {
            case .allowed:
                break
            case .denied:
                notice = UpdateBetaAccess.deniedMessage
            case .serverDown:
                if silent { return }
                failurePresented = true
                finish(.failed(t(UpdateBetaAccess.serverDownMessage)), channel: "beta", notice: nil, silent: silent)
                return
            }
        }
        // после свежего /me (или с кэшем): бета без права здесь уже "release"
        guard account.user?.id == startID, account.sessionToken == startToken, Self.reviewedAccountID == reviewedScope,
              SettingsStore.shared.string("update.channel") == setting else { return }
        let channel = reviewedScope != nil ? "beta" : route == .selected ? "dev" : (notice == nil ? Self.currentChannel : "release")
        if reviewedScope != nil || channel == "dev" || Self.requiresSignedUpdates {
            do {
                if let release = try await Self.signedRelease(onRouteFailure: recordRouteFailure) {
                    result = .available(release)
                } else {
                    result = .upToDate(nil)
                }
            } catch {
                let failure = SelfUpdateError.fromDecision(error, conflict: .badSignature)
                // фоновая проверка про сеть и офлайн молчит: прошлый статус остаётся, повтор — при следующей проверке
                if silent, failure.isTransient { return }
                if reviewedScope != nil && failure == .serverStatus(403) {
                    result = .failed(t(UpdateBetaAccess.deniedMessage))
                } else {
                    result = .failed(t(failure.localizedDescription))
                }
            }
        } else if let (data, code) = await Self.fetch(UpdateFeed.serverURL(channel: channel, lang: currentLang().rawValue, installed: installed), token: account.sessionToken, onRouteFailure: recordRouteFailure) {
            if (200 ..< 300).contains(code), let manifest = UpdateManifest.parse(data) {
                result = .from(manifest: manifest, installedBuild: installed)
            } else if code == 404 {
                result = .failed("Объявленных сборок пока нет")
            } else {
                result = .failed("Сервер обновлений ответил \(code)")
            }
        } else {
            result = .failed("Нет связи с сервером обновлений")
        }
        // что изменилось с установленной сборки; не скачалось — обновление всё равно показываем
        if case var .available(release) = result {
            release.channel = channel
            // Закрытая сборка показывает описание из выбранной записи, не историю входящих сборок.
            if !release.hasRangeNotes, reviewedScope == nil, channel != "dev", let entries = await loadChangelog() {
                release.changelog = ChangelogEntry.changes(installedBuild: installed, announcedBuild: release.build, entries: entries)
            }
            result = .available(release)
        }
        guard account.user?.id == startID, account.sessionToken == startToken, Self.reviewedAccountID == reviewedScope,
              SettingsStore.shared.string("update.channel") == setting, !OfflineFlag.isOn else { return }
        if case .failed = result { failurePresented = true }
        finish(result, channel: channel, notice: notice, silent: silent)
    }

    private func finish(_ result: UpdateStatus, channel: String, notice: String?, silent: Bool) {
        displayAccount = AccountStore.shared.user?.id
        displayToken = AccountStore.shared.sessionToken
        displayReviewed = Self.reviewedAccountID
        lastStatus = result
        shownPopup = nil
        checkedChannel = channel
        channelNotice = notice
        lastChecked = Date()
        if case let .available(release) = result, silent,
           UpdatePopupRules.shouldShow(release, dismissedBuild: defaults.integer(forKey: Self.dismissedKey)) {
            shownPopup = release
        }
    }

    /// Право на бету по свежему /me. Не вошли или сессии больше нет — права нет; сервер выключен, лёг или ответил
    /// не то — `serverDown` (никакого тихого перехода на релиз).
    private static func betaAccess(_ account: AccountStore, onRouteFailure: () -> Void) async -> UpdateBetaAccess {
        guard account.signedIn else { return .denied }
        do {
            try await account.refreshMe()
        } catch let error as APIError where error.endsSession {
            return .denied
        } catch {
            if (error as? APIError)?.routeFailure == true { onRouteFailure() }
            return .serverDown
        }
        return UpdateFeed.betaAccess(channels: account.user?.buildChannels, serverReachable: true)
    }

    static var requiresSignedUpdates: Bool {
        do { return try SignedUpdateVerifier.configuration() != nil }
        catch { return true }
    }

    static func signedRelease(onRouteFailure: (() -> Void)? = nil) async throws -> UpdateRelease? {
        guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
        guard let verifier = try SignedUpdateVerifier.configuration(),
              let installed = installedBuild, installed > 0 else { throw SelfUpdateError.badSignature }
        let account = AccountStore.shared
        let accountID = account.user?.id
        let reviewedScope = reviewedAccountID
        let channel = currentChannel
        let token = account.sessionToken
        if let scope = reviewedScope {
            guard let token else { throw SelfUpdateError.replaced }
            let access = await reviewedAccess(scope, token: token, onRouteFailure: onRouteFailure)
            guard account.sessionToken == token, reviewedAccountID == scope else { throw SelfUpdateError.replaced }
            switch access {
            case .allowed: break
            case .denied: throw SelfUpdateError.serverStatus(403)
            case .serverDown: throw SelfUpdateError.network
            }
        }
        if channel == "dev", accountID == nil || token == nil { throw SelfUpdateError.replaced }
        let url = UpdateFeed.signedURL(channel: channel, lang: currentLang().rawValue, installed: installed, reviewed: reviewedScope != nil)
        let reply = await fetch(url, token: token, signed: true, onRouteFailure: onRouteFailure)
        guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
        // пока шёл запрос, сменили аккаунт, сессию или канал: ответ про другую область, подпись тут ни при чём
        guard account.user?.id == accountID, account.sessionToken == token, currentChannel == channel, reviewedAccountID == reviewedScope else {
            throw SelfUpdateError.replaced
        }
        switch SignedFeedReply.classify(statusCode: reply?.1) {
        case .noUpdate: return nil
        case let .failure(error): throw error
        case .decision: break
        }
        guard let data = reply?.0, data.count <= 64 * 1024,
              let body = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let artifact = body["artifact"] as? String, let decision = body["decision"] as? String else {
            throw SelfUpdateError.badSignature
        }
        let envelope = try JSONSerialization.data(withJSONObject: ["artifact": artifact, "decision": decision])
        let verified = try verifier.verify(envelope, accountID: accountID, channel: channel, installedBuild: installed)
        guard UpdateFeed.acceptsSourceMode(channel: channel, reviewed: reviewedScope != nil, pinned: verified.pinned)
        else { throw SelfUpdateError.replaced }
        try SignedUpdateReplayStore.shared.accept(verified, accountID: accountID, channel: channel, installedBuild: installed)
        guard verified.build != installed else { return nil }
        let stamp = Bundle.main.object(forInfoDictionaryKey: "SonarReleaseAt") as? String
        if !verified.pinned, let own = stamp.flatMap(Int.init), verified.publishedAt <= own * 1000 { return nil }
        return UpdateRelease(build: verified.build, version: body["version"] as? String, title: nil,
                             pageURL: url, notes: body["notes"] as? String ?? "", downloadURL: verified.downloadURL,
                             isRequired: verified.mandatory, signed: verified, channel: channel, reviewedAccountID: reviewedScope,
                             hasRangeNotes: body["notes_scope"] as? String == "installed_range")
    }

    static var currentChannel: String {
        if reviewedAccountID != nil { return "beta" }
        return UpdateFeed.channel(setting: SettingsStore.shared.string("update.channel"),
                           allowed: UpdateFeed.allowedChannels(AccountStore.shared.buildChannels))
    }

    /// «Позже» — больше не показывать всплывашку для этой сборки (бейдж остаётся). Обязательную сборку не запоминаем.
    func dismissPopup() {
        if let popup, UpdatePopupRules.remembersOnDismiss(popup) { defaults.set(popup.build, forKey: Self.dismissedKey) }
        shownPopup = nil
    }

    func loadArchive() async {
        if Self.reviewedAccountID != nil || Self.currentChannel == "dev" { archive = []; return }
        if let entries = await loadChangelog() { archive = entries }
        else if archive == nil { archive = [] }
    }

    /// История сборок: сначала наш сервер (репо закроют — GitHub пропадёт), не ответил или записей нет — прежний путь
    /// через `changelog.json` на GitHub.
    private func loadChangelog() async -> [ChangelogEntry]? {
        if let entries = await loadServerHistory() {
            archive = entries
            return entries
        }
        guard let (data, code) = await Self.fetch(UpdateFeed.changelogURL), (200 ..< 300).contains(code) else { return nil }
        let entries = ChangelogEntry.parse(data)
        archive = entries
        return entries
    }

    /// `GET /api/updates/ios/history` через общий клиент (`APIClient`: своя сессия на запрос с `Net.configuration`, офлайн-сторож).
    /// Без `since` — весь хранимый список: он кормит и «Архив версий», и «Что нового» (её режет `ChangelogEntry.changes`).
    private func loadServerHistory() async -> [ChangelogEntry]? {
        guard !OfflineFlag.isOn, let base = URL(string: "\(UpdateFeed.server)/api") else { return nil }
        let account = AccountStore.shared
        let channel = Self.currentChannel
        let token = Self.reviewScope == nil ? nil : account.sessionToken
        let client = APIClient(base: base, token: token)
        let query = [("channel", channel), ("lang", currentLang().rawValue), ("steps", "1")]
        guard let data = try? await client.data("GET", "updates/ios/history", query: query) else { return nil }
        return ChangelogEntry.parseServerHistory(data)
    }

    /// Параметр-метка мимо кэша CDN raw.githubusercontent (~5 мин): только что объявленная сборка видна сразу.
    /// `token` — сессия Sonar, только своему серверу (`Authorization: Bearer`: бета и сборки с аудиторией); GitHub её не видит.
    private static func fetch(_ url: URL, token: String? = nil, signed: Bool = false, onRouteFailure: (() -> Void)? = nil) async -> (Data, Int)? {
        var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        var items = components?.queryItems ?? []
        items.append(URLQueryItem(name: "t", value: String(Int(Date().timeIntervalSince1970))))
        components?.queryItems = items
        var request = URLRequest(url: components?.url ?? url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let token, UpdateFeed.reviewedScope(base: AccountStore.shared.apiBaseURL, account: AccountStore.shared.user?.id, hasSession: true) != nil,
           url.scheme == "https", url.host == "try-sonar.ru", (url.port ?? 443) == 443 { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        let session = signed ? URLSession(configuration: Net.configuration(.ephemeral), delegate: SignedUpdateRedirectPolicy(), delegateQueue: nil) : .shared
        defer { if signed { session.finishTasksAndInvalidate() } }
        do {
            let (data, response) = try await session.data(for: request)
            return (data, (response as? HTTPURLResponse)?.statusCode ?? 0)
        } catch {
            switch (error as? URLError)?.code {
            case .timedOut, .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost, .networkConnectionLost:
                onRouteFailure?()
            default: break
            }
            return nil
        }
    }
}
