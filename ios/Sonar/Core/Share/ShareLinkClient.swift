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
    static func clearCodes() { codeCache = [:] }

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

        func finish(_ value: String?) {
            guard let continuation = continuation else { return }
            self.continuation = nil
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
                    once.finish(nil)
                    return
                }
                ShareLinkClient.storeCode(code, ref: ref, userId: userId, currentUserId: currentUserId)
                once.finish(code)
            }
            once.timer = Task { @MainActor in
                try? await Task.sleep(for: wait)
                once.finish(nil)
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
        guard let userId = userId, let ref = cacheKey(data) else { return Quick(code: nil, asked: false) }
        if let hit = cachedCode(ref: ref, userId: userId) { return Quick(code: hit, asked: true) }
        guard let fetch = fetch else { return Quick(code: nil, asked: false) }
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

    /// Код снимка `POST /api/share` (`ListShare.body`).
    @MainActor
    static func listCode(body: JSONValue) async -> Result<String, ListFailure> {
        let account = AccountStore.shared
        if OfflineFlag.isOn { return .failure(.offline) }
        guard let base = account.apiBaseURL, let token = account.sessionToken else { return .failure(.signedOut) }
        let client = APIClient(base: base, token: token)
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
        do {
            let raw = try await client.send("GET", "share/p/\(code)", as: JSONValue.self)
            return ListShare.snapshot(raw).map(Opened.ready) ?? .failed
        } catch let e as APIError where e.status == 404 {
            return .missing
        } catch {
            return .failed
        }
    }
}
