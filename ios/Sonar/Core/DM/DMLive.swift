import Foundation
import Observation

/// Настоящие личные сообщения (этап 6, API.md «Личные сообщения») — как ПК `lib/dm/dm-live.svelte.ts`: треды и ленты
/// с сервера, отправка с клиентским id (`m_…`, повтор после обрыва не задваивает), правка, удаление, прочтение;
/// живые события — WebSocket `/api/live`, без него — опрос. Сторож сети (`OfflineGuard`) WebSocket не видит, поэтому
/// офлайн и выход из аккаунта проверяет сам цикл `run()` (и сразу — по `OfflineMode`): сокет закрывается. Мёртвый TCP
/// (сменили сеть) ловит `sendPing` раз в 15 с. Список тредов — с последним сообщением каждого; ленту целиком тянем
/// только у открытого (`openThread`). Сквозного шифрования нет — сервер видит текст.

/// Сообщение в виде сервера.
struct DMWireMessage: Codable, Sendable {
    struct Attachment: Codable, Sendable {
        var kind: String
        var ref: String?
        var title: String?
        var artist: String?
        var coverURL: String?
        var id: String?
        var count: Int?
        var roomID: String?
        var host: String?

        enum CodingKeys: String, CodingKey {
            case kind, ref, title, artist, id, count, host
            case coverURL = "cover_url"
            case roomID = "room_id"
        }
    }

    var id: String
    var threadID: String
    var from: String?
    var text: String
    var attachments: [Attachment]
    var replyTo: String?
    var sentAt: Int
    var editedAt: Int?
    var deleted: Bool

    enum CodingKeys: String, CodingKey {
        case id, from, text, attachments, deleted
        case threadID = "thread_id"
        case replyTo = "reply_to"
        case sentAt = "sent_at"
        case editedAt = "edited_at"
    }

    var model: DMMessage {
        DMMessage(id: id, threadID: threadID, from: from ?? "", text: text,
                  attachments: attachments.compactMap(DMWire.attachment), replyTo: replyTo,
                  sentAt: sentAt, editedAt: editedAt, deleted: deleted)
    }
}

enum DMWire {
    static func attachment(_ a: DMWireMessage.Attachment) -> DMAttachment? {
        switch a.kind {
        case "track":
            guard let ref = a.ref, let title = a.title else { return nil }
            return .track(ref: ref, title: title, artist: a.artist ?? "", coverURL: a.coverURL)
        case "playlist":
            guard let id = a.id, let title = a.title else { return nil }
            return .playlist(id: id, title: title, count: a.count ?? 0, coverURL: a.coverURL)
        case "room":
            guard let room = a.roomID else { return nil }
            return .room(roomID: room, host: a.host ?? "", title: a.title ?? "")
        default: return nil
        }
    }

    static func wire(_ a: DMAttachment) -> DMWireMessage.Attachment {
        switch a {
        case let .track(ref, title, artist, cover):
            .init(kind: "track", ref: ref, title: title, artist: artist, coverURL: cover)
        case let .playlist(id, title, count, cover):
            .init(kind: "playlist", title: title, coverURL: cover, id: id, count: count)
        case let .room(room, host, title):
            .init(kind: "room", title: title, roomID: room, host: host)
        }
    }

    /// Клиентский id — формат сервера `m_[A-Za-z0-9_-]{6,40}`.
    static func clientID() -> String {
        let abc = Array("abcdefghijklmnopqrstuvwxyz0123456789")
        return "m_" + String((0 ..< 20).map { _ in abc.randomElement()! })
    }

    /// Тот же id — замена (повтор, правка), новый — в конец. Как ПК `upsert`.
    static func upsert(_ list: [DMMessage], _ m: DMMessage) -> [DMMessage] {
        var out = list
        if let i = out.firstIndex(where: { $0.id == m.id }) { out[i] = m } else { out.append(m) }
        return out
    }
}

/// До подтверждения хранит текст и выбранную запись. Только ручной повтор того же содержимого получает прежний id.
@Observable
final class MessageDraft {
    struct Submission: Equatable {
        let id: String
        let text: String
        let attachments: [DMAttachment]
    }

    private var revision: UInt64 = 0
    private var submitted: UInt64 = 0
    var text = "" { didSet { if text != oldValue { revision &+= 1 } } }
    var track: Track? { didSet { if track != oldValue { revision &+= 1 } } }
    private var attempt: Submission?
    private(set) var sending = false

