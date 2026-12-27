import Foundation
import Observation

// Живая комната совместного прослушивания (docs/ROOMS.md, API.md «Комнаты») — порт ПК
// `windows/src/lib/rooms/room-live.svelte.ts`; менять в обоих местах. REST (`APIClient`) — создать, позвать, найти мою
// открытую комнату; игра — тот же сокет `WS /api/live`, что у личных сообщений (`DMStore`): `room.*` приходят в
// `receive`, отправка — `DMStore.sendRaw`. Сервер — источник истины. Своё действие показываем сразу как предсказание
// (`RoomCore.apply`) и держим в очереди неподтверждённых (`pending`); настоящее состояние принимаем только по
// `room.state` с бо́льшим `rev`. Чужая ревизия не подтверждает паузу. После отказа или прямой сверки паузы
// с совпадающим `pause_check` принимаем и равную ревизию. По таймауту паузы запрашиваем свежий снимок,
// другие предсказания откатываем. Оборвалась
// связь — при каждом открытии сокета шлём `room.join` заново (участник из комнаты не выходил, сервер отдаёт свежий
// снимок) и `room.leave`, если выход ещё не подтверждён. Часы сервера — по `pong` на пинги (`RoomSync`).
//
// Правила порта: выход не теряем (`leaving`, повтор после переподключения, пока сервер не пришлёт снимок без меня /
// `closed` / `not_member`); `not_member` у принятой комнаты — комнату забываем; вход по приглашению ждёт ответа
// `joinTTLMs`; пропал вход или включён офлайн — комнату забываем, плеер отпускаем; автопереход делает только лидер
// (один раз на `rev` и трек); трек доиграл, а следующего нет — плеер стоит на конце; повтор в комнате не работает.
//
// Изоляция: состояние — `@MainActor`; снимок и операции — `Sendable` значения; разбор и сборка JSON — чистые функции
// `RoomWire` без состояния. Сокет живёт, пока открыт экран «Комнаты» или есть комната (`keepSocket`).

struct RoomInvite: Codable, Equatable, Sendable {
    var roomId: String
    var from: String

    enum CodingKeys: String, CodingKey {
        case roomId = "room_id"
        case from
    }
}

struct RoomSuggestion: Equatable, Hashable, Sendable {
    var by: String
    var ref: String
}

struct RoomLimit: Equatable, Sendable {
    var free: Int
    var deep: Int
    var blend = false

    static let standard = RoomLimit(free: 4, deep: 8)
}

struct RoomList: Sendable {
    var rooms: [Room]
    var invites: [RoomInvite]
}

/// Кнопка тоста («Войти»).
struct RoomToastAction: Sendable {
    var label: String
    var run: @MainActor @Sendable () -> Void
}

/// То, что приходит по сокету.
enum RoomEvent: Equatable, Sendable {
    case pong(t0: Int, serverTs: Int)
    case state(Room, pauseCheck: String? = nil)
    case error(room: String, code: String)
    case suggested(room: String, by: String, ref: String)
    case invite(roomId: String, from: String)
}

/// Сообщения сокета комнат: сборка и разбор без состояния (тесты — `RoomLiveTests`).
enum RoomWire {
    static func json(_ object: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    static func op(_ op: RoomOp) -> [String: Any] {
        var out: [String: Any] = ["type": op.name]
        switch op {
        case let .play(position): if let position { out["position_ms"] = position }
        case let .speedSet(value): out["speed"] = value
        case let .pause(position), let .seek(position): out["position_ms"] = position
        case let .jump(index), let .queueRemove(index): out["index"] = index
        case let .queueAdd(ref), let .suggest(ref): out["ref"] = ref
        case let .queueMove(from, to):
            out["from"] = from
            out["to"] = to
        case let .leaderSet(username): out["username"] = username
        case let .queueVote(entryID, on):
            out["entry_id"] = entryID
            out["on"] = on
        case let .queueReady(entryID, ready):
            out["entry_id"] = entryID
            if let ready { out["ready"] = ready } else { out["ready"] = NSNull() }
        case let .djSet(username, on), let .queueEditorSet(username, on):
            out["username"] = username
            out["on"] = on
        case .join, .leave, .next, .prev, .queueClear, .close: break
        }
        return out
    }

    static func opMessage(room: String, op operation: RoomOp, clientRev: Int) -> String {
        json(["type": "room.op", "room": room, "op": op(operation), "client_rev": clientRev])
    }

    static func join(_ room: String, blend: Bool = false, pauseCheck: String? = nil) -> String {
        var body: [String: Any] = ["type": "room.join", "room": room, "transport_version": blend ? 3 : 2]
        if let pauseCheck { body["pause_check"] = pauseCheck }
        return json(body)
    }
    static func leave(_ room: String) -> String { json(["type": "room.leave", "room": room]) }
    static func suggest(_ room: String, ref: String) -> String { json(["type": "room.suggest", "room": room, "ref": ref]) }
    static func ping(_ t0: Int) -> String { json(["type": "ping", "t0": t0]) }

    private struct Head: Decodable { var type: String }
    private struct StateBody: Decodable {
        let room: Room
        let pauseCheck: String?
        enum CodingKeys: String, CodingKey {
            case room
            case pauseCheck = "pause_check"
        }
    }
    private struct ErrorBody: Decodable { var room: String; var code: String }
    private struct SuggestedBody: Decodable { var room: String; var by: String; var ref: String }
    private struct InviteBody: Decodable {
        var roomId: String
        var from: String
        enum CodingKeys: String, CodingKey {
            case roomId = "room_id"
            case from
        }
    }
    private struct PongBody: Decodable {
        var t0: Double
        var serverTs: Double
        enum CodingKeys: String, CodingKey {
            case t0
            case serverTs = "server_ts"
        }
    }

    /// Событие комнат; чужое, битое или неполное — nil.
    static func parse(_ data: Data) -> RoomEvent? {
        let decoder = JSONDecoder()
        guard let head = try? decoder.decode(Head.self, from: data) else { return nil }
        switch head.type {
        case "pong":
            guard let b = try? decoder.decode(PongBody.self, from: data), b.t0.isFinite, b.serverTs.isFinite,
                  let t0 = Int(exactly: b.t0.rounded()), let serverTs = Int(exactly: b.serverTs.rounded()) else { return nil }
            return .pong(t0: t0, serverTs: serverTs)
        case "room.state":
            return (try? decoder.decode(StateBody.self, from: data)).map { .state($0.room, pauseCheck: $0.pauseCheck) }
        case "room.error":
            return (try? decoder.decode(ErrorBody.self, from: data)).map { .error(room: $0.room, code: $0.code) }
        case "room.suggested":
            return (try? decoder.decode(SuggestedBody.self, from: data)).map { .suggested(room: $0.room, by: $0.by, ref: $0.ref) }
        case "room.invite":
            return (try? decoder.decode(InviteBody.self, from: data)).map { .invite(roomId: $0.roomId, from: $0.from) }
        default:
            return nil
        }
    }
}

/// Отмена таймера.
typealias RoomCancel = @MainActor () -> Void

/// Всё, что `RoomLive` берёт снаружи: аккаунт, сеть, часы и таймеры. Тесты подставляют своё.
struct RoomLiveDeps {
    var me: @MainActor () -> String
    var selection: @MainActor () -> Int
    var usable: @MainActor () -> Bool
    /// Наши часы, мс.
    var localNow: @MainActor () -> Int
    /// Текст в сокет; нет соединения — ошибка (`no_live`).
    var send: @MainActor (String) async throws -> Void
    var list: @MainActor () async throws -> RoomList
    var limits: @MainActor () async throws -> RoomLimit?
    var postPart: @MainActor (RoomSeed.Part) async throws -> RoomSeed.Ack
    var create: @MainActor (RoomSeed.Manifest) async throws -> Room
    /// (комната, ник) → позвали (`true`) или он уже в комнате.
    var invite: @MainActor (String, String) async throws -> Bool
    var enter: @MainActor (String, String, Bool) async throws -> Room
    var access: @MainActor (String, RoomAccess.Change?) async throws -> RoomAccess
    var remove: @MainActor (String, String, Int) async throws -> Room
    var after: @MainActor (Int, @escaping @MainActor () -> Void) -> RoomCancel
    var pause: @MainActor (Int) async -> Void
    /// Карточки по ref (кэш, потом сервис); нет карточки — нет ключа.
    var fetchTracks: @MainActor ([String]) async -> [String: Track]
    var selectionAccess: @MainActor () -> RoomSelection.Access?
    var selectionCards: @MainActor ([String: Track]) -> [String: Track]
    /// Нужен ли сокет (экран открыт или есть комната) — включает и выключает его.
    var keepSocket: @MainActor (Bool) -> Void
    /// Сокет сейчас открыт: тогда запасной опрос REST не нужен (как ПК `live_connected`).
    var connected: @MainActor () -> Bool
    var say: @MainActor (String, [RoomToastAction]) -> Void
    var session: @MainActor () -> Int = { 0 }
    var blendAccess: @MainActor () -> (enabled: Bool, deep: Bool) = { (false, false) }
}

@MainActor
protocol RoomFollower: AnyObject {
    func follow(_ room: Room)
    func stop()
    func pauseLocally()
    /// «Синхронизировать»: встать на якорь комнаты сейчас.
    func resyncNow()
}

extension RoomPlayback: RoomFollower {}

enum RoomIntent {
    case play, pause, toggle, next, previous, seek(Int), speed(Double)
}

@MainActor
@Observable
final class RoomLive {
    /// Предсказание держится не дольше: сервер молчит (`noop` без ответа) — возвращаем снимок сервера.
    static let predictTTLMs = 3000
    /// Запасной опрос REST, пока экран открыт.
    static let pollMs = 15_000
    /// Вошли по приглашению, а сервер молчит (`room.state` / `room.error` нет) — не ждём вечно.
    static let joinTTLMs = 8000
    static let toastMs = 8000
    private static let pingGapMs = 250
    private static let suggestionsMax = 20
    private static let fillChunk = 20

