import Foundation
import Observation

/// Друзья на iPhone (этап 4, API.md «Друзья») — зеркало ПК `lib/friends-core.ts` + `friends.svelte.ts`, **правила в обоих
/// местах**: кнопка отношения, позиция трека друга, разбор ответов. Запросы — `APIClient` с сессией аккаунта.

struct FriendMember: Codable, Hashable, Sendable, Identifiable {
    var username: String
    var displayName: String
    var avatarURL: String?
    var blocked: Bool? = nil
    var id: String { username }

    enum CodingKeys: String, CodingKey {
        case username, blocked
        case displayName = "display_name"
        case avatarURL = "avatar_url"
    }
}

struct FriendRequest: Codable, Hashable, Sendable, Identifiable {
    var id: String
    var user: FriendMember
    var createdAt: Int64

    enum CodingKeys: String, CodingKey {
        case id, user
        case createdAt = "created_at"
    }
}

struct FriendRelation: Codable, Equatable, Sendable {
    enum Kind: String, Codable, Sendable {
        case none, pendingOut = "pending_out", pendingIn = "pending_in", friend, me = "self", blocked
    }

    var relation: Kind
    var requestID: String?
    var mutual: Int?
    var canRequest: Bool?

    enum CodingKeys: String, CodingKey {
        case relation, mutual
        case requestID = "request_id"
        case canRequest = "can_request"
    }
}

struct FriendNowTrack: Codable, Hashable, Sendable {
    var ref: String
    var title: String
    var artist: String
    var coverURL: String?
    var durationMs: Int?
    var positionMs: Int64
    var updatedAt: Int64

    enum CodingKeys: String, CodingKey {
        case ref, title, artist
        case coverURL = "cover_url"
        case durationMs = "duration_ms"
        case positionMs = "position_ms"
        case updatedAt = "updated_at"
    }
}

struct FriendNow: Codable, Hashable, Sendable, Identifiable {
    var user: FriendMember
    var nowPlaying: FriendNowTrack?
    var device: String?
    var id: String { user.username }

    enum CodingKeys: String, CodingKey {
        case user, device
        case nowPlaying = "now_playing"
    }
}

/// Действие кнопки отношения в профиле.
enum RelationAction: Equatable, Sendable {
    case send, cancel, accept, remove, unblock
}

struct RelationButton: Equatable, Sendable {
    /// Ключ перевода (тот же, что на ПК).
    var label: String
    var action: RelationAction?
    var primary: Bool
}

enum FriendsCore {
    /// Как ПК `relationButton`.
    static func button(_ r: FriendRelation?) -> RelationButton? {
        guard let r else { return nil }
        switch r.relation {
        case .me: return nil
        case .none:
            return r.canRequest == false ? RelationButton(label: "Не принимает заявки", action: nil, primary: false)
                : RelationButton(label: "Добавить в друзья", action: .send, primary: true)
        case .pendingOut: return RelationButton(label: "Запрос отправлен", action: .cancel, primary: false)
        case .pendingIn: return RelationButton(label: "Принять заявку", action: .accept, primary: true)
        case .friend: return RelationButton(label: "В друзьях", action: .remove, primary: false)
        case .blocked: return RelationButton(label: "Разблокировать", action: .unblock, primary: false)
        }
    }

    /// Как ПК `livePosition`: снимок на `updatedAt` по часам сервера + прошедшее; не дальше длины трека.
    static func livePosition(_ np: FriendNowTrack, serverNow: Int64, elapsedMs: Int64 = 0) -> Int64 {
        let at = np.positionMs + max(0, serverNow - np.updatedAt) + max(0, elapsedMs)
        if let d = np.durationMs, d > 0 { return min(at, Int64(d)) }
        return at
    }

    static func cleanNick(_ s: String) -> String {
        var v = s.trimmingCharacters(in: .whitespacesAndNewlines)
        if v.hasPrefix("@") { v.removeFirst() }
        return v.lowercased()
    }