    private func content(id: String) -> Submission? {
        let items: [DMAttachment] = track.map { [.track(ref: $0.ref, title: $0.title, artist: $0.artist, coverURL: $0.coverURL)] } ?? []
        guard case let .success(body) = DMCore.checkDraft(text, attachments: items) else { return nil }
        return Submission(id: id, text: body, attachments: items)
    }

    func begin() -> Submission? {
        guard !sending, let body = content(id: attempt?.id ?? "") else { return nil }
        if body != attempt { attempt = Submission(id: DMWire.clientID(), text: body.text, attachments: body.attachments) }
        submitted = revision
        sending = true
        return attempt
    }

    func finish(_ request: Submission, sent: Bool) {
        guard attempt == request else { return }
        sending = false
        guard sent else { return }
        if revision == submitted && content(id: request.id) == request {
            text = ""
            track = nil
        }
        attempt = nil
    }
}

/// В памяти текущего сеанса. Возврат к диалогу видит тот же экземпляр,
/// поэтому завершение отправки не оставит черновик навсегда занятым.
@MainActor
final class ConversationDrafts {
    static let shared = ConversationDrafts()
    enum Key: Hashable { case direct(String), group(String) }
    private var stamp: AccountStore.SessionStamp?
    private var owner: String?
    private var entries: [Key: MessageDraft] = [:]

    func discard(_ key: Key) {
        guard let entry = entries.removeValue(forKey: key) else { return }
        entry.text = ""
        entry.track = nil
    }

    func current(_ key: Key) -> MessageDraft {
        draft(key, owner: AccountStore.shared.user?.id, session: AccountStore.shared.sessionStamp)
    }

    func draft(_ key: Key, owner: String?, session: AccountStore.SessionStamp) -> MessageDraft {
        if stamp != session || owner != self.owner {
            entries.removeAll()
            self.owner = owner
            stamp = session
        }
        if let stored = entries[key] { return stored }
        let new = MessageDraft()
        entries[key] = new
        return new
    }
}

@MainActor
@Observable
final class DMStore {
    static let shared = DMStore()
    static let pollEvery: TimeInterval = 15

    private(set) var threads: [DMThread] = []
    private(set) var messages: [DMMessage] = []
    private(set) var names: [String: String] = [:]
    private(set) var listLoad = SocialListLoad()
    var loaded: Bool { listLoad.loaded }
    /// Непрочитанные по треду с сервера (ленты остальных тредов мы не тянем — локально видно не больше одного).
    private(set) var serverUnread: [String: Int] = [:]
    /// Последняя ошибка отправки — экран показывает и сбрасывает.
    var lastError: String?
    /// Открытый тред: его лента обновляется вместе со списком.
    @ObservationIgnored var openThread: String?
    @ObservationIgnored private var socket: URLSessionWebSocketTask?
    @ObservationIgnored private var session: URLSession?
    @ObservationIgnored private var leader: UUID?
    @ObservationIgnored private var runners = 0
    @ObservationIgnored private var owner = ""
    @ObservationIgnored private var accountEpoch: UInt64 = 0
    @ObservationIgnored private var ownerSession: AccountStore.SessionStamp?
    @ObservationIgnored private var revisions = [String: UInt64]()
    @ObservationIgnored private let overrideClient: APIClient?
    @ObservationIgnored private let contacts: FriendsStore?
    @ObservationIgnored private let drafts: ConversationDrafts
    private(set) var unavailable = Set<String>()

    init(client: APIClient? = nil, contacts: FriendsStore? = nil, drafts: ConversationDrafts = .shared) {
        self.overrideClient = client
        self.contacts = contacts
        self.drafts = drafts
    }

    private func discard(_ ids: Set<String>) {
        guard !ids.isEmpty else { return }
        for id in ids {
            revisions[id, default: 0] &+= 1
            unavailable.insert(id)
            history[id] = nil
            serverUnread[id] = nil
            refreshPending.remove(id)
            if openThread == id { openThread = nil }
            drafts.discard(.direct(id))
        }
        names = names.filter { name, _ in !threads.contains { ids.contains($0.id) && $0.peer == name } }
        threads.removeAll { ids.contains($0.id) }
        messages.removeAll { ids.contains($0.threadID) }
    }