    /// Что показываем: снимок сервера или наше предсказание поверх него.
    private(set) var room: Room?
    struct Removal: Equatable {
        let roomID, host, username: String
        let epoch, rev: Int
    }
    private(set) var canRemoveMembers = false
    private(set) var removing: Removal?
    @ObservationIgnored private var accessRequest = 0
    struct Entry: Equatable {
        let id = UUID()
        let invite: RoomInvite
        var needsPassword: Bool
        var message: String?
        var submitting = false
    }
    private(set) var entry: Entry?
    private(set) var joining: RoomInvite?
    private(set) var invites: [RoomInvite] = []
    private var verifyMembership: String?
    private var checkInvitations = false
    private(set) var suggestions: [RoomSuggestion] = []
    private(set) var limit = RoomLimit.standard
    /// Карточки треков очереди (ref → трек), дозаполняются по мере прихода состояния.
    private(set) var tracks: [String: Track] = [:]
    private var selection = RoomSelection()
    private var selectionAccess: RoomSelection.Access? {
        guard usable, me == owner, let access = deps.selectionAccess(), access.username == me else { return nil }
        return access
    }

    var roomSongs: RoomSelection.Preview? { selection.shown(selectionAccess) }

    func dismissSongs(_ id: UUID) {
        guard roomSongs?.id == id else { return }
        selection = .init()
        tracks = [:]
    }

    private func finishSelection(_ snapshot: Room, requested: Bool) {
        selection.finish(snapshot, requested: requested, cards: deps.selectionCards(tracks), current: selectionAccess)
        let keep = Set(roomSongs?.songs.map(\.ref) ?? [])
        tracks = tracks.filter { keep.contains($0.key) }
    }

    func saveSongs(_ id: UUID, save: ([Track]) -> Bool) {
        guard roomSongs?.id == id else { return }
        let current = selectionAccess
        guard let checked = selection.reviewed(id, cards: deps.selectionCards(tracks), current: current),
              roomSongs?.id == id, save(checked) else { return }
        dismissSongs(id)
    }
    private(set) var listLoad = SocialListLoad()
    var loaded: Bool { listLoad.loaded }
    private(set) var busy = false
    private(set) var localPaused = false
    var effectivePlaying: Bool { room?.playing == true && !localPaused && room?.closed == false }
    var speedRestriction: String? {
        guard let room, let speed = room.speed, RoomCore.validSpeed(speed) else {
            return Self.roomErrorText("incompatible")
        }
        guard RoomCore.can(room, me, .speedSet(1)) else { return t("Общую скорость меняют хост и диджей.") }
        return queueConfirmed ? nil : t("Дождись подтверждения очереди.")
    }
    private(set) var clock: ClockEstimate?

    @ObservationIgnored private let deps: RoomLiveDeps
    @ObservationIgnored var follower: RoomFollower?
    @ObservationIgnored private var roomId: String?
    @ObservationIgnored private var confirmed: Room?
    /// Наши операции, которых сервер ещё не подтвердил (уже показаны поверх `confirmed`).
    private var pending: [RoomOp] = []
    /// Чужое вступление или правка очереди тоже увеличивает ревизию. До подтверждения паузы
    /// возобновить звук может только явная команда, снимок после отказа или ответ на нашу сверку.
    private struct PendingPause {
        let baseRev: Int
        var rejected = false
        var check: String?
    }
    @ObservationIgnored private var pendingPause: PendingPause?
    var queueConfirmed: Bool {
        pending.isEmpty && confirmed != nil && confirmed?.rev == room?.rev
    }
    /// Комната, из которой вышли, но сервер ещё не подтвердил выход: `room.leave` повторяем после переподключения.
    @ObservationIgnored private var leaving: String?
    @ObservationIgnored private var cancelJoin: RoomCancel?
    @ObservationIgnored private var cancelAdvanceTimer: RoomCancel?
    @ObservationIgnored private var cancelRollbackTimer: RoomCancel?
    /// Для какого `комната:rev:трек` автопереход уже отправлен — второй раз на тот же снимок не шлём.
    @ObservationIgnored private var advancedKey = ""
    @ObservationIgnored private var dismissed = Set<String>()
    @ObservationIgnored private var samples: [ClockSample] = []
    @ObservationIgnored private var owner = ""
    @ObservationIgnored private var ownerSession = 0
    private var stillOwner: Bool { owner == me && ownerSession == deps.session() }
    @ObservationIgnored private var roomEpoch = 0
    var previewGeneration: Int { roomEpoch }
    @ObservationIgnored private var outgoingOp: Task<Void, Never>?
    @ObservationIgnored private var advanceGeneration = 0
    @ObservationIgnored private var rollbackGeneration = 0
    @ObservationIgnored private var asking = Set<String>()
    @ObservationIgnored private var limitLoaded = false
    @ObservationIgnored private var screens = 0

