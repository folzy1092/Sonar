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
