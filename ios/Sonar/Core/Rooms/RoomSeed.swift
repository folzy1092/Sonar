import Foundation

/// Снимок предпросмотра. В запрос попадают только каталожные ссылки и поля манифеста.
/// Порядок, включая сыгранные строки и дубли, берём из плеера до выбора режима.
struct RoomSeed: Sendable {
    enum Mode: CaseIterable, Sendable { case all, current, empty }

    private static let catalog = try! NSRegularExpression(
        pattern: #"\A(?:(?:sc|ym):[0-9]{1,24}|yt:[a-zA-Z0-9_-]{1,32}|sp:[a-zA-Z0-9]{1,32}|vk:-?[0-9]{1,20}_[0-9]{1,20})\z"#)
    static func shareable(_ track: Track) -> Bool {
        track.available && catalogRef(track.ref)
    }

    static func catalogRef(_ ref: String) -> Bool {
        ref.utf8.count <= 45 &&
            catalog.firstMatch(in: ref, range: NSRange(location: 0, length: ref.utf16.count)) != nil
    }

    let mode: Mode
    let requestID: String
    let generation: Int
    private(set) var refs: [String] = []
    private var slots: [Int] = []
    private(set) var skipped = 0
    private(set) var currentAvailable = false
    private(set) var pos = 0
    private(set) var positionMs = 0
    private(set) var playing = false

    init(_ queue: PlaybackSnapshot?, playing: Bool, generation: Int, mode: Mode, requestID: String = UUID().uuidString) {
        self.mode = mode
        self.requestID = requestID
        self.generation = mode == .empty ? 0 : generation
        guard mode != .empty, let queue, !RoomContext.isRoom(queue.context) else { return }
        for (index, slot) in queue.order.enumerated() where mode == .all || index == queue.pos {
            guard queue.tracks.indices.contains(slot), Self.shareable(queue.tracks[slot]) else {
                skipped += 1
                continue
            }
            if index == queue.pos {
                currentAvailable = true
                pos = refs.count
                self.playing = playing
                if queue.position.isFinite {
                    positionMs = Int((min(86_401, max(0, queue.position)) * 1000).rounded())
                }
            }
            slots.append(slot)
            refs.append(queue.tracks[slot].ref)
        }
    }

    var valid: Bool {
        (mode == .empty || !refs.isEmpty) && refs.count <= RoomCore.maxQueue && positionMs <= 86_400_000
    }

    /// Продвижение по тому же треку не меняет выбор. Повтор отправляет исходное время.
    func sameSelection(as other: Self) -> Bool {
        generation == other.generation && mode == other.mode && pos == other.pos && skipped == other.skipped &&
            currentAvailable == other.currentAvailable && slots == other.slots && refs == other.refs
    }

    struct Part: Encodable, Sendable {
        let requestID: String
        let total: Int
        let part: Int
        let refs: [String]
        enum CodingKeys: String, CodingKey {
            case requestID = "request_id"
            case total, part, refs
        }
    }

    struct Ack: Decodable, Sendable {
        let part: Int
        let total: Int
    }

    struct Manifest: Encodable, Sendable {
        let requestID: String
        let total: Int
        let pos: Int
        let positionMs: Int
        let playing: Bool
        let invite: [String]
        enum CodingKeys: String, CodingKey {
            case requestID = "request_id"
            case positionMs = "position_ms"
            case total, pos, playing, invite
        }
    }

    @MainActor
    func send(invite: [String], post: @MainActor (Part) async throws -> Ack, finish: @MainActor (Manifest) async throws -> Room,
              active: @MainActor () -> Bool) async throws -> Room {
        @MainActor func check() throws {
            try Task.checkCancellation()
            guard active() else { throw APIError(status: 0, code: "queue_changed", message: "") }
        }
        guard valid else { throw APIError(status: 0, code: "bad_queue", message: "") }
        let total = refs.count
        for offset in stride(from: 0, to: total, by: 100) {
            try check()
            let part = Part(requestID: requestID, total: total, part: offset / 100,
                            refs: Array(refs[offset ..< min(offset + 100, total)]))
            let receipt = try await post(part)
            guard receipt.part == part.part, receipt.total == total else {
                throw APIError(status: 0, code: "queue_incomplete", message: "")
            }
        }
        try check()
        let room = try await finish(Manifest(requestID: requestID, total: total, pos: pos,
                                             positionMs: positionMs, playing: playing, invite: invite))
        try check()
        return room
    }
}
