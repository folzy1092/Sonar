import Foundation

// Комната совместного прослушивания (docs/ROOMS.md) — порт ПК `windows/src/lib/rooms/room-core.ts`: состояние,
// роли и права, операции с `rev`. Без сети: пока им живёт демо-экран, сервер комнат будет следовать тем же правилам.
// Правила менять во всех четырёх местах (ПК, iPhone, Android `core/rooms/RoomCore.kt`, сервер `rooms.py`), в docs/ROOMS.md
// и в тестах (`RoomCoreTests`).

struct RoomMember: Codable, Hashable, Sendable {
    var username: String
    var displayName: String?
    var avatarURL: String?
    /// Отсутствует на прежних серверах. Только явный true даёт право.
    var queueEditor: Bool?
    var voteEntry: String?
    var nextReady: Bool?

    enum CodingKeys: String, CodingKey {
        case username
        case displayName = "display_name"
        case avatarURL = "avatar_url"
        case queueEditor = "queue_editor"
        case voteEntry = "vote_entry"
        case nextReady = "next_ready"
    }
}

struct RoomItem: Codable, Hashable, Sendable {
    var ref: String
    var addedBy: String
    var entryID: String?

    enum CodingKeys: String, CodingKey {
        case ref
        case addedBy = "added_by"
        case entryID = "entry_id"
    }
}

/// Якорь времени: в момент `serverTs` (часы сервера, мс) лидер был на `position` (мс).
struct RoomAnchor: Codable, Hashable, Sendable {
    var serverTs: Int
    var position: Int

    enum CodingKeys: String, CodingKey {
        case serverTs = "server_ts_ms"
        case position = "position_ms"
    }
}

struct Room: Codable, Hashable, Sendable {
    var id: String
    /// Создал комнату, единственный может её закрыть.
    var host: String
    /// Ведущий переключает треки и отвечает за автопереход.
    var leader: String
    /// Могут менять очередь (хост и лидер — всегда, без записи здесь).
    var djs: [String]
    var members: [RoomMember]
    var queue: [RoomItem]
    /// Индекс играющего трека в `queue`.
    var pos: Int
    var playing: Bool
    var anchor: RoomAnchor
    var rev: Int
    var closed: Bool
    var speed: Double?
    var blend: RoomBlend?

    /// На старом сервере играем на 1× без возможности менять общий темп.
    var sharedSpeed: Double { speed.flatMap { RoomCore.validSpeed($0) ? $0 : nil } ?? 1 }

    var hasChoices: Bool { !members.isEmpty && members.allSatisfy { $0.queueEditor != nil } }
    var nextEntry: RoomItem? {
        guard queue.indices.contains(pos), queue.indices.contains(pos + 1) else { return nil }
        return queue[pos + 1]
    }

    func isMember(_ username: String) -> Bool { members.contains { $0.username == username } }
}

/// R6. Полученный от сервера план относится к двум вхождениям одной комнаты.
/// Время и коэффициенты задаёт общий снимок. Личные настройки скорости на него не влияют.
struct RoomBlend: Codable, Hashable, Sendable {
    let id, stage, a, b: String
    let version, aEnd, aOut, bIn, bEnd, duration: Int
    var start: Int?
    let gains: [[Double]]
    let rates: [Double]
    let ready: [String]

    enum CodingKeys: String, CodingKey {
        case id, stage, version, a, b, gains, rates, ready
        case aEnd = "a_end_ms", aOut = "a_out_ms", bIn = "b_in_ms", bEnd = "b_end_ms"
        case start = "start_ms", duration = "duration_ms"
    }

    struct Frame: Equatable {
        let aMs, bMs: Int
        let aGain, bGain: Double
        let runB: Bool
        let finished: Bool
    }

    func matches(_ room: Room, lengths: (Int, Int)) -> Bool {
        let ms = 0...86_400_000
        guard version == 1, rates == [1, 1], !room.closed, room.speed == 1,
              room.queue.indices.contains(room.pos), room.nextEntry?.entryID == b,
              a != b, room.queue[room.pos].entryID == a, (500...30000).contains(duration),
              [aEnd, aOut, bEnd, bIn, lengths.0, lengths.1].allSatisfy(ms.contains),
              aOut + duration == aEnd, bIn + duration < bEnd,
              abs(lengths.0 - aEnd) <= 100, abs(lengths.1 - bEnd) <= 100,
              gains.count == 33, gains.first == [1, 0], gains.last == [0, 1] else { return false }
        return gains.enumerated().allSatisfy { i, row in
            let angle = Double(i) * Double.pi / 64
            return row.count == 2 && abs(row[0] - cos(angle)) < 0.000001 && abs(row[1] - sin(angle)) < 0.000001
        }
    }