    init(deps: RoomLiveDeps, follower: RoomFollower? = nil) {
        self.deps = deps
        self.follower = follower
    }

    static let shared: RoomLive = {
        let live = RoomLive(deps: .live)
        live.follower = RoomPlayback(
            player: PlaybackEngine.shared,
            resolve: { [weak live] ref in await live?.track(ref) },
            serverNow: { [weak live] in live?.now() ?? 0 },
            ready: { [weak live] room, ok in live?.reportBlend(room, ready: ok) })
        return live
    }()

    /// Показ тоста роутера — ставит `SonarApp` при запуске (роутер живёт там, не синглтон), чтобы приглашение
    /// дошло и без открытого экрана комнат.
    static var sayHook: (@MainActor (String, [RoomToastAction]) -> Void)?
    /// Открыть экран комнат (после «Войти» в тосте) — тоже ставит `SonarApp`.
    static var openHook: (@MainActor () -> Void)?

    /// Экран комнат уже на экране.
    var screenIsOpen: Bool { screens > 0 }

    var usable: Bool { deps.usable() }
    var me: String { deps.me() }

    /// Часы сервера сейчас (по лучшему из пингов).
    func now() -> Int { RoomSync.serverTime(localNow: deps.localNow(), clock: clock) }

    static private(set) var toastPeer: String?

    private func say(_ text: String, actions: [RoomToastAction] = [], peer: String? = nil) {
        Self.toastPeer = peer
        defer { Self.toastPeer = nil }
        deps.say(text, actions)
    }

    private func resetIfOtherAccount() {
        guard !stillOwner else { return }
        owner = me
        ownerSession = deps.session()
        clear()
        leaving = nil
        invites = []
        checkInvitations = false
        dismissed = []
        limitLoaded = false
        limit = .standard
        listLoad.reset()
    }

    /// Забыть текущую комнату (вышли, закрыли, сменили аккаунт); плеер останавливаем.
    private func clear(keepingSelection: Bool = false) {
        if !keepingSelection {
            selection = .init()
            tracks = [:]
        }
        asking = []
        removing = nil
        canRemoveMembers = false
        accessRequest &+= 1
        entry = nil
        joining = nil
        roomEpoch &+= 1
        pendingPause = nil
        localPaused = false
        outgoingOp?.cancel()
        outgoingOp = nil
        advancedKey = ""
        blendReport = nil
        cancelBlendRefusal?()
        cancelBlendRefusal = nil
        blendRequest = nil
        busy = false
        roomId = nil
        verifyMembership = nil
        confirmed = nil
        room = nil
        suggestions = []
        pending = []
        cancelRollback()
        cancelJoinTimer()
        cancelAdvance()
        follower?.stop()
        keepSocket()
    }

    private func cancelJoinTimer() {
        cancelJoin?()
        cancelJoin = nil
    }

    private func cancelAdvance() {
        advanceGeneration &+= 1
        cancelAdvanceTimer?()
        cancelAdvanceTimer = nil
    }

    private func cancelRollback() {
        rollbackGeneration &+= 1
        cancelRollbackTimer?()
        cancelRollbackTimer = nil
    }

    /// Сокет нужен, пока открыт экран, есть комната или выход ещё не подтверждён.
    private func keepSocket() {
        deps.keepSocket(usable && (screens > 0 || roomId != nil || room?.closed == false || leaving != nil))
    }

    // MARK: экран и сокет

    /// Экран «Комнаты» открыт: сокет держим, а пока соединения нет — опрашиваем REST (`watch`).
    func screenOpened() {
        screens += 1
        keepSocket()
    }

    func screenClosed() {
        screens = max(0, screens - 1)
        keepSocket()
    }

    /// Пока экран открыт: комнаты и приглашения с сервера сразу и раз в `pollMs` (запасной путь без сокета).
    func watch() async {
        screenOpened()
        defer { screenClosed() }
        await load()
        while !Task.isCancelled {
            await deps.pause(Self.pollMs)
            if Task.isCancelled { return }
            await pollListIfNeeded()
        }
    }

    func pollListIfNeeded() async {
        resetIfOtherAccount()
        if listLoad.needsPoll(connected: deps.connected()) { await load() }
    }

    /// Нет входа в аккаунт или включён офлайн — комнаты у нас нет, плеер отпускаем.
    func syncUsable() {
        resetIfOtherAccount()
        if !usable { clear() }
    }

    /// Сокет открылся (в том числе после обрыва): часы, повторный вход и выход, свежее состояние.
    func onConnected() {
        guard usable else { return }
        resetIfOtherAccount()
        Task { await measureClock() }
        requestJoin()
        Task { await sendLeave() }
        Task { await load() }
    }

    private func measureClock() async {
        for i in 0 ..< RoomSync.clockSamples {
            if i > 0 { await deps.pause(Self.pingGapMs) }
            try? await deps.send(RoomWire.ping(deps.localNow()))
        }
    }

    private func requestJoin() {
        guard let id = roomId else { return }
        let epoch = roomEpoch
        let check = awaitingPause ? UUID().uuidString : nil
        pendingPause?.check = check
        Task {
            guard self.roomEpoch == epoch, self.roomId == id, self.owner == self.me,
                  check == nil || self.pendingPause?.check == check else { return }
            try? await self.deps.send(RoomWire.join(id, blend: self.limit.blend, pauseCheck: check))
        }
    }

    func receive(_ data: Data) {
        guard usable else { return syncUsable() }
        resetIfOtherAccount()
        guard let event = RoomWire.parse(data) else { return }
        switch event {
        case let .pong(t0, serverTs): onPong(sent: t0, server: serverTs)
        case let .state(snapshot, check): onState(snapshot, pauseCheck: check)
        case let .error(room, code): onError(room, code)
        case let .suggested(room, by, ref): onSuggested(room: room, by: by, ref: ref)
        case let .invite(roomId, from): onInvite(roomId: roomId, from: from)
        }
    }

    // MARK: события

    private func onPong(sent: Int, server: Int) {
        samples = Array((samples + [ClockSample(sent: sent, server: server, received: deps.localNow())]).suffix(RoomSync.clockSamples * 2))
        let oldOffset = clock?.offset
        clock = RoomSync.clockOffset(samples)
        if clock?.offset != oldOffset { scheduleAdvance() }
    }

    func onState(_ snapshot: Room, pauseCheck: String? = nil) {
        if let pauseCheck, pauseCheck != pendingPause?.check { return }
        if snapshot.id == leaving { return onLeaveState(snapshot) }
        guard snapshot.id == roomId else { return }
        if joining != nil {
            joining = nil
            invites.removeAll { $0.roomId == snapshot.id }
        }
        cancelJoinTimer()
        let base = confirmed
        // После stale сервер присылает актуальный снимок. Ту же ревизию могли уже видеть
        // до отказа, если вместо нашей паузы приняли чужую операцию.
        let afterRejection = pendingPause.map { $0.rejected && snapshot.rev > $0.baseRev } ?? false
        let checked = pauseCheck != nil || afterRejection
        if let base, snapshot.rev < base.rev || (snapshot.rev == base.rev && !checked) { return }
        // Исключённого гостя нельзя оставлять слушателем до следующего переподключения.
        guard snapshot.isMember(me) else {
            invites.removeAll { $0.roomId == snapshot.id }
            clear()
            return
        }
        if snapshot.closed {
            selection.leaving(base, current: selectionAccess)
            finishSelection(snapshot, requested: false)
        }
        let taken = base.map { max(0, snapshot.rev - $0.rev) } ?? 0
        confirmed = snapshot
        if checked {
            if pauseCheck != nil, !afterRejection, snapshot.playing, !snapshot.closed {
                say(t("Сервер не подтвердил паузу. Комната продолжает играть."))
            }
            pending = []
        } else if awaitingPause, snapshot.playing, !snapshot.closed, let index = pending.lastIndex(where: Self.isPause) {
            // Изменения комнаты показываем, но не передаём плееру даже один тик с playing=true.
            pending = Array(pending[index...])
        } else {
            pending = Array(pending.dropFirst(taken))
        }
        let next = predicted(from: snapshot)
        if next.playing || next.closed || !pending.contains(where: Self.isPause) { pendingPause = nil }
        if pending.isEmpty { cancelRollback() }
        adopt(next)
    }

