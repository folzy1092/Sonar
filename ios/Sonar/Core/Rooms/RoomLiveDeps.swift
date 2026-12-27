import Foundation

// Боевые зависимости комнат (`RoomLive`): REST через `APIClient`, сокет `DMStore`, часы и таймеры системы.

/// Сокет `/api/live` живёт, пока открыт экран сообщений (`DMStore.run`). Комнатам он нужен и без этого экрана — этот
/// «ведущий» держит цикл `DMStore.run()`, пока открыт экран комнат или есть комната, и отпускает, когда не нужен.
@MainActor
final class RoomSocketKeeper {
    static let shared = RoomSocketKeeper()
    private var task: Task<Void, Never>?

    func keep(_ on: Bool) {
        if on, task == nil {
            task = Task { await DMStore.shared.run() }
        } else if !on, let running = task {
            running.cancel()
            task = nil
        }
    }
}

extension APIClient {
    func stageRoomQueue(_ part: RoomSeed.Part) async throws -> RoomSeed.Ack {
        try await send("POST", "rooms/queue/part", body: part, as: RoomSeed.Ack.self)
    }

    func createRoom(_ manifest: RoomSeed.Manifest) async throws -> Room {
        try await send("POST", "rooms/queue/create", body: manifest, as: Room.self)
    }
}

extension RoomLiveDeps {
    private struct InviteBody: Encodable { var username: String }
    private struct InviteReply: Decodable { var sent: Bool }
    private struct Lossy<T: Decodable & Sendable>: Decodable, Sendable {
        var value: T?
        init(from decoder: Decoder) throws { value = try? T(from: decoder) }
    }
    private struct ListReply: Decodable, Sendable {
        var rooms: [Lossy<Room>]?
        var invites: [Lossy<RoomInvite>]?
    }
    private struct ConfigReply: Decodable {
        struct Limit: Decodable {
            var free: Int?
            var deep: Int?
        }
        var roomLimit: Limit?
        var blendVersion: Int?
        enum CodingKeys: String, CodingKey {
            case roomLimit = "room_limit", blendVersion = "room_blend_version"
        }
    }

    @MainActor
    private static func client() throws -> APIClient {
        if OfflineFlag.isOn { throw APIError(status: 0, code: "offline", message: t("Нет доступа к сети: включён офлайн-режим")) }
        guard let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else {
            throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar"))
        }
        return APIClient(base: base, token: token)
    }

    static func segment(_ id: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "_-")
        return id.addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
    }

    /// Карточки: сначала то, что уже есть на телефоне (Любимые, очередь плеера), остальное — у сервисов.
    @MainActor
    private static func lookUp(_ refs: [String]) async -> [String: Track] {
        var known: [String: Track] = [:]
        for track in LibraryStore.shared.liked { known[track.ref] = track }
        for track in PlaybackEngine.shared.tracks { known[track.ref] = track }
        var out: [String: Track] = [:]
        for ref in refs { if let track = known[ref] { out[ref] = track } }
        let rest = refs.filter { out[$0] == nil }
        if !rest.isEmpty { out.merge(await MusicCore.shared.tracks(refs: rest)) { mine, _ in mine } }
        return out
    }

    @MainActor
    private static func selectionAccess() -> RoomSelection.Access? {
        let account = AccountStore.shared, settings = SettingsStore.shared
        guard !OfflineMode.shared.isOn, !OfflineFlag.isOn, account.signedIn, account.reachable,
              account.banned == nil, account.smartPlaylistScope != .device,
              let me = account.user?.username, !me.isEmpty,
              let privacy = PrivateSession.shared.mark, let revision = settings.roomVisibilityRevision,
              RoomSelection.visible(room: settings.string("privacy.room_visible"),
                                    playing: settings.string("privacy.now_playing")) else { return nil }
        let stamp = account.sessionStamp
        return RoomSelection.Access(username: me, session: stamp.epoch, server: stamp.serverRevision,
                                    privacy: privacy, visibility: revision, offline: OfflineFlag.revision)
    }

    /// Только уже полученные карточки этого сеанса и изменения на самом устройстве.
    @MainActor
    private static func selectionCards(_ cached: [String: Track]) -> [String: Track] {
        var current = cached
        for track in PlaybackEngine.shared.tracks where cached[track.ref] != nil { current[track.ref] = track }
        for track in LibraryStore.shared.liked where cached[track.ref] != nil { current[track.ref] = track }
        let removed = RemovedTracks.shared.refs
        return current.filter { !removed.contains($0.key) }
    }

    static var live: RoomLiveDeps {
        RoomLiveDeps(
            me: { AccountStore.shared.user?.username ?? "" },
            selection: { PlaybackEngine.shared.roomSelectionGeneration },
            usable: { !OfflineFlag.isOn && AccountStore.shared.sessionToken != nil },
            localNow: { Int(Date().timeIntervalSince1970 * 1000) },
            send: { try await DMStore.shared.sendRaw($0) },
            list: {
                let reply = try await client().send("GET", "rooms", as: ListReply.self)
                return RoomList(rooms: (reply.rooms ?? []).compactMap(\.value), invites: (reply.invites ?? []).compactMap(\.value))
            },
            limits: {
                let reply = try await client().send("GET", "config", as: ConfigReply.self)
                guard let free = reply.roomLimit?.free, let deep = reply.roomLimit?.deep else { return nil }
                return RoomLimit(free: free, deep: deep, blend: reply.blendVersion == 1)
            },
            postPart: { try await client().stageRoomQueue($0) },
            create: { try await client().createRoom($0) },
            invite: { room, username in
                try await client().send("POST", "rooms/\(segment(room))/invite", body: InviteBody(username: username), as: InviteReply.self).sent
            },
            enter: { try await client().enterRoom($0, password: $1, blend: $2) },
            access: { try await client().roomAccess($0, change: $1) },
            remove: { try await client().removeRoomMember($0, username: $1, rev: $2) },
            after: { ms, work in
                let task = Task {
                    try? await Task.sleep(for: .milliseconds(ms))
                    if Task.isCancelled { return }
                    work()
                }
                return { task.cancel() }
            },
            pause: { ms in try? await Task.sleep(for: .milliseconds(ms)) },
            fetchTracks: { await lookUp($0) },
            selectionAccess: { selectionAccess() },
            selectionCards: { selectionCards($0) },
            keepSocket: { RoomSocketKeeper.shared.keep($0) },
            connected: { DMStore.shared.isLive },
            say: { text, actions in RoomLive.sayHook?(text, actions) },
            session: { AccountStore.shared.buildAccessSessionEpoch },
            blendAccess: { (!RemoteFlags.shared.isOff(RemoteFlags.blend), SonarDeep.mine().deep) })
    }
}