    /// Сокет мог пропустить смену доступа. Только отказ чтения закрывает диалог.
    /// Запрет отправки или отсутствие сообщения требуют сверки с сервером.
    private func lostAccess(_ ids: Set<String>) {
        guard !ids.isEmpty else { return }
        let peers = Set(threads.filter { ids.contains($0.id) }.compactMap(\.peer))
        discard(ids)
        for peer in peers { (contacts ?? (overrideClient == nil ? .shared : nil))?.socialChanged(peer) }
    }

    private func denied(_ error: Error) -> Bool {
        guard let api = error as? APIError else { return false }
        return api.status == 403 || api.status == 404
    }

    func clearPeer(_ peer: String) {
        resetIfOtherAccount()
        listLoad.reset()
        lastError = nil
        discard(Set(threads.filter { $0.peer.map(FriendsCore.cleanNick) == peer }.map(\.id)))
    }

    private struct Check: Equatable {
        let session: AccountStore.SessionStamp
        let revision: UInt64
    }

    private func check(_ id: String) -> Check {
        Check(session: AccountStore.shared.sessionStamp, revision: revisions[id] ?? 0)
    }

    private struct ThreadWire: Decodable {
        var id: String
        var roomID: String?
        var peer: FriendMember?
        var last: DMWireMessage?
        var unread: Int?
        var myReadAt: Int
        var peerReadAt: Int
        enum CodingKeys: String, CodingKey {
            case id, peer, last, unread
            case roomID = "room_id"
            case myReadAt = "my_read_at"
            case peerReadAt = "peer_read_at"
        }
    }

    private struct ThreadsBody: Decodable { var threads: [ThreadWire] }
    private struct MessagesBody: Decodable {
        var messages: [DMWireMessage]
        var hasOlder: Bool?
        var unreadBefore: Bool?
        enum CodingKeys: String, CodingKey {
            case messages
            case hasOlder = "has_older"
            case unreadBefore = "unread_before"
        }
    }

    private struct History {
        var first: DMMessage
        var last: DMMessage
        var more: Bool
        var unreadBefore: Bool
    }

    private var history: [String: History] = [:]
    @ObservationIgnored private var fetching: Set<String> = []
    @ObservationIgnored private var refreshPending: Set<String> = []

    func hasOlder(_ id: String) -> Bool { history[id]?.more ?? false }
    private struct OpenBody: Encodable { var username: String }
    private struct OpenReply: Decodable { var id: String }
    private struct SendBody: Encodable {
        var id: String
        var text: String
        var attachments: [DMWireMessage.Attachment]
        var replyTo: String?
        enum CodingKeys: String, CodingKey { case id, text, attachments; case replyTo = "reply_to" }
    }
    private struct EditBody: Encodable { var text: String }
    private struct ReadBody: Encodable { var at: Int }
    private struct ReadReply: Decodable { var at: Int }

    var me: String { AccountStore.shared.user?.username ?? "" }

    private var client: APIClient? {
        if let overrideClient, !OfflineFlag.isOn { return overrideClient }
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    var available: Bool { client != nil }

    private func path(_ id: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "_-")
        return id.addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
    }

    /// Другой аккаунт — ленты прошлого не показываем.
    func resetIfOtherAccount() {
        let current = AccountStore.shared.sessionStamp
        guard owner != me || ownerSession != current else { return }
        ownerSession = current
        unavailable = []
        revisions = [:]
        // При первом открытии прямо из профиля экран уже выбрал тред; сбрасываем только выбор прошлого владельца.
        if !owner.isEmpty { openThread = nil }
        lastError = nil
        owner = me
        accountEpoch &+= 1
        threads = []
        messages = []
        names = [:]
        serverUnread = [:]
        history = [:]
        listLoad.reset()
    }

    func unread(_ th: DMThread) -> Int {
        max(DMCore.unreadCount(th, messages, me: me), serverUnread[th.id] ?? 0)
    }

    /// Список тредов (с последним сообщением) и лента открытого — 2 запроса, а не 1 + N.
    func load() async {
        resetIfOtherAccount()
        guard let client else { return }
        let account = owner
        let session = ownerSession
        let ticket = listLoad.begin()
        let reply = try? await client.send("GET", "dm/threads", as: ThreadsBody.self)
        guard !Task.isCancelled, available, session == AccountStore.shared.sessionStamp, me == account, listLoad.finish(ticket, success: reply != nil), let r = reply else { return }
        let returned = Set(r.threads.map(\.id))
        lostAccess(Set(threads.map(\.id)).subtracting(returned))
        unavailable.subtract(returned)
        names = [:]
        for th in r.threads { if let p = th.peer { names[p.username] = p.displayName.isEmpty ? p.username : p.displayName } }
        threads = r.threads.map { DMThread(id: $0.id, peer: $0.peer?.username, roomID: $0.roomID, peerReadAt: $0.peerReadAt, myReadAt: $0.myReadAt) }
        serverUnread = Dictionary(uniqueKeysWithValues: r.threads.map { ($0.id, $0.unread ?? 0) })
        var all = messages
        for th in r.threads { if let last = th.last { all = DMWire.upsert(all, last.model) } }
        messages = all
        if let open = openThread { await loadThread(open) }
    }