    /// Снимок сервера с нашими неподтверждёнными операциями поверх; операция, которая больше не проходит, и всё после неё — отброшены.
    private func predicted(from base: Room) -> Room {
        var room = base
        var kept: [RoomOp] = []
        for op in pending {
            guard case let .success(next) = RoomCore.apply(room, by: me, op, serverNow: now(), maxMembers: Int.max) else { break }
            room = next
            kept.append(op)
        }
        pending = kept
        return room
    }

    /// Показать комнату (снимок сервера или предсказание), подтянуть карточки треков, плеер — под комнату.
    private func adopt(_ room: Room) {
        self.room = room
        if room.closed || !RoomCore.canEditQueue(room, me) { suggestions = [] }
        let refs = room.queue.map(\.ref)
        if !room.closed { requestCards(refs) }
        if room.closed {
            localPaused = false
            roomId = nil // сервер отписал нас сам; закрытую комнату оставляем на экране
            pending = []
            cancelAdvance()
            follower?.stop()
        } else {
            follow(room)
            scheduleAdvance()
        }
        keepSocket()
    }

    private func follow(_ snapshot: Room) {
        var next = snapshot
        if !limit.blend { next.blend = nil }
        follower?.follow(next)
    }

    private func onError(_ errorRoom: String, _ code: String) {
        if errorRoom == leaving {
            if roomId == nil { selection = .init(); tracks = [:] }
            leaving = nil // `not_member` / `closed`: нас там уже нет — выход состоялся
            keepSocket()
            return
        }
        guard errorRoom == roomId else { return }
        if confirmed == nil, let invite = joining, ["password_required", "entry_paused"].contains(code) {
            cancelJoinTimer()
            roomId = nil
            joining = nil
            entry = Entry(invite: invite, needsPassword: code == "password_required",
                          message: code == "entry_paused" ? RoomAccess.message(code) : nil)
            keepSocket()
            return
        }
        if joining != nil {
            joining = nil
            if ["closed", "not_member", "not_found"].contains(code) {
                invites.removeAll { $0.roomId == errorRoom }
            }
        }
        if let sent = blendRequest, sent == confirmed?.rev {
            blendRequest = nil
            switch code {
            case "incompatible", "bad_plan", "not_ready", "busy":
                say(Self.roomErrorText("bad_plan"))
                return
            case "late":
                say(Self.roomErrorText(code))
                return
            case "early" where confirmed?.blend?.stage == "armed":
                return // Повтор ведущего уже назначен. Не замыкаем таймер на нулевой задержке.
            default: break
            }
        }
        say(Self.roomErrorText(code))
        // «stale» сопровождается свежим снимком. Не запускаем старый трек между ответами.
        if code == "stale", awaitingPause {
            pendingPause?.rejected = true
            return
        }
        if code == "stale", pending.contains(.queueClear) { return }
        pendingPause = nil
        cancelRollback()
        cancelJoinTimer()
        pending = []
        guard let known = confirmed else {
            // не пустили (нет мест, закрыта, не звали): комнаты у нас нет
            roomId = nil
            room = nil
            keepSocket()
            return
        }
        if code == "not_member" { return clear() } // убрали, пока нас не было на связи: комнаты больше нет
        if code == "closed" {
            if !known.members.contains(where: { $0.username == me }) { return clear() }
            var closed = known
            closed.closed = true
            closed.playing = false
            confirmed = closed
            return adopt(closed)
        }
        adopt(known) // откат предсказания
    }

    /// Снимок комнаты, из которой выходим: без меня (или закрытая) — выход подтверждён, иначе опоздавший.
    private func onLeaveState(_ snapshot: Room) {
        guard !selection.stale(snapshot), snapshot.closed || !snapshot.isMember(me) else { return }
        if roomId == nil {
            finishSelection(snapshot, requested: true)
        }
        leaving = nil
        keepSocket()
    }

    private func onSuggested(room id: String, by: String, ref: String) {
        guard id == roomId, let room, !room.closed, RoomCore.canEditQueue(room, me), RoomSeed.catalogRef(ref) else { return }
        if suggestions.contains(where: { $0.by == by && $0.ref == ref }) { return }
        suggestions = Array((suggestions + [RoomSuggestion(by: by, ref: ref)]).suffix(Self.suggestionsMax))
        requestCards([ref])
        say(t("{name} предлагает трек в комнату", ["name": nameOf(by)]), peer: by)
    }

    private func onInvite(roomId id: String, from: String) {
        dismissed.remove(id)
        let invitation = RoomInvite(roomId: id, from: from)
        if checkInvitations {
            let account = owner, epoch = roomEpoch
            Task { [weak self] in
                guard let self, self.stillOwner, self.owner == account, self.roomEpoch == epoch else { return }
                await self.load()
                guard self.stillOwner, self.owner == account, self.roomEpoch == epoch,
                      self.invites.contains(invitation) else { return }
                self.showInvite(invitation)
            }
        } else {
            showInvite(invitation)
        }
    }

    private func showInvite(_ invitation: RoomInvite) {
        let id = invitation.roomId, from = invitation.from
        if let index = invites.firstIndex(where: { $0.roomId == id }) { invites[index] = invitation }
        else { invites.append(invitation) }
        let text = t("{name} зовёт тебя в комнату", ["name": from])
        // Карточка остаётся в списке. Действие уведомления не должно выводить из другой комнаты.
        guard roomId == nil, !busy, entry == nil else { return say(text, peer: from) }
        let account = owner, epoch = roomEpoch
        say(text, actions: [RoomToastAction(label: t("Войти")) { [weak self] in
            Task {
                guard let self, self.usable, self.me == account, self.roomEpoch == epoch,
                      self.roomId == nil, !self.busy, self.invites.contains(invitation) else { return }
                await self.accept(id)
                guard self.usable, self.me == account, self.roomEpoch == epoch &+ 1, self.roomId == id || self.entry?.invite.roomId == id,
                      !self.screenIsOpen else { return }
                Self.openHook?()
            }
        }], peer: from)
    }

    func clearPeer(_ name: String) {
        listLoad.reset()
        if room?.isMember(name) == true { verifyMembership = roomId }
        // Позвать мог третий участник. Состав приглашённой комнаты известен только серверу.
        checkInvitations = true
        invites = []
        entry = nil
        joining = nil
        suggestions.removeAll { FriendsCore.cleanNick($0.by) == name }
    }

    // MARK: REST