    /// Ник — по правилам логина сервера (`[a-z0-9_.]{3,32}`); чужое из ссылки `sonar://user/…` не пускаем в запросы.
    static func validNick(_ s: String) -> Bool {
        let v = cleanNick(s)
        return (3 ... 32).contains(v.count) && v.unicodeScalars.allSatisfy {
            ("a" ... "z").contains($0) || ("0" ... "9").contains($0) || $0 == "_" || $0 == "."
        }
    }

    /// Ник в пути запроса: только допустимые знаки, остальное кодируется (как `encodeURIComponent` на ПК).
    static func pathNick(_ s: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "._")
        return cleanNick(s).addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
    }
}

/// Состояние друзей и запросы. Без входа или в офлайне — тихо пусто.
@MainActor
@Observable
final class FriendsStore {
    static let shared: FriendsStore = makeLive()

    private static func makeLive() -> FriendsStore {
        let store = FriendsStore()
        store.invalidatePeer = { name in
            DMStore.shared.clearPeer(name)
            InboxStore.shared.clearPeer(name)
            RoomLive.shared.clearPeer(name)
            FriendsStore.clearToast?(name)
        }
        store.reloadSocial = reload
        return store
    }

    private static func reload() async {
        async let dm: Void = DMStore.shared.load()
        async let rooms: Void = RoomLive.shared.load()
        async let inbox: Void = InboxStore.shared.load()
        _ = await (dm, rooms, inbox)
    }
    static var clearToast: (@MainActor (String) -> Void)?
    @ObservationIgnored var invalidatePeer: (@MainActor (String) -> Void)?
    @ObservationIgnored var reloadSocial: (@MainActor () async -> Void)?
    static let nowEvery: TimeInterval = 30

    private(set) var visibilityRevision = 0
    struct Scope: Equatable, Sendable {
        let session: AccountStore.SessionStamp
        let revision: UInt64
    }
    @ObservationIgnored private let overrideClient: APIClient?
    @ObservationIgnored private let session: @MainActor () -> AccountStore.SessionStamp
    private(set) var revision: UInt64 = 0
    private var owner: AccountStore.SessionStamp?
    private var socialTicket = UUID()
    private var nowTicket = UUID()
    private var people: [FriendMember]?
    private var received: [FriendRequest] = []
    private var sent: [FriendRequest] = []
    private var playing: [FriendNow] = []
    private var clock: Int64 = 0
    private var timestamp = Date.distantPast

    init(client: APIClient? = nil, session: @escaping @MainActor () -> AccountStore.SessionStamp = { AccountStore.shared.sessionStamp }) {
        overrideClient = client
        self.session = session
    }

    var scope: Scope { Scope(session: session(), revision: revision) }
    var list: [FriendMember]? { owner == session() ? people : nil }
    var incoming: [FriendRequest] { owner == session() ? received : [] }
    var outgoing: [FriendRequest] { owner == session() ? sent : [] }
    var now: [FriendNow] { owner == session() ? playing : [] }
    var serverNow: Int64 { owner == session() ? clock : 0 }
    var receivedAt: Date { owner == session() ? timestamp : .distantPast }

