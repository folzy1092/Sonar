import CryptoKit
import Foundation

/// Короткая ссылка «Поделиться» (docs/PACK_1.md §2): код у сервера `POST /api/share` — тело как хэш длинной ссылки
/// (`ShareLinkCodec.body`). Не вошли, офлайн или сервер не ответил за 4 с — `nil`, и делимся длинной ссылкой.
/// Как ПК `lib/share.ts` `shareLinkShort`.
enum ShareLinkClient {
    struct Answer: Decodable {
        let code: String
    }

    static let timeout: Duration = .seconds(4)

    @MainActor
    static func code(for data: ShareData) async -> String? {
        let account = AccountStore.shared
        guard !OfflineFlag.isOn, let base = account.apiBaseURL, let token = account.sessionToken,
              let raw = ShareLinkCodec.body(data), let json = try? JSONValue(data: raw) else { return nil }
        let client = APIClient(base: base, token: token)
        return await withTaskGroup(of: String?.self) { group in
            group.addTask {
                let answer = try? await client.send("POST", "share", body: json, as: Answer.self)
                return answer.flatMap { ShareLinkCodec.validCode($0.code) ? $0.code : nil }
            }
            group.addTask {
                try? await Task.sleep(for: ShareLinkClient.timeout)
                return nil
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }

    // MARK: - Быстрая ссылка на трек («Поделиться» в меню трека)

    /// Сколько меню трека ждёт код до открытия листа: дальше — длинная ссылка с честной подписью.
    /// Как `QUICK_WAIT_MS` в `windows/src/lib/share.ts`.
    static let quickTimeout: Duration = .milliseconds(1500)

    /// Чем кончился быстрый запрос кода.
    struct Quick: Equatable, Sendable {
        var code: String?
        /// Запрос был возможен: вошёл в аккаунт, не офлайн, у трека есть данные ссылки.
        var asked: Bool
        var short: Bool { code != nil }
        /// Вошёл и онлайн, а кода нет (ошибка или таймаут) — длинную ссылку надо объяснить. Офлайн и без входа
        /// длинная — ожидаемо, молча.
        var failed: Bool { asked && code == nil }
    }

    /// `userId:ref` трека → код короткой ссылки; живёт до перезапуска или выхода из аккаунта (`clearCodes`). Код стабилен
    /// по `src` + id (сервер), но принадлежит аккаунту: без входа кэш не читаем и не пишем, у другого пользователя
    /// чужие коды не отдаём. Как `codeCache` на ПК (`lib/share.ts`).
    @MainActor private static var codeCache: [String: String] = [:]

    private static func storageKey(ref: String, userId: String) -> String { "\(userId):\(ref)" }

    @MainActor
    static func cachedCode(ref: String, userId: String) -> String? { codeCache[storageKey(ref: ref, userId: userId)] }

    /// Выход из аккаунта (`AccountStore.signedOut`) и тесты: коды прежнего пользователя забываем.
    @MainActor
    static func clearCodes() {
        codeCache = [:]
        ListCodeCache.shared.clear()
        ListShareFlow.forgetInflight()
    }

    /// Кто сейчас в аккаунте; `nil` — не вошёл (кэш не трогаем).
    @MainActor
    static func signedInUserId() -> String? {
        let account = AccountStore.shared
        return account.signedIn ? account.user?.id : nil
    }

    /// Ref трека, с которого делились (`src:id`).
    static func cacheKey(_ data: ShareData) -> String? {
        data.ids[data.src].map { "\(data.src):\($0)" }
    }

    /// Поздний код ложится в кэш, только если он валиден и в аккаунте всё ещё тот же пользователь, что при запросе.
    @MainActor
    private static func storeCode(_ code: String, ref: String, userId: String, currentUserId: @MainActor () -> String?) {
        guard ShareLinkCodec.validCode(code), currentUserId() == userId else { return }
        codeCache[storageKey(ref: ref, userId: userId)] = code
    }

    /// Код у сервера по данным (`POST /api/share`); нет входа, офлайн или нечего слать — nil (запрос невозможен).
    @MainActor
    private static func fetcher(for data: ShareData) -> (@Sendable () async -> String?)? {
        let account = AccountStore.shared
        guard !OfflineFlag.isOn, let base = account.apiBaseURL, let token = account.sessionToken,
              let raw = ShareLinkCodec.body(data), let json = try? JSONValue(data: raw) else { return nil }
        let client = APIClient(base: base, token: token)
        return {
            let answer = try? await client.send("POST", "share", body: json, as: Answer.self)
            return answer.flatMap { ShareLinkCodec.validCode($0.code) ? $0.code : nil }
        }
    }

    /// Разовая отдача результата гонки «код или таймер»: continuation резюмится ровно один раз.
    @MainActor
    private final class Once {
        private var continuation: CheckedContinuation<String?, Never>?
        var timer: Task<Void, Never>?

        init(_ continuation: CheckedContinuation<String?, Never>) {
            self.continuation = continuation
        }

        func finish(_ value: String?, reason: String? = nil) {
            guard let continuation = continuation else { return }
            self.continuation = nil
            if let reason { CrashLog.note("share: long link / " + reason) }
            timer?.cancel()
            continuation.resume(returning: value)
        }
    }

    /// Код из кэша — сразу; иначе у сервера, не дольше `wait`. Запрос не отменяется по таймауту: пришёл позже —
    /// код всё равно ложится в кэш (если аккаунт тот же), и повторное нажатие даёт короткую ссылку сразу.
    /// Гонка — на `withCheckedContinuation`, а не на группе задач: группа ждала бы и запрос, и таймаут не работал бы.
    @MainActor
    static func resolveCode(
        ref: String,
        userId: String,
        wait: Duration,
        currentUserId: @escaping @MainActor () -> String?,
        fetch: @escaping @Sendable () async -> String?
    ) async -> String? {
        if let hit = cachedCode(ref: ref, userId: userId) { return hit }
        return await withCheckedContinuation { (continuation: CheckedContinuation<String?, Never>) in
            let once = Once(continuation)
            Task { @MainActor in
                let code = await fetch()
                guard let code = code, ShareLinkCodec.validCode(code) else {
                    once.finish(nil, reason: "error")
                    return
                }
                ShareLinkClient.storeCode(code, ref: ref, userId: userId, currentUserId: currentUserId)
                once.finish(code)
            }
            once.timer = Task { @MainActor in
                try? await Task.sleep(for: wait)
                once.finish(nil, reason: "timeout")
            }
        }
    }

    /// Быстрый код для листа «Поделиться» треком: данные только самого трека (без двойников).
    @MainActor
    static func quickCode(for data: ShareData, wait: Duration = ShareLinkClient.quickTimeout) async -> Quick {
        await quickCode(for: data, userId: signedInUserId(), currentUserId: { signedInUserId() }, wait: wait,
                        fetch: fetcher(for: data))
    }

    /// То же с подставленными зависимостями (тесты). Не вошёл — запрос невозможен, кэш не читаем.
    @MainActor
    static func quickCode(
        for data: ShareData,
        userId: String?,
        currentUserId: @escaping @MainActor () -> String?,
        wait: Duration,
        fetch: (@Sendable () async -> String?)?
    ) async -> Quick {
        guard let userId else { CrashLog.note("share: long link / signed-out"); return Quick(code: nil, asked: false) }
        guard let ref = cacheKey(data) else { return Quick(code: nil, asked: false) }
        if let hit = cachedCode(ref: ref, userId: userId) { return Quick(code: hit, asked: true) }
        guard let fetch else { CrashLog.note("share: long link / offline-or-unavailable"); return Quick(code: nil, asked: false) }
        let code = await resolveCode(ref: ref, userId: userId, wait: wait, currentUserId: currentUserId, fetch: fetch)
        return Quick(code: code, asked: true)
    }

    /// Фон после открытия листа: данные с двойниками — повторный `POST /share`. Сервер по ключу выбранного сервиса
    /// вернёт тот же код и обновит данные ссылки. Лучшее усилие: сбой — строка в журнал, ссылка уже у пользователя.
    @MainActor
    static func enrich(_ data: ShareData) async {
        guard let userId = signedInUserId(), let ref = cacheKey(data), let fetch = fetcher(for: data) else { return }
        guard let code = await fetch() else {
            CrashLog.warn("«Поделиться»: данные с двойниками серверу не ушли")
            return
        }
        storeCode(code, ref: ref, userId: userId, currentUserId: { signedInUserId() })
    }

    /// Плейлист или альбом (docs/PACK_2.md §7): у списка длинной ссылки нет, поэтому ошибку показываем, а не прячем.
    enum ListFailure: Error, Equatable {
        case offline, signedOut, timeout
        case server(String)
    }

    static let listTimeout: Duration = .seconds(8)

    enum ListIntent { case album, publish, update }

    @MainActor
    static func listClient() throws -> APIClient {
        let account = AccountStore.shared
        if OfflineFlag.isOn { throw ListFailure.offline }
        guard account.signedIn, let base = account.apiBaseURL, let token = account.sessionToken else { throw ListFailure.signedOut }
        return APIClient(base: base, token: token)
    }

    @MainActor
    static func listCode(body: JSONValue, intent: ListIntent) async -> Result<String, ListFailure> {
        do {
            return await sendListCode(body: body, intent: intent, client: try listClient())
        } catch {
            return .failure(error as? ListFailure ?? .signedOut)
        }
    }

    /// Автообновление вправе только заменить снимок действующей ссылки. После отзыва
    /// новая публикация возможна лишь по явному действию с карточки.
    static func sendListCode(body original: JSONValue, intent: ListIntent, client: APIClient) async -> Result<String, ListFailure> {
        guard client.token != nil else { return .failure(.signedOut) }
        guard case var .object(fields) = original,
              original["kind"].string == (intent == .album ? "album" : "playlist") else { return .failure(.server("bad_kind")) }
        fields.removeValue(forKey: "publish")
        fields.removeValue(forKey: "update")
        switch intent {
        case .album: break
        case .publish: fields["publish"] = .bool(true)
        case .update:
            guard let source = original["source"].string, ListShare.liveSource(ListShare.playlistID(ofSource: source)) == source
            else { return .failure(.server("bad_source")) }
            fields["update"] = .bool(true)
        }
        let body = JSONValue.object(fields)
        return await withTaskGroup(of: Result<String, ListFailure>?.self) { group in
            group.addTask {
                do {
                    let answer = try await client.send("POST", "share", body: body, as: Answer.self)
                    return ShareLinkCodec.validCode(answer.code) ? .success(answer.code) : .failure(.server("bad_code"))
                } catch let e as APIError {
                    return .failure(e.isUnauthorized ? .signedOut : .server(e.message))
                } catch {
                    return .failure(.server(error.localizedDescription))
                }
            }
            group.addTask {
                try? await Task.sleep(for: ShareLinkClient.listTimeout)
                return nil
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first ?? .failure(.timeout)
        }
    }

    /// Альбом можно переоткрыть из кэша. Для плейлиста код после отзыва может измениться.
    @MainActor
    static func shareList(body: JSONValue) async -> ListShareOutcome {
        guard body["kind"].string == "album" else { return .failed(.server("bad_kind")) }
        return await ListShareFlow.share(
            body: body, userId: signedInUserId(), cache: .shared, wait: ListShareFlow.firstWait,
            currentUserId: { signedInUserId() },
            fetch: { await listCode(body: body, intent: .album) },
            onCode: {})
    }

    static func lookup(source: String, client: APIClient) async throws -> String? {
        guard client.token != nil else { throw ListFailure.signedOut }
        guard ListShare.liveSource(ListShare.playlistID(ofSource: source)) == source else { throw ListFailure.server("bad_source") }
        let answer = try await client.send("POST", "share/p/lookup", body: ["source": source], as: JSONValue.self)
        guard case let .object(fields) = answer, let code = fields["code"] else { throw ListFailure.server("bad_response") }
        if case .null = code { return nil }
        guard let value = code.string, ShareLinkCodec.validCode(value) else { throw ListFailure.server("bad_code") }
        return value
    }

    static let revoked = Notification.Name("sonar.playlist.revoked")

    static func revoke(code: String, client: APIClient) async throws {
        guard client.token != nil else { throw ListFailure.signedOut }
        guard ShareLinkCodec.validCode(code) else { throw ListFailure.server("bad_code") }
        let answer = try await client.send("DELETE", "share/p/\(code)", as: JSONValue.self)
        guard case .bool(true) = answer["ok"] else { throw ListFailure.server("bad_response") }
    }

    /// Чем кончилось открытие `/p/<код>`: снимок, такого кода нет или сервер не ответил.
    enum Opened: Equatable {
        case ready(ListShare.Snapshot)
        /// Плейлист из профиля есть, но в нём 0 треков — пустое состояние, не ошибка.
        case empty
        case missing, offline, failed
    }

    /// Открытый плейлист из профиля друга (FIXES Э5в §1): `GET /public/users/{ник}/playlists/{id}` → тот же снимок, что
    /// у ссылки, автор — ник, `total` — сколько треков всего.
    @MainActor
    static func openProfileList(owner: String, id: String) async -> Opened {
        if OfflineFlag.isOn { return .offline }
        guard FriendsCore.validNick(owner), !id.isEmpty, let base = AccountStore.shared.apiBaseURL else { return .missing }
        let client = APIClient(base: base, token: AccountStore.shared.sessionToken)
        let safeID = id.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? id
        do {
            let raw = try await client.send("GET", "public/users/\(FriendsCore.pathNick(owner))/playlists/\(safeID)", as: JSONValue.self)
            guard case var .object(o) = raw else { return .failed }
            // 0 треков — это пустой плейлист, а не битый ответ
            if raw["tracks"].items.isEmpty, raw["name"].string?.isEmpty == false { return .empty }
            o["kind"] = .string("playlist")
            o["by"] = .string(owner)
            // `total` — всегда: приложение режет список до 200 (`tracksMax`), а сервер ставит `truncated` только за 1000.
            // Лишнего не будет: `ListShare.snapshot` оставляет `total` только если он больше показанных треков
            if let count = raw["track_count"].number, count.isFinite, count < 1e9 {
                o["total"] = .int(Int(count))
            }
            return ListShare.snapshot(.object(o)).map(Opened.ready) ?? .failed
        } catch let e as APIError where e.status == 404 {
            return .missing
        } catch {
            return .failed
        }
    }

    /// Снимок `GET /api/share/p/<код>` — без входа, страница публичная.
    @MainActor
    static func openList(code: String) async -> Opened {
        if OfflineFlag.isOn { return .offline }
        guard ShareLinkCodec.validCode(code) else { return .missing }
        guard let base = AccountStore.shared.apiBaseURL else { return .failed }
        let client = APIClient(base: base, token: AccountStore.shared.sessionToken)
        return await readList(code: code, client: client)
    }

    static func readList(code: String, client: APIClient) async -> Opened {
        guard ShareLinkCodec.validCode(code) else { return .missing }
        do {
            let raw = try await client.send("GET", "share/p/\(code)", as: JSONValue.self)
            return ListShare.snapshot(raw).map(Opened.ready) ?? .failed
        } catch let e as APIError where [403, 404, 410].contains(e.status) {
            return .missing
        } catch {
            return .failed
        }
    }

    /// Не считаем временную ошибку сети или старую версию сервера отзывом ссылки.
    static func unavailable(code: String, client: APIClient) async -> Bool {
        guard ShareLinkCodec.validCode(code) else { return true }
        do {
            try await client.call("HEAD", "share/p/\(code)")
            return false
        } catch let error as APIError {
            return [403, 404, 410].contains(error.status)
        } catch { return false }
    }

}

// MARK: - «Поделиться» плейлистом: кэш кода и быстрый ответ

/// Чем кончилось «Поделиться» списком. Лист со ссылкой открывается только на `ready`; `slow` и `failed` — fallback.
enum ListShareOutcome: Equatable, Sendable {
    /// Короткая ссылка готова: из кэша (`cached`) или от сервера в пределах порога.
    case ready(code: String, cached: Bool)
    /// Код не пришёл за `firstWait`; запрос идёт дальше, пришедший код ляжет в кэш, но лист уже не откроется.
    case slow
    /// Офлайн, без входа или ошибка сервера.
    case failed(ShareLinkClient.ListFailure)
}

/// Номерок попытки «Поделиться» на кнопке: поздний ответ или ответ после ухода с экрана не должен ничего показать.
/// `claim` принимает ответ только свежей попытки и сразу закрывает её.
struct ShareAttemptGate: Equatable, Sendable {
    private(set) var current = 0

    mutating func begin() -> Int {
        current += 1
        return current
    }

    mutating func invalidate() { current += 1 }

    func isCurrent(_ ticket: Int) -> Bool { ticket == current }

    mutating func claim(_ ticket: Int) -> Bool {
        guard isCurrent(ticket) else { return false }
        current += 1
        return true
    }
}

/// Коды коротких ссылок на списки: в памяти и в `UserDefaults`, ключ с id пользователя. Живой список (`source: pl:<id>`)
/// — ключ (пользователь, source): сервер отдаёт один код навсегда, состав обновляет каждая отправка. Снимок без
/// `source` — ключ (пользователь, хеш тела): изменённый список — другой ключ, старый код ему не отдаём.
/// Выход из аккаунта — `ShareLinkClient.clearCodes`.
@MainActor
final class ListCodeCache {
    static let shared = ListCodeCache()

    nonisolated static let storageKey = "sonar.list_share_codes"
    /// Сколько кодов помним (новые вытесняют старые).
    nonisolated static let limit = 300

    private struct Entry: Codable, Equatable {
        var key: String
        var code: String
    }

    private let defaults: UserDefaults
    private var entries: [Entry]

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        let saved = defaults.data(forKey: Self.storageKey).flatMap { try? JSONDecoder().decode([Entry].self, from: $0) }
        entries = Array((saved ?? []).filter { ShareLinkCodec.validCode($0.code) }.suffix(Self.limit))
    }

    /// Ключ кэша для тела `POST /api/share`.
    nonisolated static func key(userId: String, body: JSONValue) -> String {
        if let source = body["source"].string, ListShare.playlistID(ofSource: source) != nil {
            return "\(userId):\(source)"
        }
        return "\(userId):h:\(digest(body))"
    }

    /// SHA-256 канонического тела (ключи по алфавиту) — одинаков между запусками.
    nonisolated static func digest(_ body: JSONValue) -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let data = (try? encoder.encode(body)) ?? Data()
        return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    func code(for key: String) -> String? {
        entries.last(where: { $0.key == key })?.code
    }

    func store(_ code: String, for key: String) {
        guard ShareLinkCodec.validCode(code) else { return }
        entries.removeAll { $0.key == key }
        entries.append(Entry(key: key, code: code))
        if entries.count > Self.limit { entries.removeFirst(entries.count - Self.limit) }
        if let data = try? JSONEncoder().encode(entries) { defaults.set(data, forKey: Self.storageKey) }
    }

    /// Запоздавший ответ на отзыв старой ссылки не должен стереть новую публикацию.
    func forget(key: String, matching code: String?, source: String?, live: ListShareLive) {
        guard self.code(for: key) == code else { return }
        entries.removeAll { $0.key == key }
        if let data = try? JSONEncoder().encode(entries) { defaults.set(data, forKey: Self.storageKey) }
        if let id = ListShare.playlistID(ofSource: source) { live.forget(id) }
    }

    func clear() {
        entries = []
        defaults.removeObject(forKey: Self.storageKey)
    }
}

/// Быстрый «Поделиться» списком: кэш → запрос с коротким порогом → fallback. Запрос порогом не отменяется: код,
/// пришедший позже, ложится в кэш (следующий тап мгновенный), но результат первого тапа уже отдан — лист не откроется.
@MainActor
enum ListShareFlow {
    typealias Fetched = Result<String, ShareLinkClient.ListFailure>

    /// Сколько первый тап ждёт код, прежде чем показать fallback.
    static let firstWait: Duration = ShareLinkClient.quickTimeout

    /// Идущие запросы: ключ кэша + digest тела (у живого списка ключ кэша от состава не зависит, а запрос — зависит).
    /// Повторный тап с тем же телом, пока запрос идёт, не плодит второй; с изменённым — уходит новый.
    /// `token` — чья это запись: завершившийся запрос не стирает запись более нового.
    private struct Running {
        let token: UUID
        let task: Task<Fetched, Never>
    }

    private static var inflight: [String: Running] = [:]

    static func forgetInflight() { inflight = [:] }

    /// Для тестов: дождаться всех идущих запросов (вместе с их записью в кэш).
    static func settled() async {
        for running in Array(inflight.values) { _ = await running.task.value }
    }

    /// Разовая отдача результата гонки «ответ или таймер»: continuation резюмится ровно один раз.
    @MainActor
    private final class Gate {
        private var continuation: CheckedContinuation<Fetched?, Never>?
        var timer: Task<Void, Never>?

        init(_ continuation: CheckedContinuation<Fetched?, Never>) {
            self.continuation = continuation
        }

        func finish(_ value: Fetched?) {
            guard let continuation = continuation else { return }
            self.continuation = nil
            timer?.cancel()
            continuation.resume(returning: value)
        }
    }

    private static func millis(_ duration: Duration) -> Int {
        let parts = duration.components
        return Int(parts.seconds) * 1000 + Int(parts.attoseconds / 1_000_000_000_000_000)
    }

    /// Запрос кода (один на ключ). Ответ сам кладёт код в кэш, если аккаунт тот же; в журнал — только время и исход.
    private static func request(
        key: String,
        inflightKey: String,
        userId: String,
        cache: ListCodeCache,
        currentUserId: @escaping @MainActor () -> String?,
        fetch: @escaping @MainActor () async -> Fetched,
        onCode: @escaping @MainActor () -> Void
    ) -> Task<Fetched, Never> {
        if let running = inflight[inflightKey] { return running.task }
        let started = ContinuousClock.now
        let token = UUID()
        let task = Task { @MainActor () -> Fetched in
            let result = await fetch()
            if ListShareFlow.inflight[inflightKey]?.token == token { ListShareFlow.inflight[inflightKey] = nil }
            let took = ListShareFlow.millis(started.duration(to: .now))
            switch result {
            case let .success(code):
                CrashLog.note("«Поделиться» списком: код от сервера за \(took) мс")
                if currentUserId() == userId, ShareLinkCodec.validCode(code) {
                    cache.store(code, for: key)
                    onCode()
                }
            case let .failure(why):
                CrashLog.warn("«Поделиться» списком: запрос кода не удался за \(took) мс (\(String(describing: why)))")
            }
            return result
        }
        inflight[inflightKey] = Running(token: token, task: task)
        return task
    }

    private static func race(_ task: Task<Fetched, Never>, wait: Duration) async -> Fetched? {
        await withCheckedContinuation { (continuation: CheckedContinuation<Fetched?, Never>) in
            let gate = Gate(continuation)
            Task { @MainActor in gate.finish(await task.value) }
            gate.timer = Task { @MainActor in
                try? await Task.sleep(for: wait)
                gate.finish(nil)
            }
        }
    }

    /// Не вошёл — `failed(.signedOut)`. Код в кэше — `ready` сразу (у живого списка состав в фоне обновится тем же
    /// кодом). Иначе — запрос и ожидание не дольше `wait`: успел — `ready`, ошибка — `failed`, не успел — `slow`.
    static func share(
        body: JSONValue,
        userId: String?,
        cache: ListCodeCache,
        wait: Duration,
        currentUserId: @escaping @MainActor () -> String?,
        fetch: @escaping @MainActor () async -> Fetched,
        onCode: @escaping @MainActor () -> Void,
        onLiveResendFailed: @escaping @MainActor (String) -> Void = { ListShareLive.shared.edited($0) }
    ) async -> ListShareOutcome {
        let started = ContinuousClock.now
        func logged(_ outcome: ListShareOutcome, _ what: String) -> ListShareOutcome {
            CrashLog.note("«Поделиться» списком: \(what), \(millis(started.duration(to: .now))) мс от тапа")
            return outcome
        }
        guard let userId = userId else { return logged(.failed(.signedOut), "fallback, нет входа") }
        let key = ListCodeCache.key(userId: userId, body: body)
        let inflightKey = "\(key)|\(ListCodeCache.digest(body))"
        let startRequest = {
            request(key: key, inflightKey: inflightKey, userId: userId, cache: cache, currentUserId: currentUserId,
                    fetch: fetch, onCode: onCode)
        }
        if let hit = cache.code(for: key) {
            // живой список: сервер отдаст тот же код и обновит состав — старый снимок по ссылке не остаётся;
            // не дошло — состав досылает `ListShareLive` позже (как при обычной правке плейлиста)
            if let id = ListShare.playlistID(ofSource: body["source"].string) {
                let running = startRequest()
                Task { @MainActor in
                    if case .failure = await running.value { onLiveResendFailed(id) }
                }
            }
            return logged(.ready(code: hit, cached: true), "ссылка из кэша")
        }
        guard let result = await race(startRequest(), wait: wait) else { return logged(.slow, "fallback, код не успел") }
        switch result {
        case let .success(code):
            guard ShareLinkCodec.validCode(code) else { return logged(.failed(.server("bad_code")), "fallback, плохой код") }
            return logged(.ready(code: code, cached: false), "ссылка от сервера")
        case let .failure(why):
            return logged(.failed(why), "fallback, ошибка")
        }
    }
}