    func loadThread(_ id: String, older: Bool = false) async {
        resetIfOtherAccount()
        guard !unavailable.contains(id) else { return }
        let ticket = check(id)
        let previous = history[id]
        if older && previous?.more != true { return }
        guard let client else { return }
        guard fetching.insert(id).inserted else {
            if !older { refreshPending.insert(id) }
            return
        }
        defer {
            fetching.remove(id)
            if refreshPending.remove(id) != nil, openThread == id {
                Task { await loadThread(id) }
            }
        }
        let epoch = accountEpoch
        let query = older ? previous.map { [("before", String($0.first.sentAt)), ("before_id", $0.first.id)] } ?? [] : []
        let page: MessagesBody
        do {
            page = try await client.send("GET", "dm/threads/\(path(id))/messages", query: query, as: MessagesBody.self)
        } catch {
            if check(id) == ticket, denied(error) {
                listLoad.reset()
                lostAccess([id])
            }
            return
        }
        guard !Task.isCancelled, available, owner == me, epoch == accountEpoch, check(id) == ticket else { return }
        if let first = page.messages.first?.model, let last = page.messages.last?.model {
            let more = page.hasOlder ?? (page.messages.count == 50)
            let unreadBefore = page.unreadBefore ?? more
            if !older, var previous, page.messages.contains(where: { $0.model.id == previous.last.id }) {
                previous.last = last
                previous.unreadBefore = previous.unreadBefore && unreadBefore
                history[id] = previous
            } else {
                history[id] = History(first: first, last: older ? previous?.last ?? last : last, more: more, unreadBefore: unreadBefore)
            }
            messages = page.messages.reduce(messages) { DMWire.upsert($0, $1.model) }
        } else if older, var previous {
            previous.more = false
            previous.unreadBefore = false
            history[id] = previous
        }
        if openThread == id { await read(id) }
    }

    func open(_ username: String) async throws -> String {
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        resetIfOtherAccount()
        let friends = contacts ?? .shared
        let expected = friends.scope
        let r = try await client.send("POST", "dm/threads", body: OpenBody(username: FriendsCore.cleanNick(username)), as: OpenReply.self)
        guard !Task.isCancelled, expected == friends.scope else { throw CancellationError() }
        openThread = r.id
        await load()
        guard !Task.isCancelled, expected == friends.scope, openThread == r.id, !unavailable.contains(r.id),
              threads.contains(where: { $0.id == r.id && $0.peer.map(FriendsCore.cleanNick) == FriendsCore.cleanNick(username) })
        else { if openThread == r.id { openThread = nil }; throw CancellationError() }
        return r.id
    }

    static func post(_ request: MessageDraft.Submission, path: String, replyTo: String?, client: APIClient) async throws -> DMWireMessage {
        try await client.send("POST", "dm/threads/\(path)/messages",
                              body: SendBody(id: request.id, text: request.text,
                                             attachments: request.attachments.map(DMWire.wire), replyTo: replyTo),
                              as: DMWireMessage.self)
    }

    @discardableResult
    func send(thread: String, text: String, attachments: [DMAttachment], replyTo: String?, id: String = DMWire.clientID()) async -> Bool {
        guard let client else { return false }
        resetIfOtherAccount()
        guard !unavailable.contains(thread) else { return false }
        let expected = check(thread)
        let draft = DMMessage(id: id, threadID: thread, from: me, text: text, attachments: attachments,
                              replyTo: replyTo, sentAt: Int(Date().timeIntervalSince1970 * 1000), editedAt: nil, deleted: false)
        messages = DMWire.upsert(messages, draft)
        do {
            let saved = try await Self.post(.init(id: id, text: text, attachments: attachments),
                                            path: path(thread), replyTo: replyTo, client: client)
            guard expected == check(thread), draft.from == me else { return false }
            messages = DMWire.upsert(messages, saved.model)
            return true
        } catch {
            guard expected == check(thread), draft.from == me else { return false }
            messages.removeAll { $0 == draft }
            if denied(error) { await loadThread(thread) }
            guard expected == check(thread) else { return false }
            if !Task.isCancelled { lastError = error.localizedDescription }
            return false
        }
    }