    private var client: APIClient? {
        if let overrideClient, !OfflineFlag.isOn { return overrideClient }
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    var available: Bool { client != nil }

    /// Без входа или в офлайне — честная ошибка, а не тихий «успех».
    private func needClient() throws -> APIClient {
        if OfflineFlag.isOn { throw APIError(status: 0, code: "offline", message: t("Нет доступа к сети: включён офлайн-режим")) }
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        return client
    }

    /// Шапка публичного профиля глазами меня (`GET /public/users/{u}`): имя, аватар, что играет, лица друзей.
    func profile(_ username: String) async -> FriendProfile? {
        guard let client else { return nil }
        let start = scope
        let result = try? await client.send("GET", "public/users/\(FriendsCore.pathNick(username))", as: FriendProfile.self)
        guard current(start), let result, FriendsCore.cleanNick(result.username) == FriendsCore.cleanNick(username) else { return nil }
        return result
    }

    /// Любимые профиля страницами («и ещё N», FIXES Э5в §1): `after` — сколько уже показано.
    struct LikesPage: Decodable, Sendable {
        var count: Int
        var tracks: [InboxCard]
        var next: Int?
    }

    func likes(_ username: String, after: Int) async throws -> LikesPage {
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        let start = scope
        let result = try await client.send("GET", "public/users/\(FriendsCore.pathNick(username))/likes",
                                     query: [("after", "\(max(0, after))"), ("limit", "50")], as: LikesPage.self)
        guard current(start) else { throw CancellationError() }
        return result
    }

    /// Офлайн или выход: старые друзья и их треки не висят на экране.
    func reset() {
        owner = session()
        revision &+= 1
        visibilityRevision &+= 1
        people = nil
        received = []
        sent = []
        playing = []
        clock = 0
        timestamp = .distantPast
    }

    private func prepare() {
        if owner != session() {
            if owner == nil { owner = session() } else { reset() }
        }
    }

    private func current(_ start: Scope) -> Bool {
        !Task.isCancelled && scope == start && available
    }

    private struct ListBody: Decodable { var friends: [FriendMember] }
    private struct RequestsBody: Decodable { var incoming: [FriendRequest]; var outgoing: [FriendRequest] }
    private struct NowBody: Decodable { var now: Int64; var friends: [FriendNow] }
    private struct UsersBody: Decodable { var users: [FriendMember] }
    private struct SendBody: Encodable { var username: String }

    func refresh() async {
        guard let client else { return }
        prepare()
        let start = scope, ticket = UUID()
        socialTicket = ticket
        let friends = try? await client.send("GET", "friends", as: ListBody.self)
        guard current(start), socialTicket == ticket else { return }
        if let friends {
            if let people, Set(people.map(\.username)) != Set(friends.friends.map(\.username)) {
                visibilityRevision &+= 1
            }
            people = friends.friends
        }
        if let r = try? await client.send("GET", "friends/requests", as: RequestsBody.self), current(start), socialTicket == ticket {
            received = r.incoming
            sent = r.outgoing
        }
    }

    func loadNow() async {
        guard let client else { reset(); return }
        prepare()
        let start = scope, ticket = UUID()
        nowTicket = ticket
        guard let r = try? await client.send("GET", "friends/now", as: NowBody.self),
              current(start), nowTicket == ticket else { return }
        playing = r.friends
        clock = r.now
        timestamp = Date()
    }

    func search(_ q: String) async -> [FriendMember] {
        guard let client else { return [] }
        let start = scope
        let result = try? await client.send("GET", "users/search", query: [("q", q)], as: UsersBody.self)
        return current(start) ? result?.users ?? [] : []
    }

    func relation(_ username: String) async throws -> FriendRelation {
        let start = scope
        let result = try await needClient().send("GET", "users/\(FriendsCore.pathNick(username))/relation", as: FriendRelation.self)
        guard current(start) else { throw CancellationError() }
        return result
    }

    enum Viewer: String, CaseIterable, Sendable {
        case guest, friend, blocked
        var title: String {
            switch self {
            case .guest: "Гость"
            case .friend: "Друг"
            case .blocked: "В блокировке"
            }
        }
    }

    private struct Hidden: Decodable { let visible: Bool }

    /// Отсутствие проекции допустимо только для явного ответа visible=false.
    func preview(_ viewer: Viewer) async throws -> FriendProfile? {
        let start = scope, client = try needClient()
        let route = "friends/preview/" + viewer.rawValue
        if viewer == .blocked {
            let result = try await client.send("GET", route, as: Hidden.self)
            guard current(start), !result.visible else { throw CancellationError() }
            return nil
        }
        let result = try await client.send("GET", route, as: FriendProfile.self)
        guard current(start) else { throw CancellationError() }
        return result
    }

    func previewLikes(_ viewer: Viewer, after: Int) async throws -> LikesPage {
        guard viewer != .blocked else { throw CancellationError() }
        let start = scope
        let page = try await needClient().send("GET", "friends/preview/" + viewer.rawValue + "/likes",
                                               query: [("after", "\(max(0, after))")], as: LikesPage.self)
        guard current(start) else { throw CancellationError() }
        return page
    }

    func send(_ username: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("POST", "friends/requests", body: SendBody(username: FriendsCore.cleanNick(username)))
        guard current(start) else { throw CancellationError() }
        await refresh()
    }

    func accept(_ id: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("POST", "friends/requests/\(id)/accept")
        guard current(start) else { throw CancellationError() }
        visibilityRevision &+= 1
        await refresh()
    }

    func decline(_ id: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("POST", "friends/requests/\(id)/decline")
        guard current(start) else { throw CancellationError() }
        await refresh()
    }

    /// Сервер не сообщает причину изменения. Сначала убираем относящиеся к
    /// собеседнику строки, затем перечитываем разрешённое для обеих сторон.
    func socialChanged(_ username: String) {
        let peer = FriendsCore.cleanNick(username)
        guard FriendsCore.validNick(peer) else { return }
        reset()
        invalidatePeer?(peer)
        let expected = scope
        Task { [weak self] in
            guard let self, self.current(expected) else { return }
            async let contacts: Void = self.refresh()
            async let playing: Void = self.loadNow()
            await self.reloadSocial?()
            _ = await (contacts, playing)
        }
    }

    func remove(_ username: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("DELETE", "friends/\(FriendsCore.pathNick(username))")
        guard current(start) else { throw CancellationError() }
        reset()
        await refresh()
    }

    func block(_ username: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("POST", "users/\(FriendsCore.pathNick(username))/block")
        guard start.session == session() else { throw CancellationError() }
        socialChanged(username)
    }

    func unblock(_ username: String) async throws {
        let start = scope, client = try needClient()
        try await client.call("DELETE", "users/\(FriendsCore.pathNick(username))/block")
        guard start.session == session() else { throw CancellationError() }
        socialChanged(username)
    }

    /// «Схожесть» (только друзьям); `nil` — сравнивать не с чем или не друг.
    func taste(_ username: String) async -> ServerTaste? {
        guard let client else { return nil }
        let start = scope
        let result = try? await client.send("GET", "users/\(FriendsCore.pathNick(username))/taste", as: ServerTaste.self)
        return current(start) ? result : nil
    }
}

/// Ответ `GET /users/{u}/taste` (API.md «Схожесть»).
struct ServerTaste: Decodable, Sendable {
    typealias Artist = FriendProfile.TopArtist
    struct TrackRow: Decodable, Sendable, Hashable { var ref: String; var title: String; var artist: String }
    var percent: Int
    var level: String
    var artists: [Artist]
    var tracks: [TrackRow]

