import Foundation
import Observation

/// Входящие от друзей (docs/PACK_2.md §12–§13, API.md «Реакции и предложения»): реакции на «сейчас играет» и
/// «Предложить в очередь». Правила — зеркало ПК `windows/src/lib/inbox-core.ts`, **менять в обоих местах**
/// (тест `InboxCoreTests`). Доставка: живое событие `inbox.item` (когда открыт WS сообщений, `DMStore`) и опрос
/// `GET /inbox?since=` раз в минуту, пока Sonar на экране.

struct InboxCard: Codable, Hashable, Sendable {
    var ref: String
    var title: String
    var artist: String
    var coverURL: String?
    var durationMs: Int?

    enum CodingKeys: String, CodingKey {
        case ref, title, artist
        case coverURL = "cover_url"
        case durationMs = "duration_ms"
    }

    init(ref: String, title: String, artist: String, coverURL: String?, durationMs: Int?) {
        self.ref = ref
        self.title = title
        self.artist = artist
        self.coverURL = coverURL
        self.durationMs = durationMs
    }

    init(_ track: Track) {
        self.init(ref: track.ref, title: track.title, artist: track.artist, coverURL: track.coverURL, durationMs: track.durationMs)
    }

    var track: Track {
        Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: durationMs ?? 0, coverURL: coverURL,
              url: nil, explicit: false, available: true)
    }
}

struct InboxItem: Codable, Hashable, Sendable, Identifiable {
    struct From: Codable, Hashable, Sendable {
        var username: String
        var displayName: String
        enum CodingKeys: String, CodingKey {
            case username
            case displayName = "display_name"
        }
    }

    var id: String
    /// `reaction` · `suggestion`
    var kind: String
    var from: From
    var track: InboxCard?
    var emoji: String?
    /// `next` · `queue` · `no`, `nil` — ещё не ответили.
    var answer: String?
    var createdAt: Int64
    var updatedAt: Int64
    var readAt: Int64? = nil

    enum CodingKeys: String, CodingKey {
        case id, kind, from, track, emoji, answer
        case createdAt = "created_at"
        case updatedAt = "updated_at"
        case readAt = "read_at"
    }

    var name: String { from.displayName.isEmpty ? from.username : from.displayName }
}

enum InboxAnswer: String, Sendable {
    case next, queue, no
}

enum InboxCore {
    /// Те же шесть, что `inbox.EMOJI` на сервере.
    static let reactions = ["🔥", "❤️", "😂", "😮", "😢", "👀"]
    static let keepMs: Int64 = 7 * 86_400_000
    /// Не чаще раза в 30 с от одного к одному — сервер ответит 429, кнопки гасим заранее.
    static let reactGapMs: Int64 = 30_000

    /// Слить свежие элементы со старыми: по id побеждает больший `updatedAt`; новые сверху.
    static func merge(_ old: [InboxItem], _ fresh: [InboxItem]) -> [InboxItem] {
        var byID = Dictionary(old.map { ($0.id, $0) }, uniquingKeysWith: { _, b in b })
        for i in fresh {
            if let was = byID[i.id], i.updatedAt < was.updatedAt { continue }
            byID[i.id] = i
        }
        return byID.values.sorted {
            $0.createdAt != $1.createdAt ? $0.createdAt > $1.createdAt : DuoMix.jsLess($0.id, $1.id)
        }
    }

    /// Курсор для `GET /inbox?since=`.
    static func cursor(_ items: [InboxItem]) -> Int64 {
        items.reduce(0) { max($0, $1.updatedAt) }
    }

    static func events(_ items: [InboxItem], kind: String, now: Int64) -> [InboxItem] {
        items.filter { $0.kind == kind && now - $0.createdAt < keepMs }
    }

    static func recent(_ items: [InboxItem], now: Int64) -> [InboxItem] {
        items.filter { now - $0.createdAt < keepMs && $0.track != nil }
    }

    /// Предложения, на которые ещё не ответили, — старые первыми (карточки по одной).
    static func pending(_ items: [InboxItem], now: Int64) -> [InboxItem] {
        recent(items, now: now)
            .filter { $0.kind == "suggestion" && $0.answer == nil }
            .sorted { $0.createdAt < $1.createdAt }
    }

    /// Реакции из свежей пачки, которых ещё не было, — для тоста после опроса (как ПК `newReactions`).
    static func newReactions(_ old: [InboxItem], _ fresh: [InboxItem]) -> [InboxItem] {
        let known = Set(old.map(\.id))
        return fresh.filter { $0.kind == "reaction" && $0.readAt == nil && !known.contains($0.id) }
    }

    static func canReact(_ lastSent: Int64?, now: Int64) -> Bool {
        guard let lastSent else { return true }
        return now - lastSent >= reactGapMs
    }