    /// Моя открытая комната и приглашения; лимиты мест — раз за запуск.
    func load() async {
        guard usable else { return }
        resetIfOtherAccount()
        let account = owner
        let epoch = roomEpoch
        let selection = deps.selection()
        let ticket = listLoad.begin()
        await loadLimit(ticket: ticket, account: account)
        guard usable, stillOwner, account == me, epoch == roomEpoch, !Task.isCancelled, listLoad.accepts(ticket) else { return }
        let reply = try? await deps.list()
        guard usable, stillOwner, account == me, epoch == roomEpoch, !Task.isCancelled,
              listLoad.finish(ticket, success: reply != nil), let mine = reply else { return }
        invites = mine.invites.filter { !dismissed.contains($0.roomId) && $0.roomId != room?.id }
        if let entry, !entry.submitting, !invites.contains(entry.invite) { self.entry = nil }
        // в моих открытых комнатах той, из которой выходим, уже нет — выход состоялся
        if let leaving, !mine.rooms.contains(where: { $0.id == leaving }) { self.leaving = nil }
        let open = mine.rooms.first { !$0.closed && $0.id != leaving }
        // Если сокет пропустил room.state, после смены прав REST должен подтвердить членство.
        if let id = verifyMembership, roomId == id {
            verifyMembership = nil
            guard mine.rooms.contains(where: { $0.id == id && $0.isMember(account) && !$0.closed }) else {
                clear()
                return
            }
        }
        if roomId == nil, room == nil, !busy, selection == deps.selection(), let open, open.isMember(account) {
            openRoom(open)
        } else if let id = roomId, let fresh = mine.rooms.first(where: { $0.id == id }) {
            onState(fresh) // живого соединения нет — снимок из REST (тот же `rev`-фильтр)
        }
        keepSocket()
    }

    private func loadLimit(ticket: UInt64, account: String) async {
        guard !limitLoaded, let found = try? await deps.limits(),
              !Task.isCancelled, usable, stillOwner, me == account, listLoad.accepts(ticket) else { return }
        limitLoaded = true
        limit = found
        if found.blend, roomId != nil {
            requestJoin()
            if let room { adopt(room) }
        }
    }

    /// Принять комнату с сервера как свою и подписаться на неё по сокету.
    private func openRoom(_ room: Room) {
        clear()
        roomId = room.id
        selection = RoomSelection(roomID: room.id, access: selectionAccess)
        confirmed = room
        adopt(room)
        requestJoin()
    }

    /// Новая комната (я — хост). `invite` — ники друзей: все проверяются до создания. → удалось ли.
    func create(invite: [String] = [], seed: RoomSeed = RoomSeed(nil, playing: false, generation: 0, mode: .empty),
                onClosed: @MainActor () -> Void = {},
                stillCurrent: @MainActor () -> Bool = { true }) async -> Bool {
        resetIfOtherAccount()
        guard usable, !busy, entry == nil, roomId == nil, !me.isEmpty else { return false }
        let account = me
        let epoch = roomEpoch
        let selection = deps.selection()
        busy = true
        defer { if epoch == roomEpoch { busy = false } }
        do {
            let created = try await seed.send(invite: invite, post: deps.postPart, finish: deps.create) {
                self.usable && self.me == account && self.roomEpoch == epoch && self.roomId == nil &&
                    selection == self.deps.selection() && stillCurrent()
            }
            // Повтор финализации возвращает последнее состояние уже созданной комнаты.
            // Если она успела закрыться, следующий запрос должен иметь новый идентификатор.
            if created.closed {
                onClosed()
                say(t("Комната закрыта"))
                return false
            }
            guard created.host == account, created.isMember(account) else {
                throw APIError(status: 0, code: "bad_queue", message: "")
            }
            openRoom(created)
            return true
        } catch {
            guard !Task.isCancelled, account == me, epoch == roomEpoch else { return false }
            say(Self.failText(error))
            return false
        }
    }

    /// Позвать друга в текущую комнату.
    func invite(_ username: String, name: String? = nil) async {
        guard let id = roomId, usable else { return }
        let shown = name ?? username
        do {
            let sent = try await deps.invite(id, username)
            say(sent ? t("{name} позван в комнату", ["name": shown]) : t("{name} уже в комнате", ["name": shown]))
        } catch {
            say(Self.failText(error))
        }
    }

    // MARK: вход, выход, операции

    /// Войти в комнату, куда позвали. Свою открытую (я хост) не бросаем — закрыть её надо явно.
    func accept(_ roomId: String) async {
        guard usable else { return }
        resetIfOtherAccount()
        guard entry == nil || entry?.invite.roomId == roomId else { return }
        if let cur = room, !cur.closed, cur.id != roomId {
            if cur.host == me { return say(t("Сначала закрой свою комнату")) }
            leave()
        }
        roomEpoch &+= 1
        busy = false
        let epoch = roomEpoch
        joining = invites.first { $0.roomId == roomId } ?? entry?.invite
        entry = nil
        if leaving == roomId { leaving = nil } // передумали выходить
        cancelRollback()
        cancelJoinTimer()
        pending = []
        pendingPause = nil
        self.roomId = roomId
        tracks = [:]
        asking = []
        selection = RoomSelection(roomID: roomId, access: selectionAccess)
        confirmed = nil
        room = nil
        cancelJoin = deps.after(Self.joinTTLMs) { [weak self] in self?.joinExpired(roomId) }
        keepSocket()
        do {
            try await deps.send(RoomWire.join(roomId, blend: limit.blend))
        } catch {
            guard epoch == roomEpoch, self.roomId == roomId else { return }
            cancelJoinTimer()
            self.roomId = nil
            joining = nil
            say(Self.failText(error))
            keepSocket()
        }
    }

    /// Ответа на `room.join` нет: комнату не показываем и не ждём (переподключение пришлёт `room.join` снова, если надо).
    private func joinExpired(_ id: String) {
        cancelJoin = nil
        guard roomId == id, confirmed == nil else { return }
        roomId = nil
        room = nil
        joining = nil
        say(Self.roomErrorText("timeout"))
        keepSocket()
    }

    func cancelEntry(_ request: Entry) {
        guard entry?.id == request.id, entry?.submitting == false else { return }
        if !invites.contains(where: { $0.roomId == request.invite.roomId }) {
            invites.append(request.invite)
        }
        entry = nil
    }

    func submitEntry(_ request: Entry, password: String) async {
        resetIfOtherAccount()
        guard usable, entry?.id == request.id, entry?.needsPassword == request.needsPassword,
              entry?.submitting == false, roomId == nil, !busy else { return }
        let id = request.invite.roomId
        guard entry?.needsPassword == true else { return await accept(id) }
        guard RoomAccess.valid(password) else { return }
        let epoch = roomEpoch, account = me
        entry?.submitting = true
        entry?.message = nil
        defer { if entry?.id == request.id { entry?.submitting = false } }
        func current() -> Bool {
            !Task.isCancelled && usable && account == me && epoch == roomEpoch && entry?.id == request.id && roomId == nil
        }
        do {
            let result = try await deps.enter(id, password, limit.blend)
            guard current() else { return }
            guard result.id == id, result.isMember(account), !result.closed else {
                entry?.message = RoomAccess.message(result.closed ? "closed" : "")
                return
            }
            // Сервер уже принял приглашение. При обрыве сокета нужна повторная подписка,
            // как после GET /rooms, а не повторный ввод пароля.
            invites.removeAll { $0.roomId == id }
            openRoom(result)
        } catch {
            guard current() else { return }
            let code = (error as? APIError)?.code ?? ""
            if ["not_member", "not_found", "closed"].contains(code) {
                entry = nil
                invites.removeAll { $0.roomId == id }
                say(RoomAccess.message(code))
                return
            }
            entry?.needsPassword = code != "entry_paused"
            entry?.message = RoomAccess.message(code)
        }
    }