    func frame(_ room: Room, now: Int, lengths: (Int, Int), held: Bool) -> Frame? {
        guard stage == "armed", room.blend == self, matches(room, lengths: lengths),
              (0...86_400_000).contains(room.anchor.position),
              (0...9_007_199_254_740_991).contains(room.anchor.serverTs),
              (0...9_007_199_254_740_991).contains(now),
              start == (room.playing ? room.anchor.serverTs + aOut - room.anchor.position : nil) else { return nil }
        let elapsed = RoomCore.anchorPosition(room, serverNow: now) - aOut
        let fraction = Double(min(duration, max(0, elapsed))) * 32 / Double(duration)
        let index = min(31, Int(fraction))
        func gain(_ side: Int) -> Double {
            let x = gains[index][side]
            return x + (gains[index + 1][side] - x) * (fraction - Double(index))
        }
        return Frame(aMs: min(aEnd, aOut + elapsed), bMs: min(bEnd, bIn + max(0, elapsed)),
                     aGain: gain(0), bGain: gain(1),
                     runB: !held && room.playing && elapsed >= 0 && bIn + elapsed < bEnd,
                     finished: elapsed >= duration)
    }
}

enum RoomRole: String, Sendable {
    case host, leader, dj, listener

    /// Ключ перевода.
    var title: String {
        switch self {
        case .host: "Хост"
        case .leader: "Лидер"
        case .dj: "Диджей"
        case .listener: "Слушатель"
        }
    }
}

enum RoomOp: Equatable, Sendable {
    case join(RoomMember)
    case leave
    case play(position: Int?)
    case pause(position: Int)
    case speedSet(Double)
    case seek(position: Int)
    case next
    case prev
    case jump(index: Int)
    case queueAdd(ref: String)
    case queueClear
    case queueRemove(index: Int)
    case queueMove(from: Int, to: Int)
    case queueVote(entryID: String, on: Bool)
    case queueReady(entryID: String, ready: Bool?)
    case queueEditorSet(username: String, on: Bool)
    case leaderSet(username: String)
    case djSet(username: String, on: Bool)
    case suggest(ref: String)
    case close

    /// Имя операции в протоколе (docs/API.md «Комнаты»).
    var name: String {
        switch self {
        case .join: "join"
        case .leave: "leave"
        case .play: "play"
        case .pause: "pause"
        case .speedSet: "speed.set"
        case .seek: "seek"
        case .next: "next"
        case .prev: "prev"
        case .jump: "jump"
        case .queueAdd: "queue.add"
        case .queueClear: "queue.clear"
        case .queueRemove: "queue.remove"
        case .queueMove: "queue.move"
        case .queueVote: "queue.vote"
        case .queueReady: "queue.ready"
        case .queueEditorSet: "queue.editor.set"
        case .leaderSet: "leader.set"
        case .djSet: "dj.set"
        case .suggest: "suggest"
        case .close: "close"
        }
    }
}

enum RoomError: String, Error, Sendable {
    case closed, forbidden, full, notMember = "not_member", badIndex = "bad_index", noUser = "no_user", noop
    case badSpeed = "bad_speed", incompatible

    /// Ключ перевода для всплывашки; `noop` молчит.
    var message: String? {
        switch self {
        case .closed: "Комната закрыта"
        case .forbidden: "У этой роли нет на это прав"
        case .full: "В комнате нет мест"
        case .notMember: "Ты не в комнате"
        case .badIndex: "Так нельзя: этот трек играет или очередь кончилась"
        case .noUser: "Этого участника уже нет в комнате"
        case .badSpeed: "Выбери скорость от 0,5× до 2× с шагом 0,01."
        case .incompatible: "Для общей скорости нужна новая версия Sonar у всех участников."
        case .noop: nil
        }
    }
}