    /// Тост о реакции: «Костя 🔥 «Трек»» — как ПК `reactionText`.
    static func reactionText(_ i: InboxItem) -> String {
        "\(i.name) \(i.emoji ?? "") «\(i.track?.title ?? "")»"
    }
}

@MainActor
@Observable
final class InboxStore {
    static let shared = InboxStore()
    static let pollEvery: TimeInterval = 60
    static let notifyKey = "notify.reactions"

    private var stored: [InboxItem] = []
    private var stamp: AccountStore.SessionStamp?
    private var currentScope: Bool {
        stamp == AccountStore.shared.sessionStamp && owner == (AccountStore.shared.user?.id ?? "")
    }
    private(set) var items: [InboxItem] {
        get { currentScope ? stored : [] }
        set { stored = newValue }
    }
    /// Когда я последний раз реагировал другу (ник → мс).
    private(set) var sent: [String: Int64] = [:]
    /// Свежая реакция для тоста (`RootView` показывает и обнуляет).
    private var pendingToast: InboxItem?
    var toast: InboxItem? {
        get { currentScope ? pendingToast : nil }
        set { pendingToast = newValue }
    }
    private var owner = ""
    private var loading: UUID?
    private var pageAfter: InboxItem?
    /// Первая загрузка прошла: дальше новые реакции из опроса — тостом (до неё — старьё за неделю, без тостов).
    private var primed = false
    private var checking = Set<String>()

    func clearPeer(_ peer: String) {
        resetIfOtherAccount()
        checking.insert(peer)
        loading = nil
        pageAfter = nil
        primed = false
        let ids = items.filter { FriendsCore.cleanNick($0.from.username) == peer }.map(\.id)
        answering.subtract(ids)
        items = items.filter { FriendsCore.cleanNick($0.from.username) != peer }
        sent = sent.filter { FriendsCore.cleanNick($0.key) != peer }
        if let toast, FriendsCore.cleanNick(toast.from.username) == peer { self.toast = nil }
    }
    /// Предложения, на которые ответ уже ушёл: второй тап не ставит трек в очередь ещё раз.
    private(set) var answering: Set<String> = []
    @ObservationIgnored private var poller: Task<Void, Never>?

    static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    @ObservationIgnored private let overrideClient: APIClient?

    init(client: APIClient? = nil) { overrideClient = client }