    func hostAccess(_ id: String, account: String, change: RoomAccess.Change?) async throws -> RoomAccess {
        let epoch = roomEpoch
        func current() -> Bool {
            !Task.isCancelled && usable && account == owner && account == me && epoch == roomEpoch &&
                room?.id == id && room?.host == account && room?.closed == false
        }
        guard current() else { throw CancellationError() }
        accessRequest &+= 1
        let request = accessRequest
        do {
            let result = try await deps.access(id, change)
            guard current(), request == accessRequest else { throw CancellationError() }
            canRemoveMembers = result.canRemove == true
            return result
        } catch {
            guard current(), request == accessRequest else { throw CancellationError() }
            if change == nil { canRemoveMembers = false }
            throw error
        }
    }

    func removalTarget(_ username: String) -> Removal? {
        guard let room, room.id == roomId, !room.closed, canRemoveMembers,
              usable, owner == me, room.host == me, room.isMember(me), username != me,
              room.isMember(username), queueConfirmed, removing == nil else { return nil }
        return .init(roomID: room.id, host: me, username: username, epoch: roomEpoch, rev: room.rev)
    }

    func removeMember(_ target: Removal) async {
        func current() -> Bool {
            !Task.isCancelled && usable && roomEpoch == target.epoch && roomId == target.roomID &&
                target.host == me && owner == me && room?.host == me && room?.closed == false
        }
        guard current(), removing == nil else { return }
        guard target == removalTarget(target.username) else {
            say(t("Состояние комнаты изменилось. Попробуй ещё раз."))
            return
        }
        removing = target
        defer { if removing == target { removing = nil } }
        do {
            let next = try await deps.remove(target.roomID, target.username, target.rev)
            guard current(), removing == target else { return }
            // Ответ может прийти уже после room.state. При более новой ревизии
            // onState сохранит текущее состояние, включая повторный вход по приглашению.
            guard next.id == target.roomID, next.rev > target.rev, next.host == target.host,
                  !next.isMember(target.username), !next.djs.contains(target.username),
                  next.leader != target.username else {
                requestJoin()
                say(t("Состояние комнаты изменилось. Попробуй ещё раз."))
                return
            }
            onState(next)
        } catch {
            guard current(), removing == target else { return }
            if let api = error as? APIError, api.status == 409 {
                requestJoin()
                say(api.code == "not_member" ? Self.roomErrorText("no_user") :
                    t("Состояние комнаты изменилось. Попробуй ещё раз."))
            } else {
                if let api = error as? APIError, api.status == 404 || api.status == 405 { canRemoveMembers = false }
                say(Self.failText(error))
            }
        }
    }

    /// «Не сейчас»: убираем карточку (сервер отказа не знает — приглашение живёт, пока комната открыта).
    func decline(_ roomId: String) {
        dismissed.insert(roomId)
        invites.removeAll { $0.roomId == roomId }
    }

    /// «Синхронизировать» у слушателя: плеер встаёт на якорь комнаты сразу (`RoomPlayback.resyncNow`); вне комнаты — ничего.
    func resyncNow() {
        guard let room, !room.closed else { return }
        localPaused = false
        follower?.resyncNow()
    }

    /// Только нажатия пользователя. Коррекция часов, аудиофокус и смена источника идут прямо в движок.
    func transport(_ intent: RoomIntent) {
        resetIfOtherAccount()
        guard let room, !room.closed, room.id == roomId, room.isMember(me) else { return }
        switch intent {
        case .play, .pause, .toggle:
            let wantsPlay: Bool
            switch intent {
            case .play: wantsPlay = true
            case .pause: wantsPlay = false
            default: wantsPlay = !effectivePlaying
            }
            if room.host == me {
                if room.playing == wantsPlay {
                    if wantsPlay { resyncNow() }
                    return
                }
                op(wantsPlay ? .play(position: nil) : .pause(position: RoomCore.anchorPosition(room, serverNow: now())))
            } else if wantsPlay {
                resyncNow()
                if !room.playing { say(t("Хост поставил на паузу")) }
            } else if !localPaused {
                localPaused = true
                follower?.pauseLocally()
            }
        case .next: op(.next)
        case .previous: op(.prev)
        case let .seek(ms): op(.seek(position: ms))
        case let .speed(value): op(.speedSet(value))
        }
    }

    /// Выйти из комнаты (хост — закрывает её: так решает сервер).
    func leave() {
        let id = roomId
        selection.leaving(confirmed, current: selectionAccess)
        clear(keepingSelection: id != nil)
        guard let id else { return }
        leaving = id
        keepSocket()
        Task { await sendLeave() }
    }

    /// `room.leave`, пока выход не подтверждён: нет связи — сказать, дальше повторит `onConnected`.
    private func sendLeave() async {
        guard let id = leaving else { return }
        do { try await deps.send(RoomWire.leave(id)) } catch { say(Self.failText(error)) }
    }

    /// Убрать закрытую комнату с экрана.
    func dismissClosed() {
        if room?.closed == true { clear() }
    }

    /// Действие участника: предсказание сразу, отправка — сервер скажет `room.state` или `room.error`.
    func op(_ operation: RoomOp) {
        guard let cur = room, let id = roomId, owner == me else { return }
        if case let .suggest(ref) = operation {
            let epoch = roomEpoch
            Task {
                guard roomEpoch == epoch, roomId == id else { return }
                await suggest(ref)
            }
            return
        }
        if case .leave = operation { return leave() }
        switch operation {
        case .speedSet, .queueClear, .queueEditorSet, .queueVote, .queueReady:
            guard queueConfirmed else {
                say(t("Дождись подтверждения очереди."))
                return
            }
        default: break
        }
        switch RoomCore.apply(cur, by: me, operation, serverNow: now(), maxMembers: Int.max) {
        case let .failure(error):
            if error != .noop { say(Self.roomErrorText(error.rawValue)) }
        case let .success(next):
            switch operation {
            case .pause: pendingPause = .init(baseRev: confirmed?.rev ?? cur.rev)
            case .play, .queueClear, .close: pendingPause = nil
            default: break
            }
            blendRequest = nil
            pending.append(operation)
            room = next
            follow(next)
            scheduleAdvance()
            cancelRollback()
            let epoch = roomEpoch
            let timeout = rollbackGeneration
            cancelRollbackTimer = deps.after(Self.predictTTLMs) { [weak self] in
                guard let self, self.rollbackGeneration == timeout else { return }
                if self.awaitingPause {
                    // Задержка ответа не даёт права снова запустить трек с устаревшего снимка.
                    self.requestJoin()
                } else { self.revert() }
            }
            let message = RoomWire.opMessage(room: id, op: operation, clientRev: cur.rev)
            let previous = outgoingOp
            outgoingOp = Task { [weak self] in
                await previous?.value
                guard let self, !Task.isCancelled, self.roomEpoch == epoch, self.roomId == id, self.owner == self.me else { return }
                do { try await self.deps.send(message) } catch {
                    guard self.roomEpoch == epoch, self.roomId == id, self.owner == self.me,
                          let base = self.confirmed, base.rev <= cur.rev, self.pending.contains(operation) else { return }
                    self.say(Self.failText(error))
                    // Потеря отправки не подтверждает старое playing=true. Сверяем состояние,
                    // не повторяя паузу. После разрыва onConnected запросит новую сверку.
                    if self.awaitingPause { self.requestJoin() }
                    else { self.revert() }
                }
            }
        }
    }