    /// Если локально уже скрыли раздел, не показываем даже процент, который
    /// предыдущая версия сервера могла посчитать по прежнему составу.
    func visible(likes: Audience, stats: Audience) -> Self? {
        guard likes != .nobody || stats != .nobody,
              likes != .nobody || tracks.isEmpty, stats != .nobody || artists.isEmpty else { return nil }
        return self
    }

    var songs: [Track] {
        tracks.map { InboxCard(ref: $0.ref, title: $0.title, artist: $0.artist, coverURL: nil, durationMs: nil).track }
    }
}

/// Совместные плейлисты (API.md «Совместные плейлисты», как ПК `lib/collab.ts`): позвать друга, выйти — запросом,
/// состав и треки приезжают синком.
enum CollabClient {
    private struct InviteBody: Encodable { var username: String }

    @MainActor
    static func invite(_ playlistID: String, username: String) async throws {
        guard let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return }
        let client = APIClient(base: base, token: token)
        let id = playlistID.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? playlistID
        // только что созданный плейлист должен быть на сервере, иначе «Такого плейлиста нет»
        await SyncService.shared.syncNow()
        try await client.call("POST", "playlists/\(id)/collaborators", body: InviteBody(username: username))
        await SyncService.shared.syncNow()
    }

    @MainActor
    static func leave(_ playlistID: String, username: String) async throws {
        guard let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return }
        let client = APIClient(base: base, token: token)
        let id = playlistID.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? playlistID
        try await client.call("DELETE", "playlists/\(id)/collaborators/\(FriendsCore.pathNick(username))")
        await SyncService.shared.syncNow()
    }
}

