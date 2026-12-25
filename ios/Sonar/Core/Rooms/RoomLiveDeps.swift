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
        enum CodingKeys: String, CodingKey { case roomLimit = "room_limit" }
    }

    @MainActor
    private static func client() throws -> APIClient {
        if OfflineFlag.isOn { throw APIError(status: 0, code: "offline", message: t("Нет доступа к сети: включён офлайн-режим")) }
        guard let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else {
            throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar"))
        }
        return APIClient(base: base, token: token)
    }

    private static func segment(_ id: String) -> String {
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
                return RoomLimit(free: free, deep: deep)
            },
            postPart: { try await client().stageRoomQueue($0) },
            create: { try await client().createRoom($0) },
            invite: { room, username in
                try await client().send("POST", "rooms/\(segment(room))/invite", body: InviteBody(username: username), as: InviteReply.self).sent
            },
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
            keepSocket: { RoomSocketKeeper.shared.keep($0) },
            connected: { DMStore.shared.isLive },
            say: { text, actions in RoomLive.sayHook?(text, actions) })
    }
}
