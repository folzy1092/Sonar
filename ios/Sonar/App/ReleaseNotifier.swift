import BackgroundTasks
import CryptoKit
import Foundation
import Observation
// UNNotificationSettings не Sendable, а `notificationSettings()` зовём из nonisolated-метода — без
// @preconcurrency строгая проверка Swift 6 валит сборку (CI 8f9fb9e / d973a4b).
@preconcurrency import UserNotifications

/// «Новинки исполнителей» на iPhone — как ПК `lib/new-releases.svelte.ts`, но вместо тоста — уведомление.
/// Фоновое обновление iOS (`BGAppRefreshTask`, `SonarApp` `.backgroundTask`; просим раз в 3 ч, когда
/// именно — решает iOS) и открытие Sonar, если с прошлой проверки прошло 3 ч: ядро собирает ленту
/// (`MusicCore.releaseFeed`), про свежие за неделю, которых ещё не видели, — локальное уведомление
/// «У … вышел «…»» (без APNs; с сервером — пуши). Тап: альбом открывается (`sonar://album/<ref>`),
/// трек играет (`sonar://track/<ref>`, трек — из сохранённой ленты).
/// Выключатель — Система → Общее → «Новинки исполнителей» (`notify.releases`, общий ключ с ПК).
/// Android-зеркало — `android/app/src/main/java/com/folzy/sonar/core/home/ReleaseNotifier.kt` (WorkManager вместо
/// `BGAppRefreshTask`): правила менять в обоих местах.
@MainActor
@Observable
final class ReleaseNotifier {
    static let shared = ReleaseNotifier()
    static let key = "notify.releases"
    static let interval: TimeInterval = 3 * 3600
    /// Больше уведомлений (записей: альбом — одна) за одну проверку не шлём — остальное и так в «Релизах» на Главной.
    static let maxNotices = 3
    private static let checkedKey = "sonar.releases.checked_at"

    /// Id фоновой задачи — из Info.plist: при своей подписи `BundlePreparer` меняет префикс bundle id,
    /// а id, которого нет в Info.plist, iOS не запустит.
    nonisolated static let taskID: String =
        (Bundle.main.object(forInfoDictionaryKey: "BGTaskSchedulerPermittedIdentifiers") as? [String])?
            .first { $0.hasSuffix(".releases") } ?? "com.folzy.sonar.releases"

    /// Ссылка из тапа по уведомлению — её забирает `SonarApp` (там роутер).
    var pendingURL: URL?

    @ObservationIgnored private var feed: [ReleaseItem] = []
    @ObservationIgnored private var checking = false
    @ObservationIgnored private var afterPageAt: Date?
    @ObservationIgnored private let defaults = UserDefaults.standard
    @ObservationIgnored private var activeScope = ""
    private var scope: String {
        let owner = SettingsStore.shared.releaseOwner
        return SHA256.hash(data: Data(owner.utf8)).map { String(format: "%02x", $0) }.joined()
    }
    private func file(_ id: String) -> URL {
        let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return root.appendingPathComponent("Sonar/releases-" + id + ".json")
    }
    private func loadOwner() {
        let id = scope
        guard activeScope != id else { return }
        activeScope = id
        afterPageAt = nil
        feed = (try? JSONDecoder().decode([ReleaseItem].self, from: Data(contentsOf: file(id)))) ?? []
    }

    private init() {}

    /// Из `SonarApp.init`: делегат ставится до конца запуска — иначе тап по уведомлению,
    /// которое разбудило Sonar с нуля, потеряется.
    nonisolated static func installDelegate() {
        UNUserNotificationCenter.current().delegate = NotificationTap.shared
    }