/// Нужное iPhone из `PublicProfile` (API.md §1): шапка, что играет, друзья.
struct FriendProfile: Decodable, Sendable {
    struct Now: Decodable, Sendable {
        var ref: String?
        var title: String
        var artist: String
        var coverURL: String?
        var durationMs: Int?
        enum CodingKeys: String, CodingKey {
            case ref, title, artist
            case coverURL = "cover_url"
            case durationMs = "duration_ms"
        }
        /// Трек для реакции (PACK_2 §12) — только если сервер отдал ref.
        var track: Track? {
            guard let ref, !ref.isEmpty else { return nil }
            return InboxCard(ref: ref, title: title, artist: artist, coverURL: coverURL, durationMs: durationMs).track
        }
    }
    struct Friends: Decodable, Sendable { var count: Int; var users: [FriendMember] }
    struct TopArtist: Decodable, Hashable, Sendable {
        var name: String
        /// Есть — открывается страница исполнителя; нет (`null`) — поиск по имени.
        var ref: String?
        var avatarURL: String?
        /// Обложка самого слушаемого трека — когда у исполнителя нет своего фото.
        var coverURL: String?
        var plays: Int?
        var refVerified: Bool?
        var verifiedRef: String? {
            guard refVerified == true, let ref, ref.utf8.count <= 132,
                  let match = ref.range(of: #"^(?:(?:sc|ym)a:[1-9][0-9]{0,20}|spa:[a-zA-Z0-9]{22}|yta:[a-zA-Z0-9_-]{1,128})$"#,
                                        options: .regularExpression),
                  match == (ref.startIndex..<ref.endIndex) else { return nil }
            return ref
        }
        enum CodingKeys: String, CodingKey {
            case name, ref, plays
            case refVerified = "ref_verified"
            case avatarURL = "avatar_url"
            case coverURL = "cover_url"
        }
        /// Картинка плитки: фото исполнителя, иначе обложка трека.
        var imageURL: String? {
            if let url = avatarURL, !url.isEmpty { return url }
            if let url = coverURL, !url.isEmpty { return url }
            return nil
        }
    }
    /// Лайки — `InboxCard`: `duration_ms` у сервера бывает `null`.
    struct Likes: Decodable, Sendable { var count: Int?; var tracks: [InboxCard]? }
    /// Открытый плейлист профиля (FIXES Э5в §1): тап — экран плейлиста (`sharedList` с `@ник/id`).
    struct Playlist: Decodable, Sendable, Identifiable {
        var id: String
        var name: String
        var trackCount: Int
        var covers: [String]
        enum CodingKeys: String, CodingKey {
            case id, name, covers
            case trackCount = "track_count"
        }
    }
    var username: String
    var displayName: String
    var avatarURL: String?
    struct Summary: Decodable, Sendable {
        let plays: Int
        let totalMs: Int
        let tracks: Int
        let artists: Int
        enum CodingKeys: String, CodingKey {
            case plays, tracks, artists
            case totalMs = "total_ms"
        }
    }
    var stats: Summary?
    var topTracks: [InboxCard]?
    struct Last: Decodable, Sendable { let track: Now }
    var lastPlayed: Last?
    var nowPlaying: Now?
    var friends: Friends?
    var topArtists: [TopArtist]?
    /// `null` — сервер так отвечает, когда показывать нечего (раздел закрыт или пуст): синтезированный декод
    /// берёт `nil`, раздел не рисуется.
    var likes: Likes?
    var playlists: [Playlist]?
    var playlistCount: Int?
    /// У человека есть Sonar Deep (сервер шлёт `true` только если так; чужой тариф не раскрывается) — значок «Deep» у имени
    /// (`SonarDeep.deepBadgeText`, ПК `fromServerProfile` → `deep`).
    var deep: Bool?

    enum CodingKeys: String, CodingKey {
        case username, friends, likes, playlists, deep, stats
        case topTracks = "top_tracks"
        case lastPlayed = "last_played"
        case playlistCount = "playlist_count"
        case displayName = "display_name"
        case avatarURL = "avatar_url"
        case nowPlaying = "now_playing"
        case topArtists = "top_artists"
    }
}