    private var client: APIClient? {
        if let overrideClient, !OfflineFlag.isOn { return overrideClient }
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    private func needClient() throws -> APIClient {
        if OfflineFlag.isOn { throw APIError(status: 0, code: "offline", message: t("Нет доступа к сети: включён офлайн-режим")) }
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        return client
    }

    /// Предложения без ответа — карточки по одной, старые первыми.
    var waiting: [InboxItem] { InboxCore.pending(items, now: Self.nowMs()) }

    /// Что предлагали мне за неделю (экран «Друзья»).
    var suggested: [InboxItem] { InboxCore.events(items, kind: "suggestion", now: Self.nowMs()) }
    var reactions: [InboxItem] { InboxCore.events(items, kind: "reaction", now: Self.nowMs()) }

    func currentEvent(_ item: InboxItem) -> InboxItem? {
        items.first { InboxDelivery.matches(item, $0) }
    }

    func resolve(_ ref: String) async -> Track? {
        guard !OfflineFlag.isOn, !RemovedTracks.shared.refs.contains(ref) else { return nil }
        let found = await HTTP.$fresh.withValue(true) { await MusicCore.shared.track(ref: ref) }
        guard !OfflineFlag.isOn, !RemovedTracks.shared.refs.contains(ref),
              let found, found.ref == ref, found.available else { return nil }
        return found
    }

    func markRead(_ item: InboxItem) async throws {
        guard let row = currentEvent(item), row.readAt == nil else { return }
        let stamp = AccountStore.shared.sessionStamp
        let saved = try await needClient().send("POST", "inbox/\(item.id)/read", as: InboxItem.self)
        guard stamp == AccountStore.shared.sessionStamp, currentEvent(item) != nil, InboxDelivery.matches(item, saved) else { return }
        items = InboxCore.merge(items, [saved])
    }

    func canReact(to username: String) -> Bool {
        InboxCore.canReact(sent[username], now: Self.nowMs())
    }

    func resetIfOtherAccount() {
        guard !currentScope else { return }
        owner = AccountStore.shared.user?.id ?? ""
        stamp = AccountStore.shared.sessionStamp
        loading = nil
        items = []
        sent = [:]
        toast = nil
        primed = false
        pageAfter = nil
        answering = []
        checking = []
    }

    private struct ListBody: Decodable { var items: [InboxItem] }

    func load() async {
        resetIfOtherAccount()
        guard let client, loading == nil else { return }
        let ticket = UUID()
        loading = ticket
        defer { if loading == ticket { loading = nil } }
        while !Task.isCancelled {
            var query = [("since", String(pageAfter?.updatedAt ?? 0))]
            if let pageAfter { query.append(("since_id", pageAfter.id)) }
            guard let r = try? await client.send("GET", "inbox", query: query, as: ListBody.self),
                  currentScope, loading == ticket else { return }
            if let after = r.items.last { pageAfter = after }
            let fresh = InboxCore.newReactions(items, r.items)
            items = InboxCore.merge(items, r.items)
            if primed, let last = fresh.last, SettingsStore.shared.bool(Self.notifyKey) { toast = last }
            if r.items.count < 200 {
                primed = true
                return
            }
        }
    }

    /// Опрос, пока Sonar на экране (`SonarApp` включает на `.active`, выключает в фоне).
    func startPolling() {
        guard poller == nil else { return }
        poller = Task { [weak self] in
            while !Task.isCancelled {
                await self?.load()
                try? await Task.sleep(for: .seconds(Self.pollEvery))
            }
        }
    }

    func stopPolling() {
        poller?.cancel()
        poller = nil
    }

    /// Живое событие `inbox.item` (из WS сообщений).
    func receive(_ item: InboxItem) {
        resetIfOtherAccount()
        if checking.contains(FriendsCore.cleanNick(item.from.username)) {
            // Запоздалое событие сокета нельзя принять после смены прав. Проверяем через /inbox.
            Task { await load() }
            return
        }
        let known = items.contains { $0.id == item.id }
        items = InboxCore.merge(items, [item])
        if !known, item.kind == "reaction", item.readAt == nil, SettingsStore.shared.bool(Self.notifyKey) { toast = item }
    }

    private struct ReactBody: Encodable { var to: String; var ref: String; var emoji: String; var track: InboxCard }

    func react(to username: String, track: Track, emoji: String) async throws {
        guard canReact(to: username) else { return }
        let client = try needClient()
        sent[username] = Self.nowMs()
        try await client.call("POST", "reactions", body: ReactBody(to: username, ref: track.ref, emoji: emoji, track: InboxCard(track)))
    }

    /// Карточка трека с `kind: "track"` — как ПК `{...card, kind: 'track'}`.
    private struct SuggestCard: Encodable {
        var card: InboxCard
        enum Key: String, CodingKey { case kind }
        func encode(to encoder: Encoder) throws {
            try card.encode(to: encoder)
            var c = encoder.container(keyedBy: Key.self)
            try c.encode("track", forKey: .kind)
        }
    }
    private struct SuggestBody: Encodable { var to: String; var track: SuggestCard }

    func suggest(to username: String, track: Track) async throws {
        let client = try needClient()
        try await client.call("POST", "suggestions", body: SuggestBody(to: username, track: SuggestCard(card: InboxCard(track))))
    }

    private struct AnswerBody: Encodable { var action: String }

    /// Ответ сервера: элемент и `repeat` — на этот вопрос уже так ответили (другое устройство, повтор запроса).
    private struct Answered: Decodable {
        var item: InboxItem
        var repeated: Bool
        enum Key: String, CodingKey { case repeated = "repeat" }
        init(from decoder: Decoder) throws {
            item = try InboxItem(from: decoder)
            repeated = try decoder.container(keyedBy: Key.self).decodeIfPresent(Bool.self, forKey: .repeated) ?? false
        }
    }

    func answer(_ item: InboxItem, _ action: InboxAnswer) async throws {
        guard let row = currentEvent(item), row.answer == nil, row.kind == "suggestion",
              !answering.contains(item.id) else { return }
        let client = try needClient()
        let stamp = AccountStore.shared.sessionStamp
        answering.insert(item.id)
        defer { if stamp == AccountStore.shared.sessionStamp { answering.remove(item.id) } }
        do {
            try await InboxDelivery.answer(item, action, current: {
                guard stamp == AccountStore.shared.sessionStamp, !OfflineFlag.isOn else { return nil }
                return currentEvent(item)
            }, resolve: { await resolve($0) }, post: {
                let saved = try await client.send("POST", "suggestions/\(item.id)/answer",
                                                  body: AnswerBody(action: action.rawValue), as: Answered.self)
                return (saved.item, saved.repeated)
            }, accept: { items = InboxCore.merge(items, [$0]) }, enqueue: { track, next in
                guard !RemovedTracks.shared.refs.contains(track.ref) else { return }
                PlaybackEngine.shared.enqueue(track, next: next)
            })
        } catch {
            guard stamp == AccountStore.shared.sessionStamp, !Task.isCancelled, currentEvent(item) != nil else { return }
            if let api = error as? APIError, api.code == "answered" { await load(); return }
            if error is InboxDelivery.Failure {
                throw APIError(status: 404, code: "missing_track", message: t("Объект больше недоступен"))
            }
            throw error
        }
    }
}
