import Foundation
import Observation

/// Групповые чаты с сервера (COMMUNITY Э6) — как ПК `lib/groups/groups-live.svelte.ts`: список, лента открытого чата,
/// отправка с клиентским id, правка, удаление, прочтение. Живые `group.*` приходят тем же сокетом, что ЛС
/// (`DMStore.handle` передаёт их сюда). Сообщения — в виде ЛС (`GroupsCore`).
@MainActor
@Observable
final class GroupsStore {
    static let shared = GroupsStore()

    private(set) var state: GroupsState?
    private(set) var messages: [DMMessage] = []
    /// Ник → имя (подпись автора в ленте и в списке).
    private(set) var authors: [String: ListenerUser] = [:]
    var lastError: String?
    /// Последний запрос списка упал без ответа: чаты показаны из кэша или как были («нет связи»).
    private(set) var stale = false
    /// Открытый групповой чат: без сокета `DMStore.tick` перечитывает его ленту (живых `group.*` тогда нет).
    var openChat: GroupID?
    @ObservationIgnored private var owner = ""

    private struct SendBody: Encodable {
        struct Att: Encodable {
            var kind = "track"
            var ref: String
            var title: String
            var artist: String
            var coverURL: String?
            enum CodingKeys: String, CodingKey { case kind, ref, title, artist; case coverURL = "cover_url" }
        }
        var id: String
        var text: String
        var attachments: [Att]
        var replyTo: String?
        enum CodingKeys: String, CodingKey { case id, text, attachments; case replyTo = "reply_to" }
    }
    private struct ReadBody: Encodable { var at: Int }

    var me: String { AccountStore.shared.user?.username ?? "" }
    var chats: [GroupChat] { state?.chats ?? [] }

