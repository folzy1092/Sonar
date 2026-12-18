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
        case 500 ... 599: return .failure(.network)
        default: return .failure(.serverStatus(code))
        }
    }
}

/// Проверка обновлений (SETTINGS.md «Автообновление»): при запуске и раз в 6 часов, если включено
/// `update.auto_check`. Релиз и бета — с сервера Sonar (канал `update.channel`), «Только мне» (dev) — прямо с GitHub
/// Releases, без сервера (`GitHubBuildSource`, docs/UPDATE_CHANNELS.md). Нашлась новая сборка — всплывашка снизу
/// (один раз на сборку) и бейдж на «Обновлениях» в профиле.
@MainActor
@Observable
final class UpdateChecker {
    static let shared = UpdateChecker()
    static let interval: TimeInterval = 6 * 60 * 60

    private(set) var status: UpdateStatus?
    private(set) var isChecking = false
    private(set) var lastChecked: Date?
    /// «Архив версий» — сборки iPhone с сервера (запасной путь — changelog.json на GitHub); nil — ещё не загружен.
    private(set) var archive: [ChangelogEntry]?
    /// Всплывашка «Доступно обновление».
    var popup: UpdateRelease?
    /// Пояснение к последней проверке (ключ для `t()`): «Бета недоступна для этого аккаунта» — проверен релиз.
    private(set) var channelNotice: String?
    /// Канал, который проверила последняя проверка: dev / beta / release.
    private(set) var checkedChannel: String?

    @ObservationIgnored private var timer: Task<Void, Never>?
    @ObservationIgnored private let defaults = UserDefaults.standard
    private static let dismissedKey = "sonar.update.dismissed_build"

    var available: UpdateRelease? {
        if case let .available(release) = status { return release }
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
        if let lastChecked, Date().timeIntervalSince(lastChecked) < Self.interval { return }
        Task { await check(silent: true) }
    }

    /// silent — фоновая: при находке показывает всплывашку (кроме уже закрытой для этой сборки).
    func check(silent: Bool = false) async {
        // офлайн-режим: проверки обновлений нет вовсе (OFFLINE.md §4.1)
        guard !isChecking, !OfflineFlag.isOn else { return }
        isChecking = true
        defer { isChecking = false }
        let installed = Self.installedBuild
        var result: UpdateStatus
        var notice: String?
        // Какой канал доступен, решает сервер (`build_channels` из /me, кэш последнего ответа — `AccountStore`):
        // выбранный в настройках понижается до разрешённого. dev — GitHub, сервер не спрашиваем вовсе.
        let account = AccountStore.shared
        let setting = SettingsStore.shared.string("update.channel")
        let route = UpdateFeed.route(setting: setting, allowed: UpdateFeed.allowedChannels(account.buildChannels))
        if route == .beta {
            // право на бету — по свежему /me при каждой проверке; без ответа сервера — честная ошибка, не релиз
            switch await Self.betaAccess(account) {
            case .allowed:
                break
            case .denied:
                notice = UpdateBetaAccess.deniedMessage
            case .serverDown:
                if silent { return }
                finish(.failed(t(UpdateBetaAccess.serverDownMessage)), channel: "beta", notice: nil, silent: silent)
                return
            }
        }
        // после свежего /me (или с кэшем): бета без права здесь уже "release"
        let channel = route == .github ? "dev" : (notice == nil ? Self.currentChannel : "release")
        if route == .github {
            do {
                if let build = try await GitHubBuildSource().latest(installedBuild: installed ?? 0) {
                    result = .available(UpdateRelease(github: build))
                } else {
                    result = .upToDate(nil)
                }
            } catch {
                let failure = GitHubBuilds.failure(transport: error)
                // фоновая проверка про сеть, лимит и сбой GitHub молчит: повтор — при следующей проверке
                if silent, failure.isTransient { return }
                result = .failed(t(failure.messageKey, failure.messageParams))
            }
        } else if Self.requiresSignedUpdates {
            do {
                if let release = try await Self.signedRelease() {
                    result = .available(release)
                } else {
                    result = .upToDate(nil)
                }
            } catch {
                let failure = SelfUpdateError.fromDecision(error, conflict: .badSignature)
                // фоновая проверка про сеть и офлайн молчит: прошлый статус остаётся, повтор — при следующей проверке
                if silent, failure.isTransient { return }
                result = .failed(t(failure.localizedDescription))
            }
        } else if let (data, code) = await Self.fetch(UpdateFeed.serverURL(channel: channel, lang: currentLang().rawValue, installed: installed), token: account.sessionToken) {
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
            // dev — только GitHub (changelog.json в репозитории), сервер Sonar не трогаем
            if let entries = await loadChangelog(fromServer: route != .github) {
                release.changelog = ChangelogEntry.changes(installedBuild: installed, announcedBuild: release.build, entries: entries)
            }
            result = .available(release)
        }
        finish(result, channel: channel, notice: notice, silent: silent)
    }