enum RoomCore {
    /// Участников бесплатно и с Sonar Deep у хоста (решение владельца 2026-11-25; потом — `GET /config`).
    static let maxMembers = 4
    static let maxMembersDeep = 8
    static let maxQueue = 1000

    /// Предел комнаты решает подписка хоста.
    static func limit(hostHasDeep: Bool) -> Int { hostHasDeep ? maxMembersDeep : maxMembers }
    /// Через сколько после команды стартует новый трек: у каждого успевает прогреться поток.
    static let startDelayMs = 1500

    /// Роли участника, сильнейшая первой; не участник — пусто.
    static func roles(_ room: Room, _ username: String) -> [RoomRole] {
        guard room.isMember(username) else { return [] }
        var out: [RoomRole] = []
        if room.host == username { out.append(.host) }
        if room.leader == username { out.append(.leader) }
        if room.djs.contains(username) { out.append(.dj) }
        return out.isEmpty ? [.listener] : out
    }

    static func mainRole(_ room: Room, _ username: String) -> RoomRole? { roles(room, username).first }

    static func canControl(_ room: Room, _ username: String) -> Bool {
        room.isMember(username) && (room.host == username || room.leader == username)
    }

    static func canEditQueue(_ room: Room, _ username: String) -> Bool {
        guard let member = room.members.first(where: { $0.username == username }) else { return false }
        return room.host == username || room.leader == username || room.djs.contains(username)
            || (member.queueEditor == true && room.hasChoices)
    }

    static func canManageRoles(_ room: Room, _ username: String) -> Bool {
        room.isMember(username) && room.host == username
    }

    static func can(_ room: Room, _ username: String, _ op: RoomOp) -> Bool {
        if case .join = op { return !room.closed }
        guard room.isMember(username) else { return false }
        switch op {
        case .join: return !room.closed
        case .leave, .suggest: return true
        case .play, .pause: return room.host == username
        case .speedSet: return room.host == username || room.djs.contains(username)
        case .seek, .next, .prev, .jump: return canControl(room, username)
        case .queueAdd, .queueRemove, .queueMove: return canEditQueue(room, username)
        case .queueVote, .queueReady: return room.hasChoices
        case .queueEditorSet: return room.hasChoices && canManageRoles(room, username)
        case .leaderSet, .djSet: return canManageRoles(room, username)
        case .close, .queueClear: return room.host == username
        }
    }

    static func validSpeed(_ speed: Double) -> Bool {
        speed.isFinite && (0.5 ... 2).contains(speed) && (speed * 100).rounded() / 100 == speed
    }

    /// Сервер считает в целых сотых и округляет половину миллисекунды вверх.
    static func anchorPosition(playing: Bool, anchor: RoomAnchor, serverNow: Int, speed: Double = 1) -> Int {
        guard playing, serverNow > anchor.serverTs else { return anchor.position }
        let hundredths = validSpeed(speed) ? Int((speed * 100).rounded()) : 100
        let elapsed = serverNow - anchor.serverTs
        return anchor.position + (elapsed * hundredths + 50) / 100
    }

    static func anchorPosition(_ room: Room, serverNow: Int) -> Int {
        anchorPosition(playing: room.playing, anchor: room.anchor, serverNow: serverNow, speed: room.sharedSpeed)
    }

    /// Смена темпа или лидера не должна ускорять запланированный старт следующего трека.
    private static func reanchored(_ room: Room, serverNow: Int) -> RoomAnchor {
        RoomAnchor(serverTs: room.playing ? max(serverNow, room.anchor.serverTs) : serverNow,
                   position: anchorPosition(room, serverNow: serverNow))
    }

    static func advanceDelay(_ room: Room, durationMs: Int, serverNow: Int) -> Int {
        let remaining = max(0, durationMs - anchorPosition(room, serverNow: serverNow))
        let hundredths = Int((room.sharedSpeed * 100).rounded())
        return max(0, room.anchor.serverTs - serverNow) + (remaining * 100 + hundredths - 1) / hundredths
    }