    private var awaitingPause: Bool { pendingPause != nil && room?.playing == false }

    private nonisolated static func isPause(_ op: RoomOp) -> Bool {
        if case .pause = op { return true }
        return false
    }

    private func revert() {
        cancelRollback()
        pendingPause = nil
        pending = []
        if let confirmed { adopt(confirmed) }
    }

    // Сведение R6 не предсказываем. Сначала каждый участник подтверждает собственную пару,
    // затем сервер назначает общий старт. Клиент не отправляет ссылки на звук или свои настройки.
    enum BlendAction { case offer, start, cancel }

    @ObservationIgnored private var cancelBlendRefusal: RoomCancel?
    @ObservationIgnored private var blendRequest: Int?
    @ObservationIgnored private var blendReport: (rev: Int, ok: Bool, time: Int)?

    func blendIssue(_ snapshot: Room) -> String? {
        let access = deps.blendAccess()
        if !access.enabled { return t("Сведение временно отключено. Ваша настройка сохранится.") }
        if !access.deep { return t("Для сведения в комнате нужен Deep у хоста.") }
        if snapshot.speed != 1 { return t("Для сведения выбери скорость 1×.") }
        guard queueConfirmed, snapshot == room else { return t("Дождись подтверждения очереди.") }
        guard let a = RoomPlan.currentRef(snapshot), let b = snapshot.nextEntry?.ref,
              let length = tracks[a]?.durationMs, let next = tracks[b]?.durationMs,
              length > 0, next > 0 else { return t("Загружаю…") }
        if (snapshot.blend?.aEnd ?? length) - RoomCore.anchorPosition(snapshot, serverNow: now()) < 8000 || next <= 6000 {
            return t("До конца трека слишком мало времени для сведения.")
        }
        if snapshot.blend != nil && !snapshot.playing { return t("Продолжи воспроизведение, чтобы подтвердить переход.") }
        return nil
    }

    func blend(_ action: BlendAction, in snapshot: Room) {
        guard stillOwner, snapshot.host == me, limit.blend, snapshot == room, queueConfirmed else { return }
        switch action {
        case .offer:
            guard snapshot.blend == nil, blendIssue(snapshot) == nil, let next = snapshot.nextEntry,
                  let a = snapshot.queue[snapshot.pos].entryID, let b = next.entryID, a != b,
                  let aEnd = tracks[snapshot.queue[snapshot.pos].ref]?.durationMs,
                  let bEnd = tracks[next.ref]?.durationMs else { return }
            sendBlend(snapshot, op: ["type": "blend.offer", "version": 1, "a": a, "b": b,
                "a_end_ms": aEnd, "b_end_ms": bEnd, "duration_ms": 6000, "b_in_ms": 0])
        case .start:
            guard let plan = snapshot.blend, plan.stage == "preparing", blendIssue(snapshot) == nil,
                  plan.matches(snapshot, lengths: (plan.aEnd, plan.bEnd)),
                  Set(plan.ready) == Set(snapshot.members.map(\.username)) else { return }
            sendBlend(snapshot, op: ["type": "blend.start", "id": plan.id])
        case .cancel:
            guard let plan = snapshot.blend else { return }
            sendBlend(snapshot, op: ["type": "blend.cancel", "id": plan.id])
        }
    }

    func reportBlend(_ snapshot: Room, ready: Bool) {
        guard let plan = snapshot.blend, plan.stage == "preparing", snapshot == room,
              limit.blend, queueConfirmed, usable, stillOwner else { return }
        let ok = ready && deps.blendAccess().enabled
        guard !ok || !plan.ready.contains(me) else { return }
        let now = deps.localNow()
        if let sent = blendReport, sent.rev == snapshot.rev, sent.ok == ok, (0..<3000).contains(now - sent.time) { return }
        blendReport = (snapshot.rev, ok, now)
        sendBlend(snapshot, op: ["type": "blend.ready", "id": plan.id, "ready": ok])
        cancelBlendRefusal?()
        cancelBlendRefusal = nil
        // Поиск A мог так и не завершиться. Отказ по таймауту повторяем даже без следующего тика
        // плеера. Для положительного ответа тик сначала перепроверяет обе физические деки.
        if !ok {
            let epoch = roomEpoch
            cancelBlendRefusal = deps.after(3000) { [weak self] in
                guard let self, self.roomEpoch == epoch, self.room == snapshot,
                      self.blendReport?.ok == false, self.blendReport?.time == now else { return }
                self.blendReport = nil
                self.reportBlend(snapshot, ready: false)
            }
        }
    }

    private func sendBlend(_ snapshot: Room, op: [String: Any]) {
        let epoch = roomEpoch
        let message = RoomWire.json(["type": "room.op", "room": snapshot.id, "op": op, "client_rev": snapshot.rev])
        let manual = ["blend.start", "blend.cancel", "blend.offer"].contains(op["type"] as? String ?? "")
        Task { [weak self] in
            guard let self, self.limit.blend, self.usable, self.stillOwner, self.roomEpoch == epoch,
                  self.roomId == snapshot.id, !snapshot.closed, snapshot.isMember(self.me),
                  self.room == snapshot, self.queueConfirmed else { return }
            self.blendRequest = snapshot.rev
            do { try await self.deps.send(message) }
            catch {
                guard self.roomEpoch == epoch, self.stillOwner, self.confirmed == snapshot else { return }
                self.blendRequest = nil
                if manual { self.say(Self.failText(error)) }
                self.requestJoin()
            }
        }
    }

    /// Лидер: трек доиграл по часам сервера — `next`. Таймер ставим на каждое новое состояние и когда пришла длительность.
    private func scheduleAdvance() {
        cancelAdvance()
        guard let room, queueConfirmed, !room.closed, room.playing, room.leader == me, room.queue.indices.contains(room.pos),
              room.pos + 1 < room.queue.count else { return }
        let duration: Int
        if let plan = room.blend, plan.stage == "armed" {
            guard limit.blend, plan.matches(room, lengths: (plan.aEnd, plan.bEnd)) else { return }
            duration = plan.aEnd
        } else { duration = tracks[room.queue[room.pos].ref]?.durationMs ?? 0 }
        let key = "\(room.id):\(room.rev):\(room.pos)"
        guard duration > 0, key != advancedKey else { return }
        let wait = RoomCore.advanceDelay(room, durationMs: duration, serverNow: now())
        let generation = advanceGeneration
        cancelAdvanceTimer = deps.after(wait) { [weak self] in
            guard let self, self.advanceGeneration == generation else { return }
            self.advance(key)
        }
    }