    private func finish(_ result: UpdateStatus, channel: String, notice: String?, silent: Bool) {
        status = result
        checkedChannel = channel
        channelNotice = notice
        lastChecked = Date()
        if case let .available(release) = result, silent,
           UpdatePopupRules.shouldShow(release, dismissedBuild: defaults.integer(forKey: Self.dismissedKey)) {
            popup = release
        }
    }

    /// Право на бету по свежему /me. Не вошли или сессии больше нет — права нет; сервер выключен, лёг или ответил
    /// не то — `serverDown` (никакого тихого перехода на релиз).
    private static func betaAccess(_ account: AccountStore) async -> UpdateBetaAccess {
        guard account.signedIn else { return .denied }
        do {
            try await account.refreshMe()
        } catch let error as APIError where error.endsSession {
            return .denied
        } catch {
            return .serverDown
        }
        return UpdateFeed.betaAccess(channels: account.user?.buildChannels, serverReachable: true)
    }

    static var requiresSignedUpdates: Bool {
        do { return try SignedUpdateVerifier.configuration() != nil }
        catch { return true }
    }

    static func signedRelease() async throws -> UpdateRelease? {
        guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
        guard let verifier = try SignedUpdateVerifier.configuration(),
              let installed = installedBuild, installed > 0 else { throw SelfUpdateError.badSignature }
        let account = AccountStore.shared
        let accountID = account.user?.id
        let channel = currentChannel
        let token = account.sessionToken
        let url = UpdateFeed.signedURL(channel: channel, lang: currentLang().rawValue, installed: installed)
        let reply = await fetch(url, token: token, signed: true)
        guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
        // пока шёл запрос, сменили аккаунт, сессию или канал: ответ про другую область, подпись тут ни при чём
        guard account.user?.id == accountID, account.sessionToken == token, currentChannel == channel else {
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
        try SignedUpdateReplayStore.shared.accept(verified, accountID: accountID, channel: channel, installedBuild: installed)
        guard verified.build != installed else { return nil }
        let stamp = Bundle.main.object(forInfoDictionaryKey: "SonarReleaseAt") as? String
        if !verified.pinned, let own = stamp.flatMap(Int.init), verified.publishedAt <= own * 1000 { return nil }
        return UpdateRelease(build: verified.build, version: body["version"] as? String, title: nil,
                             pageURL: url, notes: body["notes"] as? String ?? "", downloadURL: verified.downloadURL,
                             isRequired: verified.mandatory, signed: verified)
    }

    static var currentChannel: String {
        UpdateFeed.channel(setting: SettingsStore.shared.string("update.channel"),
                           allowed: UpdateFeed.allowedChannels(AccountStore.shared.buildChannels))
    }

    /// «Позже» — больше не показывать всплывашку для этой сборки (бейдж остаётся). Обязательную сборку не запоминаем.
    func dismissPopup() {
        if let popup, UpdatePopupRules.remembersOnDismiss(popup) { defaults.set(popup.build, forKey: Self.dismissedKey) }
        popup = nil
    }

    func loadArchive() async {
        if let entries = await loadChangelog(fromServer: true) { archive = entries }
        else if archive == nil { archive = [] }
    }

    /// История сборок: сначала наш сервер (репо закроют — GitHub пропадёт), не ответил или записей нет — прежний путь
    /// через `changelog.json` на GitHub. `fromServer: false` — канал dev: только GitHub.
    private func loadChangelog(fromServer: Bool) async -> [ChangelogEntry]? {
        if fromServer, let entries = await loadServerHistory() {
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
        let client = APIClient(base: base, token: account.sessionToken)
        let query = [("channel", channel), ("lang", currentLang().rawValue)]
        guard let data = try? await client.data("GET", "updates/ios/history", query: query) else { return nil }
        return ChangelogEntry.parseServerHistory(data)
    }

    /// Параметр-метка мимо кэша CDN raw.githubusercontent (~5 мин): только что объявленная сборка видна сразу.
    /// `token` — сессия Sonar, только своему серверу (`Authorization: Bearer`: бета и сборки с аудиторией); GitHub её не видит.
    private static func fetch(_ url: URL, token: String? = nil, signed: Bool = false) async -> (Data, Int)? {
        var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        var items = components?.queryItems ?? []
        items.append(URLQueryItem(name: "t", value: String(Int(Date().timeIntervalSince1970))))
        components?.queryItems = items
        var request = URLRequest(url: components?.url ?? url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let token, url.host == "try-sonar.ru" { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        let session = signed ? URLSession(configuration: Net.configuration(), delegate: SignedUpdateRedirectPolicy(), delegateQueue: nil) : .shared
        defer { if signed { session.finishTasksAndInvalidate() } }
        guard let (data, response) = try? await session.data(for: request) else { return nil }
        return (data, (response as? HTTPURLResponse)?.statusCode ?? 0)
    }
}