struct RoomAccess: Decodable, Equatable, Sendable {
    let version: Int
    let paused: Bool
    let passwordRequired: Bool
    var canRemove: Bool? = nil

    enum CodingKeys: String, CodingKey {
        case version, paused
        case passwordRequired = "password_required"
        case canRemove = "can_remove"
    }

    enum Change: Encodable, Sendable {
        case pause(Int, Bool)
        case password(Int, String)
        case removePassword(Int)

        enum CodingKeys: String, CodingKey { case version, paused, password }

        func encode(to encoder: Encoder) throws {
            var data = encoder.container(keyedBy: CodingKeys.self)
            switch self {
            case let .pause(version, paused):
                try data.encode(version, forKey: .version)
                try data.encode(paused, forKey: .paused)
            case let .password(version, password):
                try data.encode(version, forKey: .version)
                try data.encode(password, forKey: .password)
            case let .removePassword(version):
                try data.encode(version, forKey: .version)
                try data.encodeNil(forKey: .password)
            }
        }
    }

    static func valid(_ password: String) -> Bool {
        password.unicodeScalars.count <= 128 && !password.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    @MainActor static func message(_ code: String) -> String {
        switch code {
        case "entry_paused": t("Хост приостановил вход в комнату")
        case "wrong_password": t("Неверный пароль комнаты")
        case "password_required": t("Пароль комнаты")
        case "too_many": t("Слишком много попыток. Попробуй через минуту")
        case "stale": t("Настройки входа изменились. Проверь их ещё раз.")
        default: RoomLive.roomErrorText(code)
        }
    }
}

extension APIClient {
    func removeRoomMember(_ id: String, username: String, rev: Int) async throws -> Room {
        struct Body: Encodable { let username: String; let rev: Int }
        return try await send("POST", "rooms/\(RoomLiveDeps.segment(id))/remove", body: Body(username: username, rev: rev))
    }

    func roomAccess(_ id: String, change: RoomAccess.Change?) async throws -> RoomAccess {
        try await send(change == nil ? "GET" : "POST", "rooms/\(RoomLiveDeps.segment(id))/access", body: change)
    }

    func enterRoom(_ id: String, password: String, blend: Bool = false) async throws -> Room {
        struct Body: Encodable {
            let password: String
            let transport_version: Int
        }
        return try await send("POST", "rooms/\(RoomLiveDeps.segment(id))/enter", body: Body(password: password, transport_version: blend ? 3 : 2))
    }
}