    private var client: APIClient? {
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    private func resetIfOtherAccount() {
        guard owner != me else { return }
        owner = me
        state = nil
        messages = []
        authors = [:]
        stale = false
    }

    private func remember(_ a: ListenerUser?) {
        guard let a, authors[a.username]?.displayName != a.displayName else { return }
        authors[a.username] = a
    }

    /// Подпись автора; удалённый аккаунт (сервер прислал `username: null`) — без пустой строки над пузырём.
    func name(_ username: String) -> String {
        username.isEmpty ? t("Удалённый аккаунт") : authors[username]?.displayName ?? username
    }

    /// Чат есть в списке с сервера (Deep кончился — «Deep» пропадает). Список ещё не пришёл — считаем, что есть.
    func available(_ chat: GroupID) -> Bool {
        state == nil || chats.contains { $0.id == chat }
    }

    /// Список чатов с сервера. Не ответил — остаётся то, что показано, а при пустом экране поднимается последний удачный
    /// ответ с диска (по этому аккаунту); в обоих случаях `stale` = true («нет связи»). Удачный ответ снимает пометку.
    func load() async {
        resetIfOtherAccount()
        let who = owner
        // офлайн-режим (клиента нет): сеть не трогаем, но кэш этого аккаунта поднимаем — как при сбое сервера
        var raw: Data?
        if let client { raw = try? await client.data("GET", "groups") }
        guard who == me else { return }
        let cached = state == nil ? GroupsCache.read(owner: who) : nil
        guard let pick = GroupsCache.resolve(fresh: raw, cached: cached) else {
            // «Показаны последние известные чаты» — только если есть что показать: ни кэша, ни списка — подписи над пустотой нет
            stale = state != nil
            return
        }
        stale = pick.stale
        if !pick.stale {
            GroupsCache.write(owner: who, payload: pick.payload, now: Int(Date().timeIntervalSince1970 * 1000))
        }
        if let obj = (try? JSONSerialization.jsonObject(with: pick.payload)) as? [String: Any] {
            for case let c as [String: Any] in (obj["chats"] as? [Any] ?? []) { remember(GroupsCore.message(c["last"])?.author) }
        }
        state = pick.state
        // чат пропал (кончилась подписка на «Deep») — и его история тоже
        var all = GroupsCore.visible(messages, chats: pick.state.chats)
        for c in pick.state.chats { if let last = c.last { all = DMWire.upsert(all, last) } }
        messages = all
    }

    func loadChat(_ chat: GroupID) async {
        guard let client else { return }
        // не отдали ленту (кончилась подписка — 403) — обновить список: чат пропадёт вместе с историей
        guard let raw = try? await client.data("GET", "groups/\(chat.rawValue)/messages"),
              let obj = (try? JSONSerialization.jsonObject(with: raw)) as? [String: Any] else { return await load() }
        var all = messages
        for m in (obj["messages"] as? [Any] ?? []) {
            guard let p = GroupsCore.message(m) else { continue }
            remember(p.author)
            all = DMWire.upsert(all, p.message)
        }
        messages = all
    }

    /// Живое событие `group.*` из сокета ЛС.
    func receive(_ data: Data) {
        resetIfOtherAccount()
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let type = obj["type"] as? String, type.hasPrefix("group."),
              let p = GroupsCore.message(obj["message"]) else { return }
        // правка или удаление того, чего в ленте нет, — не добавляем «сообщение удалено» из ниоткуда
        if type != "group.message", !messages.contains(where: { $0.id == p.message.id }) { return }
        remember(p.author)
        messages = DMWire.upsert(messages, p.message)
    }

    /// → ушло ли: нет — экран возвращает текст в поле ввода.
    @discardableResult
    func send(_ chat: GroupID, text: String, attachments: [DMAttachment], id: String = DMWire.clientID()) async -> Bool {
        guard let client else { return false }
        resetIfOtherAccount()
        let session = AccountStore.shared.sessionStamp
        let draft = DMMessage(id: id, threadID: GroupsCore.thread(chat), from: me, text: text, attachments: attachments,
                              replyTo: nil, sentAt: Int(Date().timeIntervalSince1970 * 1000), editedAt: nil, deleted: false)
        messages = DMWire.upsert(messages, draft)
        let atts: [SendBody.Att] = attachments.compactMap {
            if case let .track(ref, title, artist, cover) = $0 { return .init(ref: ref, title: title, artist: artist, coverURL: cover) }
            return nil
        }
        do {
            let raw = try await client.data("POST", "groups/\(chat.rawValue)/messages", body: SendBody(id: draft.id, text: text, attachments: atts))
            guard session == AccountStore.shared.sessionStamp, draft.from == me else { return false }
            if let p = GroupsCore.message(try? JSONSerialization.jsonObject(with: raw)) { messages = DMWire.upsert(messages, p.message) }
            return true
        } catch {
            guard session == AccountStore.shared.sessionStamp, draft.from == me else { return false }
            messages.removeAll { $0 == draft }
            guard !Task.isCancelled else { return false }
            // сервер отвечает по-русски (слишком часто, ссылки, мут) — тексты есть в словарях (groups.ts ПК)
            lastError = t((error as? APIError)?.message ?? error.localizedDescription)
            await load() // мут мог смениться
            return false
        }
    }

    func delete(_ m: DMMessage) async {
        guard let client, let chat = GroupsCore.chat(of: m.threadID) else { return }
        do {
            let raw = try await client.data("DELETE", "groups/\(chat.rawValue)/messages/\(m.id)")
            if let p = GroupsCore.message(try? JSONSerialization.jsonObject(with: raw)) { messages = DMWire.upsert(messages, p.message) }
        } catch {
            lastError = t((error as? APIError)?.message ?? error.localizedDescription)
        }
    }

    func read(_ chat: GroupID) async {
        guard let client else { return }
        let at = GroupsCore.readAt(messages, thread: GroupsCore.thread(chat), now: Int(Date().timeIntervalSince1970 * 1000))
        mark(chat, at)
        if let raw = try? await client.data("POST", "groups/\(chat.rawValue)/read", body: ReadBody(at: at)),
           let served = ((try? JSONSerialization.jsonObject(with: raw)) as? [String: Any])?["at"] as? NSNumber {
            mark(chat, served.intValue)
        }
    }

    private func mark(_ chat: GroupID, _ at: Int) {
        guard var st = state else { return }
        st.chats = st.chats.map { var c = $0; if c.id == chat { c.myReadAt = max(c.myReadAt, at); c.unread = 0 }; return c }
        state = st
    }

    /// Непрочитанные: с сервера плюс живые после его ответа.
    func unread(_ chat: GroupID) -> Int {
        guard let c = chats.first(where: { $0.id == chat }) else { return 0 }
        return GroupsCore.unread(c, messages: messages, me: me)
    }

    func lock(_ chat: GroupID) -> GroupLock? {
        guard let st = state else { return nil }
        return GroupsCore.lock(st.chats.first { $0.id == chat }, state: st, now: Int(Date().timeIntervalSince1970 * 1000))
    }
}