    private func advance(_ key: String) {
        cancelAdvanceTimer = nil
        guard let room, queueConfirmed, room.playing, !room.closed, room.leader == me,
              "\(room.id):\(room.rev):\(room.pos)" == key, advancedKey != key else { return }
        if let plan = room.blend, plan.stage == "armed" {
            guard limit.blend, RoomCore.anchorPosition(room, serverNow: now()) >= plan.aEnd else {
                scheduleAdvance()
                return
            }
            // До подтверждения B остаётся на своей деке. Повтор прежнего rev не переключит его дважды.
            sendBlend(room, op: ["type": "blend.finish", "id": plan.id])
            let generation = advanceGeneration
            cancelAdvanceTimer = deps.after(3000) { [weak self] in
                guard let self, self.advanceGeneration == generation else { return }
                self.advance(key)
            }
            return
        }
        advancedKey = key
        op(.next)
    }

    /// Снято при показе меню. Отзыв права не превращает добавление в предложение и наоборот.
    struct TrackAction: Equatable {
        fileprivate let roomID, account, ref: String
        fileprivate let epoch: Int
        let edit: Bool
    }

    func trackAction(_ track: Track) -> TrackAction? {
        guard usable, owner == me, let room, room.id == roomId, !room.closed,
              room.isMember(me), RoomSeed.shareable(track) else { return nil }
        let edit = RoomCore.canEditQueue(room, me)
        guard !edit || room.queue.count < RoomCore.maxQueue else { return nil }
        return TrackAction(roomID: room.id, account: me, ref: track.ref, epoch: roomEpoch, edit: edit)
    }

    @discardableResult
    func submitTrack(_ track: Track, using action: TrackAction) -> Bool {
        guard trackAction(track) == action else {
            say(t("Состояние комнаты изменилось. Попробуй ещё раз."))
            return false
        }
        op(action.edit ? .queueAdd(ref: track.ref) : .suggest(ref: track.ref))
        return true
    }

    /// Приглашение редакторам очереди. Локальные адреса другим участникам не передаются.
    func suggest(_ ref: String) async {
        guard let id = roomId, let room, owner == me, !room.closed, room.isMember(me),
              RoomSeed.catalogRef(ref) else { return }
        let epoch = roomEpoch
        do {
            try await deps.send(RoomWire.suggest(id, ref: ref))
            guard roomEpoch == epoch, owner == me else { return }
            say(t("Предложение отправлено"))
        } catch {
            guard roomEpoch == epoch, owner == me else { return }
            say(Self.failText(error))
        }
    }

    /// Предложение разобрано: в очередь (если могу) или просто убрать.
    func resolveSuggestion(_ suggestion: RoomSuggestion, toQueue: Bool) {
        guard suggestions.contains(suggestion), let room, RoomCore.canEditQueue(room, me) else { return }
        suggestions.removeAll { $0 == suggestion }
        if toQueue { op(.queueAdd(ref: suggestion.ref)) }
    }

    func nameOf(_ username: String) -> String {
        if let name = room?.members.first(where: { $0.username == username })?.displayName, !name.isEmpty { return name }
        return username
    }

    // MARK: треки очереди

    /// Карточка трека: кэш, потом сервис.
    func track(_ ref: String) async -> Track? {
        guard stillOwner else { return nil }
        if let known = tracks[ref] { return known }
        let epoch = roomEpoch
        let found = await deps.fetchTracks([ref]).filter { !$0.value.title.isEmpty }
        guard epoch == roomEpoch, stillOwner, room?.closed != true else { return nil }
        remember(found)
        return found[ref]
    }

    private func remember(_ found: [String: Track]) {
        guard !found.isEmpty else { return }
        tracks.merge(found) { _, new in new }
        scheduleAdvance() // могла прийти длительность играющего трека
    }

    /// Недостающие карточки очереди — пачками: из кэша, остальное у сервиса (плеер ждёт их через `track`).
    private func requestCards(_ refs: [String]) {
        let epoch = roomEpoch
        Task { await fillTracks(refs, epoch: epoch) }
    }

    private func fillTracks(_ refs: [String], epoch: Int) async {
        guard epoch == roomEpoch, stillOwner, room?.closed != true else { return }
        var seen = Set<String>()
        let need = refs.filter { tracks[$0] == nil && !asking.contains($0) && seen.insert($0).inserted }
        guard !need.isEmpty else { return }
        asking.formUnion(need)
        defer { if epoch == roomEpoch { asking.subtract(need) } }
        for start in stride(from: 0, to: need.count, by: Self.fillChunk) {
            let chunk = Array(need[start ..< min(start + Self.fillChunk, need.count)])
            let found = await deps.fetchTracks(chunk).filter { !$0.value.title.isEmpty }
            guard epoch == roomEpoch, stillOwner, room?.closed != true else { return }
            remember(found)
        }
    }

    // MARK: тексты

    /// Сколько мест в комнате: решает подписка хоста. Свою знаем, чужую — только по тому, что уже сидит больше `free`.
    static func roomCapacity(_ limit: RoomLimit, memberCount: Int, hostIsMeAndDeep: Bool) -> Int {
        hostIsMeAndDeep || memberCount > limit.free ? limit.deep : limit.free
    }

    /// Коды ошибок комнат, у которых есть свой текст.
    private static let knownCodes: Set<String> = [
        "forbidden", "full", "already_open", "not_allowed", "closed", "not_member", "bad_index", "no_user", "not_found",
        "self", "too_many", "no_live", "signed_out", "queue_changed", "bad_queue", "queue_incomplete", "queue_busy", "stale",
    ]

    /// Код ошибки сервера или ядра → текст без технических кодов.
    static func roomErrorText(_ code: String) -> String {
        switch code {
        case "late": t("До конца трека слишком мало времени для сведения.")
        case "bad_plan", "not_ready", "busy": t("Сведение доступно, когда все участники подключены и поддерживают переход.")
        case "bad_speed": t("Выбери скорость от 0,5× до 2× с шагом 0,01.")
        case "incompatible": t("Для общей скорости нужна новая версия Sonar у всех участников.")
        case "forbidden": t("У этой роли нет на это прав")
        case "full": t("В комнате нет мест")
        case "queue_changed", "stale": t("Очередь изменилась. Проверь выбор ещё раз.")
        case "bad_queue": t("Проверь очередь и позицию трека.")
        case "queue_incomplete": t("Получена только часть очереди. Повтори отправку.")
        case "queue_busy": t("Слишком много незавершённых очередей. Попробуй позже.")
        case "already_open": t("У тебя уже есть открытая комната — закрой её или выйди")
        case "not_allowed": t("Этого человека нельзя позвать: он не в друзьях или закрыл приглашения")
        case "closed": t("Комната закрыта")
        case "not_member": t("Ты не в комнате")
        case "bad_index": t("Так нельзя: этот трек играет или очередь кончилась")
        case "no_user": t("Этого участника уже нет в комнате")
        case "not_found": t("Не нашлось: комнаты или человека нет")
        case "self": t("Себя звать не нужно")
        case "too_many": t("Столько людей сразу позвать нельзя")
        case "no_live": t("Нет связи с сервером — комната подключится, когда она появится")
        case "signed_out": t("Нужно войти в аккаунт")
        default: t("Не получилось: попробуй ещё раз")
        }
    }

    /// Ошибка запроса → текст для тоста: код комнат — его текст, сеть и офлайн — готовое сообщение клиента.
    static func failText(_ error: Error) -> String {
        guard let api = error as? APIError else { return roomErrorText("") }
        if knownCodes.contains(api.code) || ["bad_speed", "incompatible"].contains(api.code) || api.message.isEmpty {
            return roomErrorText(api.code)
        }
        return api.code.hasPrefix("banned") || api.code == "account_banned" ? roomErrorText("") : t(api.message)
    }
}