    /// Следующая фоновая проверка — не раньше чем через 3 ч.
    func schedule() {
        guard SettingsStore.shared.bool(Self.key) else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.taskID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: Self.interval)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            CrashLog.note("новинки: фоновая проверка не запланирована — \(error.localizedDescription)")
        }
    }

    /// Sonar на экране: проверить, если с прошлого раза прошло 3 ч, и запланировать фоновую.
    func checkIfStale(now: Date = Date()) async {
        schedule()
        await askQuietly()
        let last = defaults.double(forKey: Self.checkedKey + scope)
        guard now.timeIntervalSince1970 - last >= Self.interval else { return }
        await check(now: now)
    }

    /// Фоновое обновление iOS (`SonarApp` `.backgroundTask`): сразу просим следующее, потом проверяем.
    func runInBackground() async {
        schedule()
        await check()
    }

    /// Выключатель в настройках: включили — спросить разрешение на уведомления (только тут, не при запуске).
    func setEnabled(_ on: Bool) async {
        SettingsStore.shared.set(Self.key, on)
        guard on else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.taskID)
            return
        }
        do {
            _ = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
        } catch {
            CrashLog.note("новинки: нет разрешения на уведомления — \(error.localizedDescription)")
        }
        schedule()
        await check()
    }

    /// Собрать ленту, про новые свежие — уведомить, запомнить отправленные как «уведомили». `fresh` — после «потянуть вниз» на
    /// странице исполнителя (COMMUNITY Э9): мимо `URLCache`, чтобы выложенное минуту назад сразу попало в ленту.
    func check(now: Date = Date(), fresh bypass: Bool = false) async {
        guard SettingsStore.shared.bool(Self.key), !checking, !OfflineFlag.isOn else { return }
        let stamp = AccountStore.shared.sessionStamp
        let id = scope
        checking = true
        defer { checking = false }
        let artists = Self.artistRefs()
        guard !artists.isEmpty else { return }
        let fresh = await HTTP.$fresh.withValue(bypass) { await MusicCore.shared.releaseFeed(artists: artists) }
        // сеть не ответила (или Keychain заперт в фоне) — проверка не считается сделанной
        guard !fresh.isEmpty, !Task.isCancelled, stamp == AccountStore.shared.sessionStamp,
              id == scope, SettingsStore.shared.bool(Self.key), !OfflineFlag.isOn, Set(artists) == Set(Self.artistRefs()) else { return }
        loadOwner()
        defaults.set(now.timeIntervalSince1970, forKey: Self.checkedKey + id)
        feed = fresh
        save()
        migrateLegacyMemory()
        let seen = memory(ReleaseMemory.seenKey)
        let toasted = memory(ReleaseMemory.toastedKey)
        // одна запись на альбом / на треки исполнителя за день; помним ключ записи (и строки ленты — старая память
        // по ref тоже узнаётся): дописанные позже в альбом треки повторно не напоминают.
        // Уведомление телефона = тост ПК: о чём ПК уже сказал или что открыл в колокольчике (память едет синком),
        // второй раз не говорим
        let pending = ReleaseMath.groupsToNotify(fresh, seen: seen, toasted: toasted, now: now, limit: Self.maxNotices)
        guard !pending.isEmpty else { return }
        // «увидел» телефон не пишет — это колокольчик ПК; «уведомили» — только то, что реально отправлено: без
        // разрешения на уведомления или при сбое запись остаётся новой, и ПК не теряет свой колокольчик и тост
        let sent = await post(pending, stamp: stamp, id: id)
        guard stamp == AccountStore.shared.sessionStamp, id == scope, !sent.isEmpty else { return }
        setMemory(ReleaseMemory.toastedKey, ReleaseMath.toastedAfter(sent: sent, toasted: memory(ReleaseMemory.toastedKey),
                                                                     limit: ReleaseMemory.limit))
    }

    /// Память «увидел / уведомили» — настройка, общая с ПК (`notify.releases_seen` / `_toasted`, JSON-массив строкой).
    /// Лента открывается вручную и не запрашивает разрешения на уведомления.
    func missed() async -> [ReleaseGroup] {
        let stamp = AccountStore.shared.sessionStamp
        let artists = Self.artistRefs()
        guard !artists.isEmpty, !OfflineFlag.isOn else { return [] }
        let rows = await MusicCore.shared.releaseFeed(artists: artists)
        guard !OfflineFlag.isOn, stamp == AccountStore.shared.sessionStamp, Set(artists) == Set(Self.artistRefs()), !Task.isCancelled else { return [] }
        let now = Date()
        return ReleaseMath.group(rows.filter { ReleaseMath.isFresh($0.released, now: now) })
    }

    var viewed: Set<String> { Set(memory(ReleaseMemory.seenKey)) }

    func markViewed(_ groups: [ReleaseGroup]) {
        guard !groups.isEmpty else { return }
        let keys = groups.flatMap(ReleaseMath.groupMarks)
        setMemory(ReleaseMemory.seenKey, ReleaseMath.remember(keys, in: memory(ReleaseMemory.seenKey), limit: ReleaseMemory.limit))
    }

    private func memory(_ key: String) -> [String] {
        ReleaseMemory.decode(SettingsStore.shared.string(key))
    }

    private func setMemory(_ key: String, _ list: [String]) {
        let raw = ReleaseMemory.encode(list)
        if SettingsStore.shared.string(key) != raw { SettingsStore.shared.set(key, .string(raw)) }
    }

    /// Один раз: прежняя память из `UserDefaults` (`sonar.releases.seen`) переезжает в настройки как «уведомили» (раньше
    /// она писалась ровно при уведомлении; «увидел» — это колокольчик ПК, телефон его не пишет) — и стирается.
    private func migrateLegacyMemory() {
        guard SettingsStore.shared.releaseOwner == "guest", let old = defaults.stringArray(forKey: ReleaseMemory.legacySeenKey) else { return }
        setMemory(ReleaseMemory.toastedKey, ReleaseMath.remember(old, in: memory(ReleaseMemory.toastedKey), limit: ReleaseMemory.limit))
        defaults.removeObject(forKey: ReleaseMemory.legacySeenKey)
    }

    /// После «потянуть вниз» на странице исполнителя (COMMUNITY Э9): лента мимо кэшей, но не чаще раза в 5 минут —
    /// это запросы ко всем любимым исполнителям.
    func checkAfterPage(now: Date = Date()) async {
        loadOwner()
        guard ReleaseMath.afterPageDue(last: afterPageAt, now: now) else { return }
        afterPageAt = now
        await check(now: now, fresh: true)
    }

    /// Трек из последней ленты — сыграть по тапу на уведомление.
    func track(_ ref: String) -> Track? {
        loadOwner()
        return feed.first { $0.ref == ref }?.track
    }

    /// Ссылка уведомления: альбом — открыть, трек — сыграть.
    nonisolated static func link(_ item: ReleaseItem) -> URL? {
        link(host: item.kind == .album ? "album" : "track", ref: item.ref)
    }

    /// Ссылка уведомления о записи: альбом — страница, иначе (`ref` — первый трек) трек играет.
    nonisolated static func link(_ group: ReleaseGroup) -> URL? {
        link(host: group.kind == .album ? "album" : "track", ref: group.ref)
    }

    private nonisolated static func link(host: String, ref: String) -> URL? {
        guard let encoded = ref.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) else { return nil }
        return URL(string: "sonar://\(host)/\(encoded)")
    }

    /// Слово при числе, как ПК `tracksText`: «8 треков».
    private static func tracksText(_ n: Int) -> String {
        "\(n) " + tn(n, "трек", "трека", "треков")
    }

    /// Текст уведомления, как ПК `releaseText`: альбом — «вышел альбом · N треков», пачка за день — «выложил N треков»,
    /// один релиз — «вышел «…»».
    static func text(_ group: ReleaseGroup) -> String {
        if group.kind == .album, group.count > 1 {
            return t("У {artist} вышел альбом «{title}» · {n}",
                     ["artist": group.artist, "title": group.title, "n": tracksText(group.count)])
        }
        if group.kind == .tracks {
            return t("{artist} выложил {n}", ["artist": group.artist, "n": tracksText(group.count)])
        }
        return t("У {artist} вышел «{title}»", ["artist": group.artist, "title": group.title])
    }

    // MARK: - Внутри

    /// Исполнители, как ПК `release_artist_refs_for` (TASTE_AUTO §2.5): подписки + артисты оттенков с долей ≥ 2 % +
    /// «Чаще»; «Реже» и «Никогда» — никогда. Так артист с одним случайным лайком не зовёт каждый день.
    private static func artistRefs() -> [String] {
        let prefs = SettingsStore.shared.artistPrefs
        let log = PlayLog.shared
        let src = TasteSources.build(rows: log.recommendationRows, tracks: log.tracks, liked: LibraryStore.shared.liked,
                                     signals: PlayHistory.shared.recommendationSignals, now: Date())
        let view = TasteShades.view(src.artists, src.edges, prefs: prefs)
        if view.total >= TasteShades.minPlays {
            let allow = TasteShades.releaseKeys(view, prefs: prefs, follows: [])
            let block = Set(prefs.filter { $0.value.level == .less || $0.value.level == .never }.keys)
            var counts: [String: Int] = [:]
            for row in log.recommendationRows { counts[row.ref, default: 0] += 1 }
            let heard = log.tracks.values.sorted { (counts[$0.ref] ?? 0) > (counts[$1.ref] ?? 0) }
            return TasteShades.releaseRefs(saved: PlaylistStore.shared.artists.map { ($0.artist.ref, $0.artist.name) },
                                           tracks: heard + LibraryStore.shared.liked, allow: allow, block: block,
                                           limit: MusicCore.releaseArtistLimit)
        }
        // истории почти нет — как раньше: сохранённые и артисты Любимых
        var refs = PlaylistStore.shared.artists.map(\.artist.ref)
        let fromLiked = WaveMath.favoriteArtistRefs(liked: LibraryStore.shared.liked, recent: [],
                                                    limit: MusicCore.releaseArtistLimit)
        for ref in fromLiked where !refs.contains(ref) { refs.append(ref) }
        return refs
    }

    /// Выключатель по умолчанию включён, а спрашивать при запуске нельзя — до явного «да» уведомления
    /// приходят тихо, в Центр уведомлений (provisional, без окна-вопроса).
    private func askQuietly() async {
        guard SettingsStore.shared.bool(Self.key) else { return }
        let center = UNUserNotificationCenter.current()
        guard await center.notificationSettings().authorizationStatus == .notDetermined else { return }
        _ = try? await center.requestAuthorization(options: [.alert, .sound, .badge, .provisional])
    }

    /// Одно уведомление на запись (альбом из 8 треков — одно); `groups` — уже не больше `maxNotices`
    /// (`ReleaseMath.groupsToNotify`). Возвращает записи, по которым уведомление реально добавлено.
    private func post(_ groups: [ReleaseGroup], stamp: AccountStore.SessionStamp, id: String) async -> [ReleaseGroup] {
        let center = UNUserNotificationCenter.current()
        let status = await center.notificationSettings().authorizationStatus
        guard status == .authorized || status == .provisional || status == .ephemeral else { return [] }
        var sent: [ReleaseGroup] = []
        for group in groups {
            guard stamp == AccountStore.shared.sessionStamp, id == scope, !Task.isCancelled,
                  SettingsStore.shared.bool(Self.key), !OfflineFlag.isOn else { break }
            let content = UNMutableNotificationContent()
            content.title = t("Новинки")
            content.body = Self.text(group)
            content.sound = .default
            content.threadIdentifier = "releases"
            if let url = Self.link(group) { content.userInfo = ["url": url.absoluteString] }
            do {
                let identifier = "release-" + id + "-" + group.key
                try await center.add(UNNotificationRequest(identifier: identifier, content: content, trigger: nil))
                guard stamp == AccountStore.shared.sessionStamp, scope == id else {
                    center.removeDeliveredNotifications(withIdentifiers: [identifier])
                    break
                }
                sent.append(group)
            } catch {
                CrashLog.note("новинки: уведомление не показано — \(error.localizedDescription)")
            }
        }
        return sent
    }

    private func save() {
        let file = file(activeScope)
        guard let data = try? JSONEncoder().encode(feed) else { return }
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
        } catch {
            CrashLog.note("новинки: лента не сохранена — \(error.localizedDescription)")
        }
    }
}