    /// Применить операцию участника `by` в момент `serverNow`. Принятая — `rev + 1`, отказ — ошибка.
    static func apply(_ room: Room, by: String, _ op: RoomOp, serverNow: Int, maxMembers: Int = maxMembers) -> Result<Room, RoomError> {
        if room.closed { return .failure(.closed) }
        if case let .join(member) = op {
            if member.username != by { return .failure(.forbidden) }
            if room.isMember(by) { return .failure(.noop) }
            if room.members.count >= maxMembers { return .failure(.full) }
            let newcomer = RoomMember(username: member.username, displayName: member.displayName,
                                      avatarURL: member.avatarURL, queueEditor: room.hasChoices ? false : nil)
            return done(room) { $0.members.append(newcomer) }
        }
        guard room.isMember(by) else { return .failure(.notMember) }
        guard can(room, by, op) else { return .failure(.forbidden) }

        func at(_ position: Int, playing: Bool? = nil) -> (inout Room) -> Void {
            { r in
                r.anchor = RoomAnchor(serverTs: serverNow, position: max(0, position))
                if playing == nil || (playing == true && position != room.anchor.position) { r.blend = nil }
                if let playing { r.playing = playing }
            }
        }
        func startTrack(_ pos: Int) -> (inout Room) -> Void {
            { r in
                r.blend = nil
                r.pos = pos
                r.anchor = RoomAnchor(serverTs: serverNow + startDelayMs, position: 0)
            }
        }
        let now = anchorPosition(room, serverNow: serverNow)

        switch op {
        case .join:
            return .failure(.noop)
        case .leave:
            return leave(room, by: by, serverNow: serverNow)
        case let .play(position):
            if room.playing { return .failure(.noop) }
            return done(room, at(position ?? now, playing: true))
        case .pause:
            if !room.playing { return .failure(.noop) }
            return done(room, at(now, playing: false))
        case let .speedSet(value):
            guard let speed = room.speed, validSpeed(speed) else { return .failure(.incompatible) }
            guard validSpeed(value) else { return .failure(.badSpeed) }
            guard speed != value else { return .failure(.noop) }
            return done(room) { r in
                r.speed = value
                r.anchor = reanchored(room, serverNow: serverNow)
            }
        case let .seek(position):
            return done(room, at(position))
        case .next:
            if room.pos + 1 >= room.queue.count { return .failure(.badIndex) }
            return done(room, startTrack(room.pos + 1))
        case .prev:
            // как у плеера: дальше 3 с — в начало трека, иначе — предыдущий
            if now > 3000 || room.pos == 0 { return done(room, at(0)) }
            return done(room, startTrack(room.pos - 1))
        case let .jump(index):
            guard room.queue.indices.contains(index) else { return .failure(.badIndex) }
            return done(room, startTrack(index))
        case let .queueAdd(ref):
            guard room.queue.count < maxQueue else { return .failure(.full) }
            return done(room) { $0.queue.append(RoomItem(ref: ref, addedBy: by, entryID: "r\(room.rev + 1)")) }
        case .queueClear:
            guard !room.queue.isEmpty || room.playing else { return .failure(.noop) }
            return done(room) { r in
                r.queue.removeAll()
                r.pos = 0
                at(0, playing: false)(&r)
            }
        case let .queueRemove(index):
            guard room.queue.indices.contains(index), index != room.pos else { return .failure(.badIndex) }
            return done(room) { r in
                r.queue.remove(at: index)
                if index < r.pos { r.pos -= 1 }
            }
        case let .queueMove(from, to):
            guard room.queue.indices.contains(from), room.queue.indices.contains(to) else { return .failure(.badIndex) }
            if from == to { return .failure(.noop) }
            return done(room) { r in
                let item = r.queue.remove(at: from)
                r.queue.insert(item, at: to)
                r.pos = movedPos(r.pos, from: from, to: to)
            }
        case let .queueEditorSet(username, on):
            guard username != room.host else { return .failure(.forbidden) }
            guard let index = room.members.firstIndex(where: { $0.username == username }) else { return .failure(.noUser) }
            guard room.members[index].queueEditor != on else { return .failure(.noop) }
            return done(room) { $0.members[index].queueEditor = on }
        case let .queueVote(entryID, on):
            guard !entryID.isEmpty, room.queue.indices.contains(room.pos),
                  room.queue.dropFirst(room.pos + 1).contains(where: { $0.entryID == entryID }) else { return .failure(.badIndex) }
            guard let index = room.members.firstIndex(where: { $0.username == by }) else { return .failure(.notMember) }
            guard (room.members[index].voteEntry == entryID) != on else { return .failure(.noop) }
            return done(room) { $0.members[index].voteEntry = on ? entryID : nil }
        case let .queueReady(entryID, ready):
            guard !entryID.isEmpty, room.nextEntry?.entryID == entryID else { return .failure(.badIndex) }
            guard let index = room.members.firstIndex(where: { $0.username == by }) else { return .failure(.notMember) }
            guard room.members[index].nextReady != ready else { return .failure(.noop) }
            return done(room) { $0.members[index].nextReady = ready }
        case let .leaderSet(username):
            guard room.isMember(username) else { return .failure(.noUser) }
            if room.leader == username { return .failure(.noop) }
            // новый лидер подхватывает с той же точки — у слушателей ничего не дёргается
            return done(room) { r in
                r.leader = username
                r.anchor = reanchored(room, serverNow: serverNow)
            }
        case let .djSet(username, on):
            guard room.isMember(username) else { return .failure(.noUser) }
            if room.djs.contains(username) == on { return .failure(.noop) }
            return done(room) { r in
                if on { r.djs.append(username) } else { r.djs.removeAll { $0 == username } }
            }
        case .suggest:
            return .failure(.noop)
        case .close:
            return done(room) { r in
                r.closed = true
                r.playing = false
            }
        }
    }