    func edit(_ msg: DMMessage, text: String) async {
        guard let client, !unavailable.contains(msg.threadID) else { return }
        let expected = check(msg.threadID)
        do {
            let saved = try await client.send("PATCH", "dm/messages/\(path(msg.id))", body: EditBody(text: text), as: DMWireMessage.self)
            guard check(msg.threadID) == expected, saved.threadID == msg.threadID else { return }
            messages = DMWire.upsert(messages, saved.model)
        } catch {
            guard check(msg.threadID) == expected else { return }
            if denied(error) { await loadThread(msg.threadID) }
            guard check(msg.threadID) == expected else { return }
            lastError = error.localizedDescription
        }
    }

    func delete(_ msg: DMMessage) async {
        guard let client, !unavailable.contains(msg.threadID) else { return }
        let expected = check(msg.threadID)
        do {
            let saved = try await client.send("DELETE", "dm/messages/\(path(msg.id))", as: DMWireMessage.self)
            guard check(msg.threadID) == expected, saved.threadID == msg.threadID else { return }
            messages = DMWire.upsert(messages, saved.model)
        } catch {
            guard check(msg.threadID) == expected else { return }
            if denied(error) { await loadThread(msg.threadID) }
            guard check(msg.threadID) == expected else { return }
            lastError = error.localizedDescription
        }
    }

    func read(_ thread: String) async {
        guard let client, let page = history[thread], !page.unreadBefore,
              page.last.sentAt > (threads.first { $0.id == thread }?.myReadAt ?? 0) else { return }
        let epoch = accountEpoch, expected = check(thread)
        let result: ReadReply
        do {
            result = try await client.send("POST", "dm/threads/\(path(thread))/read",
                                           body: ReadBody(at: page.last.sentAt), as: ReadReply.self)
        } catch {
            if expected == check(thread), denied(error) {
                listLoad.reset()
                lostAccess([thread])
            }
            return
        }
        guard owner == me, epoch == accountEpoch, expected == check(thread) else { return }
        threads = threads.map { var th = $0; if th.id == thread { th.myReadAt = max(th.myReadAt, result.at) }; return th }
        serverUnread[thread] = messages.lazy.filter { $0.threadID == thread && $0.from != self.me && !$0.deleted && $0.sentAt > result.at }.count
    }

    // MARK: живые события

    /// Пока открыт любой экран сообщений (список, тред, тред из профиля): сокет `/api/live`, а не вышло — опрос раз
    /// в 15 с. Экранов может быть несколько (список → тред): цикл ведёт один — «ведущий», остальные ждут; ушёл
    /// ведущий — его место занимает следующий, ушли все — сокет закрываем.
    func run() async {
        let id = UUID()
        runners += 1
        defer {
            runners -= 1
            if leader == id { leader = nil }
            if runners == 0 { disconnect() }
        }
        await load()
        while !Task.isCancelled {
            if leader == nil { leader = id }
            if leader == id { await tick() }
            try? await Task.sleep(nanoseconds: UInt64(Self.pollEvery * 1_000_000_000))
        }
    }

    /// Вызывает `OfflineMode` при включении офлайна и аккаунт при выходе: «ни байта» — сразу, не через 15 с.
    func disconnect() {
        resetIfOtherAccount()
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
        // вышли из аккаунта или включили офлайн — комната (она ездит тем же сокетом) забывается сразу
        RoomLive.shared.syncUsable()
    }

    /// Сокет открыт и работает (комнатам, `RoomLive.watch`: пока он жив, запасной опрос REST не нужен).
    var isLive: Bool { socket?.state == .running }

    /// Сырое сообщение в сокет (комнаты, `RoomLive`): сокета нет — ошибка, а не молчание. Тот же сокет, что у сообщений,
    /// второго соединения не открываем.
    func sendRaw(_ text: String) async throws {
        guard let task = socket, task.state == .running else { throw APIError(status: 0, code: "no_live", message: "") }
        try await task.send(.string(text))
    }

    private var shouldConnect: Bool {
        !OfflineFlag.isOn && AccountStore.shared.sessionToken != nil
    }