/// Память «Новинок» в настройках — формат ПК (`lib/new-releases.svelte.ts`): массив строк (ключи записей `album:<ref>` /
/// `day:…` и ref строк ленты), до 300, выпадают самые старые. На телефоне настройка лежит JSON-строкой, синк
/// переводит её в массив и обратно (`SettingsSyncAdapter`). Чистые функции, без изоляции.
enum ReleaseMemory {
    static let seenKey = "notify.releases_seen"
    static let toastedKey = "notify.releases_toasted"
    static let keys: Set<String> = [seenKey, toastedKey]
    /// Прежнее место памяти телефона (`UserDefaults`) — переезжает в настройки один раз.
    static let legacySeenKey = "sonar.releases.seen"
    /// Как ПК `SEEN_MAX`.
    static let limit = 300

    /// Массив с ПК или строка с телефона → список; не строки и мусор отбрасываются, повторы убираются.
    static func parse(_ json: JSONValue?) -> [String] {
        switch json {
        case let .array(items)?:
            return ReleaseMath.remember(items.compactMap { $0.string }, in: [], limit: limit)
        case let .string(raw)?:
            return decode(raw)
        default:
            return []
        }
    }

    /// Разбор строки с JSON-массивом. Мусор — пустой список.
    static func decode(_ raw: String) -> [String] {
        guard let data = raw.data(using: .utf8), let json = try? JSONValue(data: data), json.array != nil else { return [] }
        return parse(json)
    }

    /// Массив для синка — тот же вид, что пишет ПК.
    static func json(_ list: [String]) -> JSONValue {
        .array(list.map { JSONValue.string($0) })
    }

    /// Строка для `SettingValue.string` на телефоне.
    static func encode(_ list: [String]) -> String {
        guard let data = try? JSONEncoder().encode(list) else { return "[]" }
        return String(decoding: data, as: UTF8.self)
    }
}

/// Делегат уведомлений: показываются и при открытом Sonar, тап — ссылка в `ReleaseNotifier.pendingURL`.
final class NotificationTap: NSObject, UNUserNotificationCenterDelegate, Sendable {
    static let shared = NotificationTap()

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async
        -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        guard let raw = response.notification.request.content.userInfo["url"] as? String,
              let url = URL(string: raw) else { return }
        await MainActor.run { ReleaseNotifier.shared.pendingURL = url }
    }
}
