import Foundation
import Observation

/// Друзья на iPhone (этап 4, API.md «Друзья») — зеркало ПК `lib/friends-core.ts` + `friends.svelte.ts`, **правила в обоих
/// местах**: кнопка отношения, позиция трека друга, разбор ответов. Запросы — `APIClient` с сессией аккаунта.

struct FriendMember: Codable, Hashable, Sendable, Identifiable {
    var username: String
    var displayName: String
    var avatarURL: String?
    var id: String { username }

    enum CodingKeys: String, CodingKey {
        case username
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
    static let shared = FriendsStore()
    static let nowEvery: TimeInterval = 30

    private(set) var visibilityRevision = 0
    private(set) var list: [FriendMember]?
    private(set) var incoming: [FriendRequest] = []
    private(set) var outgoing: [FriendRequest] = []
    private(set) var now: [FriendNow] = []
    private(set) var serverNow: Int64 = 0
    private(set) var receivedAt = Date()

    private var client: APIClient? {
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
        return try? await client.send("GET", "public/users/\(FriendsCore.pathNick(username))", as: FriendProfile.self)
    }

    /// Любимые профиля страницами («и ещё N», FIXES Э5в §1): `after` — сколько уже показано.
    struct LikesPage: Decodable, Sendable {
        var count: Int
        var tracks: [InboxCard]
        var next: Int?
    }

    func likes(_ username: String, after: Int) async throws -> LikesPage {
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        return try await client.send("GET", "public/users/\(FriendsCore.pathNick(username))/likes",
                                     query: [("after", "\(max(0, after))"), ("limit", "50")], as: LikesPage.self)
    }

    /// Офлайн или выход: старые друзья и их треки не висят на экране.
    func reset() {
        list = nil
        incoming = []
        outgoing = []
        now = []
    }

    private struct ListBody: Decodable { var friends: [FriendMember] }
    private struct RequestsBody: Decodable { var incoming: [FriendRequest]; var outgoing: [FriendRequest] }
    private struct NowBody: Decodable { var now: Int64; var friends: [FriendNow] }
    private struct UsersBody: Decodable { var users: [FriendMember] }
    private struct SendBody: Encodable { var username: String }

    func refresh() async {
        guard let client else { return }
        if let r = try? await client.send("GET", "friends", as: ListBody.self) {
            if let list, Set(list.map(\.username)) != Set(r.friends.map(\.username)) { visibilityRevision &+= 1 }
            list = r.friends
        }
        if let r = try? await client.send("GET", "friends/requests", as: RequestsBody.self) {
            incoming = r.incoming
            outgoing = r.outgoing
        }
    }

    func loadNow() async {
        guard client != nil else { reset(); return }
        guard let client, let r = try? await client.send("GET", "friends/now", as: NowBody.self) else { return }
        now = r.friends
        serverNow = r.now
        receivedAt = Date()
    }

    func search(_ q: String) async -> [FriendMember] {
        guard let client else { return [] }
        return (try? await client.send("GET", "users/search", query: [("q", q)], as: UsersBody.self))?.users ?? []
    }

    func relation(_ username: String) async throws -> FriendRelation {
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        return try await client.send("GET", "users/\(FriendsCore.pathNick(username))/relation", as: FriendRelation.self)
    }

    func send(_ username: String) async throws {
        let client = try needClient()
        try await client.call("POST", "friends/requests", body: SendBody(username: FriendsCore.cleanNick(username)))
        await refresh()
    }

    func accept(_ id: String) async throws {
        let client = try needClient()
        try await client.call("POST", "friends/requests/\(id)/accept")
        visibilityRevision &+= 1
        await refresh()
    }

    func decline(_ id: String) async throws {
        let client = try needClient()
        try await client.call("POST", "friends/requests/\(id)/decline")
        await refresh()
    }

    func remove(_ username: String) async throws {
        let client = try needClient()
        try await client.call("DELETE", "friends/\(FriendsCore.pathNick(username))")
        visibilityRevision &+= 1
        await refresh()
    }

    func block(_ username: String) async throws {
        let client = try needClient()
        try await client.call("POST", "users/\(FriendsCore.pathNick(username))/block")
        visibilityRevision &+= 1
        await refresh()
    }

    func unblock(_ username: String) async throws {
        let client = try needClient()
        try await client.call("DELETE", "users/\(FriendsCore.pathNick(username))/block")
        visibilityRevision &+= 1
    }

    /// «Схожесть» (только друзьям); `nil` — сравнивать не с чем или не друг.
    func taste(_ username: String) async -> ServerTaste? {
        guard let client else { return nil }
        return try? await client.send("GET", "users/\(FriendsCore.pathNick(username))/taste", as: ServerTaste.self)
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
        case username, friends, likes, playlists, deep
        case playlistCount = "playlist_count"
        case displayName = "display_name"
        case avatarURL = "avatar_url"
        case nowPlaying = "now_playing"
        case topArtists = "top_artists"
    }
}