    private func tick() async {
        guard shouldConnect else {
            disconnect()
            return
        }
        guard let task = socket, task.state == .running else {
            socket = nil
            await load()
            // без сокета живых `group.*` нет — открытый групповой чат перечитываем тем же шагом опроса
            if let chat = GroupsStore.shared.openChat { await GroupsStore.shared.loadChat(chat) }
            connect()
            return
        }
        resetIfOtherAccount()
        if listLoad.needsPoll(connected: true) { await load() }
        guard !Task.isCancelled, socket === task else { return }
        // мёртвый TCP (сменилась сеть) выглядит как `.running` — проверяем пингом
        task.sendPing { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                guard let self, self.socket === task else { return }
                task.cancel(with: .goingAway, reason: nil)
                self.socket = nil
            }
        }
    }

    private func connect() {
        guard shouldConnect, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken,
              var parts = URLComponents(url: base.appendingPathComponent("live"), resolvingAgainstBaseURL: false) else { return }
        parts.scheme = parts.scheme == "http" ? "ws" : "wss"
        guard let url = parts.url else { return }
        var request = URLRequest(url: url)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let session = self.session ?? URLSession(configuration: Net.configuration())
        self.session = session
        let task = session.webSocketTask(with: request)
        socket = task
        task.resume()
        receive(task)
        // отправки до рукопожатия URLSession держит в очереди; пинг часов и повторный вход в комнату — на каждое открытие
        RoomLive.shared.onConnected()
    }

    private func receive(_ task: URLSessionWebSocketTask) {
        let owner = AccountStore.shared.sessionStamp
        task.receive { [weak self] result in
            Task { @MainActor in
                guard let self, self.socket === task else { return }
                guard owner == AccountStore.shared.sessionStamp else {
                    task.cancel(with: .goingAway, reason: nil)
                    self.socket = nil
                    return
                }
                switch result {
                case let .success(.string(text)):
                    self.handle(Data(text.utf8))
                    self.receive(task)
                case .success:
                    self.receive(task)
                case .failure:
                    self.socket = nil
                }
            }
        }
    }

    private struct LiveEvent: Decodable {
        var type: String
        var message: DMWireMessage?
        var peer: String?
        var threadID: String?
        var user: String?
        var at: Int?
        enum CodingKeys: String, CodingKey {
            case type, message, user, at, peer
            case threadID = "thread_id"
        }
    }

    private struct InboxEvent: Decodable { var item: InboxItem }
    private struct EventKind: Decodable { var type: String }

    func handle(_ data: Data) {
        // групповые чаты (COMMUNITY Э6) — тем же сокетом; разбираем их до `LiveEvent`: у группового сообщения нет
        // `thread_id`, и разбор как ЛС падал бы целиком — событие терялось
        guard let kind = try? JSONDecoder().decode(EventKind.self, from: data) else { return }
        if kind.type.hasPrefix("group.") {
            GroupsStore.shared.receive(data)
            return
        }
        // комнаты (Р5) — тем же сокетом: `room.*` и ответ на пинг часов
        if kind.type.hasPrefix("room.") || kind.type == "pong" {
            RoomLive.shared.receive(data)
            return
        }
        guard let ev = try? JSONDecoder().decode(LiveEvent.self, from: data) else { return }
        switch ev.type {
        case "social.changed":
            guard let peer = ev.peer, FriendsCore.validNick(peer) else { return }
            (contacts ?? .shared).socialChanged(peer)
        case "dm.message", "dm.edit", "dm.delete":
            guard let m = ev.message?.model else { return }
            guard !unavailable.contains(m.threadID), threads.contains(where: { $0.id == m.threadID }) else {
                Task { await load() }
                return
            }
            messages = DMWire.upsert(messages, m)
            if ev.type == "dm.message", m.from != me {
                serverUnread[m.threadID, default: 0] += 1
                if openThread == m.threadID { Task { await loadThread(m.threadID) } }
            }
        case "dm.read":
            guard let id = ev.threadID, ev.user != me, let at = ev.at else { return }
            threads = threads.map { var th = $0; if th.id == id { th.peerReadAt = max(th.peerReadAt, at) }; return th }
        case "inbox.item":
            // Реакции и предложения друзей едут по тому же сокету (PACK_2 §12–§13).
            guard let ev = try? JSONDecoder().decode(InboxEvent.self, from: data) else { return }
            InboxStore.shared.receive(ev.item)
        default:
            break
        }
    }
}
