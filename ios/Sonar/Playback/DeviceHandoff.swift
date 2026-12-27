import Foundation
import Observation

/// Передаётся только карточка трека. Ссылки на поток и локальные пути остаются на устройстве.
struct HandoffTrack: Codable, Equatable, Sendable {
    let ref: String
    let title: String
    let artist: String
    let durationMs: Int
    let explicit: Bool

    enum CodingKeys: String, CodingKey {
        case ref, title, artist, explicit
        case durationMs = "duration_ms"
    }

    var valid: Bool {
        ref.wholeMatch(of: #/(?:sc|ym|yt):[a-zA-Z0-9_-]{1,160}/#) != nil &&
            (1...86_400_000).contains(durationMs) && title.count <= 512 && artist.count <= 512 &&
            !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    func accepts(_ candidate: HandoffTrack, measured: Double) -> Bool {
        guard valid, candidate.valid, ref == candidate.ref, explicit == candidate.explicit,
              measured.isFinite, measured > 0, abs(measured * 1000 - Double(durationMs)) <= 1000,
              abs(candidate.durationMs - durationMs) <= 1000 else { return false }
        func clean(_ value: String) -> String { value.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
        return clean(title) == clean(candidate.title) && clean(artist) == clean(candidate.artist)
    }
}

struct HandoffRequest: Encodable, Sendable {
    enum Action: String, Codable, Sendable { case offer, inbox, ready, status, release, playing, cancel }
    let action: Action
    var id: String?
    var target: String?
    var track: HandoffTrack?
    var positionMs: Int?
    var ref: String?
    var durationMs: Int?

    enum CodingKeys: String, CodingKey {
        case action, id, target, track, ref
        case durationMs = "duration_ms"
        case positionMs = "position_ms"
    }
}

struct HandoffReply: Decodable, Sendable {
    enum Phase: String, Decodable, Sendable { case none, offered, ready, released, playing, cancelled, expired }
    let phase: Phase
    var id: String?
    var track: HandoffTrack?
    var positionMs: Int?
    var remainingMs: Int?

    enum CodingKeys: String, CodingKey {
        case id, phase, track
        case remainingMs = "remaining_ms"
        case positionMs = "position_ms"
    }
}

@MainActor protocol HandoffPlayer: AnyObject {
    var sameSession: Bool { get }
    var current: Bool { get }
    var offer: (track: HandoffTrack, position: Int)? { get }
    func prepare(_ track: HandoffTrack) async throws -> Int?
    func release() -> Int?
    func start(position: Int, deadline: ContinuousClock.Instant) async -> Bool
    func suspendUnconfirmed()
    func finish(accepted: Bool?)
}

/// Одна попытка принадлежит одной сессии, даже если список устройств уже закрыт.
@MainActor @Observable
final class DeviceHandoff {
    enum Notice: String {
        case waiting = "Ждём подтверждения на другом устройстве"
        case empty = "Нет входящих передач"
        case done = "Передача завершена"
        case cancelled = "Передача отменена"
        case incompatible = "Этот трек сейчас нельзя передать"
        case failed = "Не удалось передать воспроизведение"
    }
    typealias Exchange = @MainActor (HandoffRequest) async throws -> HandoffReply
    typealias Instant = ContinuousClock.Instant

    private(set) var busy = false
    private(set) var generation = 0
    private(set) var incoming: HandoffTrack?
    private(set) var notice: Notice?
    private(set) var cancelling = false
    @ObservationIgnored private var confirmed = false
    @ObservationIgnored private let exchange: Exchange
    @ObservationIgnored private let makePlayer: @MainActor () -> any HandoffPlayer
    @ObservationIgnored private let poll: Duration

    init(poll: Duration = .milliseconds(800), makePlayer: @escaping @MainActor () -> any HandoffPlayer,
         exchange: @escaping Exchange) {
        self.exchange = exchange
        self.makePlayer = makePlayer
        self.poll = poll
    }

    func begin(target: String? = nil) {
        guard !busy else { return }
        let player = makePlayer()
        guard player.current else { notice = .incompatible; return }
        var request = HandoffRequest(action: .inbox)
        if let target {
            guard let offer = player.offer, offer.track.valid, (0..<offer.track.durationMs).contains(offer.position) else {
                notice = .incompatible
                return
            }
            request = HandoffRequest(action: .offer, target: target, track: offer.track, positionMs: offer.position)
        }
        generation &+= 1
        busy = true
        confirmed = false
        cancelling = false
        notice = target == nil ? nil : .waiting
        Task {
            let result = await run(request, player: player)
            player.finish(accepted: result == .failed ? nil : result == .done)
            incoming = nil
            notice = result
            busy = false
            cancelling = false
        }
    }

    func accept() {
        guard incoming != nil, !cancelling else { return }
        confirmed = true
        incoming = nil
        notice = .waiting
    }

    func cancel() {
        guard busy else { return }
        cancelling = true
        incoming = nil
    }

    private func run(_ request: HandoffRequest, player: any HandoffPlayer) async -> Notice {
        guard player.sameSession else { return .cancelled }
        let receiver = request.action == .inbox
        let sent = Instant.now
        guard let initial = try? await exchange(request) else { return .failed }
        if receiver && initial.phase == .none { return .empty }
        guard initial.phase == .offered, let id = initial.id, !id.isEmpty,
              let track = initial.track, receiver || track == request.track,
              let remaining = initial.remainingMs, (1...60_000).contains(remaining) else { return .failed }
        var deadline = sent.advanced(by: .milliseconds(remaining))
        var action = HandoffRequest(action: .status, id: id)
        var cancelReason: Notice?
        if !track.valid { cancelReason = .incompatible }
        if receiver && cancelReason == nil {
            if !cancelling && player.current { incoming = track }
            while !confirmed, !cancelling, player.current, Instant.now < deadline {
                try? await Task.sleep(for: .milliseconds(80))
            }
            incoming = nil
            if confirmed, !cancelling, player.current, Instant.now < deadline {
                if let duration = try? await player.prepare(track), (1...86_400_000).contains(duration),
                   abs(duration - track.durationMs) <= 1000 {
                    action = HandoffRequest(action: .ready, id: id, ref: track.ref, durationMs: duration)
                } else {
                    cancelReason = .incompatible
                }
            } else { cancelReason = .cancelled }
        }
        var releasedAt: Int?
        var started = false
        var watchdog: Task<Void, Never>?
        defer { watchdog?.cancel() }
        // Если теряется ответ release или playing, запрашиваем итог у сервера.
        // Сам факт истечения местного таймера не даёт права запустить второй плеер.
        while true {
            guard player.sameSession else { return .cancelled }
            if cancelling || !player.current || Instant.now >= deadline { cancelReason = cancelReason ?? .cancelled }
            if let cancelReason {
                if started { player.suspendUnconfirmed() }
                action = HandoffRequest(action: .cancel, id: id)
                if !started, releasedAt == nil {
                    _ = try? await exchange(action)
                    return cancelReason
                }
            }
            let before = Instant.now
            guard let reply = try? await exchange(action), reply.id == id, reply.track == track else {
                if releasedAt == nil && !started && before >= deadline { return cancelReason ?? .failed }
                if before >= deadline.advanced(by: .seconds(50)) { return .failed }
                try? await Task.sleep(for: poll)
                action = HandoffRequest(action: .status, id: id)
                continue
            }
            switch reply.phase {
            case .none: return .failed
            case .cancelled, .expired: return cancelReason ?? .cancelled
            case .playing: return started || releasedAt != nil ? .done : .failed
            case .offered, .ready, .released: break
            }
            guard let ms = reply.remainingMs, (1...60_000).contains(ms) else { return .failed }
            deadline = before.advanced(by: .milliseconds(ms))
            if cancelReason != nil {
                // После release отказ отправителя не отбирает разрешение
                // у приёмника. Ждём его ответа или истечения срока.
                try? await Task.sleep(for: poll)
                continue
            }
            guard !cancelling, player.current, Instant.now < deadline else {
                cancelReason = .cancelled
                continue
            }
            action = HandoffRequest(action: .status, id: id)
            if !receiver && reply.phase == .ready {
                guard releasedAt != nil || player.offer?.track == track,
                      let at = releasedAt ?? player.release(), (0..<track.durationMs).contains(at) else {
                    cancelReason = .incompatible
                    continue
                }
                releasedAt = at
                action = HandoffRequest(action: .release, id: id, positionMs: at, ref: track.ref)
            } else if receiver && reply.phase == .released {
                if !started {
                    let stop = deadline.advanced(by: .milliseconds(-800))
                    guard let at = reply.positionMs, (0..<track.durationMs).contains(at),
                          stop > Instant.now, await player.start(position: at, deadline: stop) else {
                        cancelReason = .incompatible
                        continue
                    }
                    started = true
                    watchdog = Task {
                        do { try await Task.sleep(until: stop, clock: .continuous) } catch { return }
                        if !Task.isCancelled { player.suspendUnconfirmed() }
                    }
                }
                action = HandoffRequest(action: .playing, id: id)
            } else {
                try? await Task.sleep(for: poll)
            }
        }
    }
}
