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
}
