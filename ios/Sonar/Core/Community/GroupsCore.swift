import Foundation

// Групповые чаты «Общий», «Deep» (COMMUNITY Э4/Э6, API.md «Групповые чаты») — порт ПК
// `windows/src/lib/groups/groups-core.ts`: сообщения переводятся в вид ЛС (`DMMessage`, тред `g:<чат>`), чтобы их
// показывала та же лента. Правила менять в обоих местах (тесты `CommunityCoreTests` и `groups-core.test.ts`).

enum GroupID: String, CaseIterable, Sendable {
    case `public`, deep
    /// Ключ перевода — как на ПК.
    var title: String {
        switch self {
        case .public: "Общий"
        case .deep: "Deep"
        }
    }
}

struct GroupChat: Hashable, Sendable, Identifiable {
    var id: GroupID
    var last: DMMessage?
    var unread: Int
    var myReadAt: Int
    var canWrite: Bool
}

struct GroupsState: Hashable, Sendable {
    var chats: [GroupChat]
    var muted: Bool
    /// Мут до (мс); nil при `muted` — навсегда.
    var mutedUntil: Int?
}

enum GroupLock: Hashable, Sendable {
    case muted(until: Int?)
}

enum GroupsCore {
    static let prefix = "g:"

    static func thread(_ chat: GroupID) -> String { prefix + chat.rawValue }
    static func isGroup(_ thread: String) -> Bool { thread.hasPrefix(prefix) }
    static func chat(of thread: String) -> GroupID? { isGroup(thread) ? GroupID(rawValue: String(thread.dropFirst(prefix.count))) : nil }

    private static func str(_ v: Any?) -> String { v as? String ?? "" }
    private static func int(_ v: Any?) -> Int { (v as? NSNumber).map { $0.intValue } ?? 0 }

    /// Сообщение группы (JSON-объект) → вид ЛС + автор (имя и аватар для подписи в ленте).
    static func message(_ v: Any?) -> (message: DMMessage, author: ListenerUser?)? {
        guard let o = v as? [String: Any] else { return nil }
        let id = str(o["id"]), chat = str(o["chat_id"])
        guard !id.isEmpty, !chat.isEmpty else { return nil }
        let author = CommunityCore.user(o["author"])
        var from = str(o["from"])
        if from.isEmpty { from = author?.username ?? "" }
        var atts: [DMAttachment] = []
        for case let a as [String: Any] in (o["attachments"] as? [Any] ?? []) where str(a["kind"]) == "track" && !str(a["ref"]).isEmpty {
            let cover = str(a["cover_url"])
            atts.append(.track(ref: str(a["ref"]), title: str(a["title"]), artist: str(a["artist"]), coverURL: cover.isEmpty ? nil : cover))
        }
        let reply = str(o["reply_to"])
        let msg = DMMessage(id: id, threadID: prefix + chat, from: from, text: str(o["text"]), attachments: atts,
                            replyTo: reply.isEmpty ? nil : reply, sentAt: int(o["sent_at"]),
                            editedAt: (o["edited_at"] as? NSNumber)?.intValue, deleted: o["deleted"] as? Bool == true)
        return (msg, author)
    }

    /// Ответ `GET /groups`. Неизвестные чаты пропускаем, порядок — Общий, Deep.
    static func parse(_ data: Data) -> GroupsState? {
        guard let r = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }
        var chats: [GroupChat] = []
        for case let o as [String: Any] in (r["chats"] as? [Any] ?? []) {
            guard let id = GroupID(rawValue: str(o["id"])) else { continue }
            chats.append(GroupChat(id: id, last: message(o["last"])?.message, unread: int(o["unread"]),
                                   myReadAt: int(o["my_read_at"]), canWrite: o["can_write"] as? Bool == true))
        }
        chats.sort { GroupID.allCases.firstIndex(of: $0.id)! < GroupID.allCases.firstIndex(of: $1.id)! }
        return GroupsState(chats: chats, muted: r["muted"] as? Bool == true, mutedUntil: (r["muted_until"] as? NSNumber)?.intValue)
    }

    /// Тред для ленты: у групп нет собеседника и «прочитано» собеседником.
    static func thread(_ c: GroupChat) -> DMThread {
        DMThread(id: thread(c.id), peer: nil, roomID: nil, peerReadAt: 0, myReadAt: c.myReadAt)
    }

    /// Тред чата с неизвестным id (старый кэш или настройки, чат убран с сервера) → «Общий»; ЛС и известные чаты — как есть.
    /// Чистая функция, не привязана к актору (как остальной `GroupsCore`).
    nonisolated static func safeThread(_ thread: String) -> String {
        guard isGroup(thread), chat(of: thread) == nil else { return thread }
        return prefix + GroupID.public.rawValue
    }

    /// Почему писать нельзя: мут (истёк — можно).
    static func lock(_ c: GroupChat?, state: GroupsState, now: Int) -> GroupLock? {
        guard let c else { return nil }
        if state.muted, state.mutedUntil.map({ $0 > now }) ?? true { return .muted(until: state.mutedUntil) }
        return nil
    }

    /// Сообщения только доступных чатов: кончилась подписка — «Deep» пропал из списка вместе с историей.
    static func visible(_ messages: [DMMessage], chats: [GroupChat]) -> [DMMessage] {
        let open = Set(chats.map { thread($0.id) })
        return messages.filter { open.contains($0.threadID) }
    }

    /// Непрочитанные: счёт сервера или живые после «прочитано», своё и удалённое не считаем.
    static func unread(_ c: GroupChat, messages: [DMMessage], me: String) -> Int {
        let th = thread(c.id)
        let live = messages.filter { $0.threadID == th && $0.from != me && !$0.deleted && $0.sentAt > c.myReadAt }.count
        return max(c.unread, live)
    }

    /// «Прочитано до» — не раньше последнего сообщения ленты (часы телефона могут отставать от сервера).
    static func readAt(_ messages: [DMMessage], thread: String, now: Int) -> Int {
        max(now, messages.filter { $0.threadID == thread }.map(\.sentAt).max() ?? 0)
    }
}