    private static func leave(_ room: Room, by: String, serverNow: Int) -> Result<Room, RoomError> {
        return done(room) { r in
            r.members.removeAll { $0.username == by }
            // ушёл хост — комната закрывается: чужую комнату без хозяина никто не закроет
            if room.host == by {
                r.closed = true
                r.playing = false
                return
            }
            r.djs.removeAll { $0 == by }
            // ушёл лидер — пульт возвращается хосту с той же точки
            if room.leader == by {
                r.leader = room.host
                r.anchor = reanchored(room, serverNow: serverNow)
            }
        }
    }

    /// Куда уезжает играющий трек после перестановки `from → to`.
    static func movedPos(_ pos: Int, from: Int, to: Int) -> Int {
        if from == pos { return to }
        if from < pos && to >= pos { return pos - 1 }
        if from > pos && to <= pos { return pos + 1 }
        return pos
    }

    private static func done(_ room: Room, _ patch: (inout Room) -> Void) -> Result<Room, RoomError> {
        var next = room
        patch(&next)
        if room.hasChoices {
            if next.closed {
                for i in next.members.indices {
                    next.members[i].queueEditor = false
                    next.members[i].voteEntry = nil
                    next.members[i].nextReady = nil
                }
            } else if next.pos != room.pos || next.queue != room.queue {
                let future = Set(next.queue.dropFirst(next.pos + 1).compactMap(\.entryID))
                let changed = room.nextEntry?.entryID != next.nextEntry?.entryID
                for i in next.members.indices {
                    if let vote = next.members[i].voteEntry, !future.contains(vote) { next.members[i].voteEntry = nil }
                    if changed { next.members[i].nextReady = nil }
                }
            }
        }
        if var plan = next.blend {
            if plan.matches(next, lengths: (plan.aEnd, plan.bEnd)) {
                if plan.stage == "armed" {
                    plan.start = next.playing ? next.anchor.serverTs + plan.aOut - next.anchor.position : nil
                }
                next.blend = plan
            } else { next.blend = nil }
        }
        next.rev = room.rev + 1
        return .success(next)
    }

    /// Принять снимок с сервера: только новее нашего.
    static func accept(local: Room?, incoming: Room) -> Room {
        guard let local, local.id == incoming.id, incoming.rev <= local.rev else { return incoming }
        return local
    }

    /// Новая комната хоста: он же лидер; открывается на паузе.
    static func newRoom(id: String, host: RoomMember, queue: [String], serverNow: Int) -> Room {
        Room(id: id, host: host.username, leader: host.username, djs: [], members: [host],
             queue: queue.enumerated().map { RoomItem(ref: $1, addedBy: host.username, entryID: "q\($0)") },
             pos: 0, playing: false,
             anchor: RoomAnchor(serverTs: serverNow, position: 0), rev: 1, closed: false, speed: 1)
    }
}
