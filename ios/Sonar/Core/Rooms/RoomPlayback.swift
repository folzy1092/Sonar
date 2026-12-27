import Foundation

// Что делать плееру под состояние комнаты (docs/ROOMS.md §2) — порт ПК `windows/src/lib/rooms/room-playback.ts`,
// `room-playback.svelte.ts` и `room-context.ts`: чистый план без плеера и сети (его гоняют тесты) и «ведение» —
// раз в секунду и на каждое новое состояние сверяем плеер с якорем и делаем то, что скажет план.
// Менять в обоих местах. Общая скорость задаётся комнатой. Поправка дрейфа остаётся в движке.

/// Контекст плеера в комнате: `room:<id>`. По нему плеер не дописывает «похожие» к очереди из одного трека, не включает
/// Волну и повтор, а слушатель понимает, что играет под комнату.
enum RoomContext {
    static let prefix = "room:"

    static func of(_ roomId: String) -> String { prefix + roomId }

    static func isRoom(_ context: String?) -> Bool { context?.hasPrefix(prefix) == true }
}

/// Личная очередь принадлежит тому же аккаунту и конкретному сеансу комнаты.
/// Пустая комната хранит этот снимок до выхода, пока пользователь не выбрал своё.
struct RoomQueueReturn {
    /// Только в памяти. В комнату и в синхронизацию эти значения не попадают.
    struct Tempo {
        let fixed: FixedTempoSelection?
        let manual: Float?

        /// Сохранённый звук берём из библиотеки заново. Разовая скорость остаётся у того же вхождения.
        func rate(moved: Bool, hasTrackSound: Bool) -> Float? {
            moved || hasTrackSound ? nil : manual
        }
    }

    let account: String
    let roomID: String
    let snapshot: PlaybackSnapshot?
    var tempo: Tempo?

    func personalQueue(account: String, roomID: String, context: String) -> PlaybackSnapshot? {
        personalPlayback(account: account, roomID: roomID, context: context)?.snapshot
    }

    func personalPlayback(account: String, roomID: String, context: String) -> (snapshot: PlaybackSnapshot, tempo: Tempo?)? {
        guard account == self.account, roomID == self.roomID, context == RoomContext.of(roomID),
              !RoomContext.isRoom(snapshot?.context), let queue = snapshot?.restored(.queue) else { return nil }
        return (queue, tempo)
    }
}

/// Решения плеера в комнате — чистые функции (движок тяжёлый для теста, правило проверяем отдельно).
enum RoomRules {
    /// Повтор в комнате не работает: очередь ведёт сервер.
    static func loop(_ mode: RepeatMode, inRoom: Bool) -> RepeatMode { inRoom ? .off : mode }

    /// Контекст из снимка очереди: комнаты там не бывает (комната живёт только пока мы в ней) — срезаем.
    static func restoredContext(_ context: String) -> String { RoomContext.isRoom(context) ? "" : context }

    /// В комнате используется общая скорость с поправкой дрейфа.
    static func rate(own: Float, inRoom: Bool, roomRate: Float?) -> Float { inRoom ? (roomRate ?? 1) : own }

    /// Скорость, которую пишем в звук трека: в комнате `current` — комнатная, пишем сохранённую скорость трека (или 1×).
    static func soundRate(current: Float, inRoom: Bool, saved: Double?) -> Double {
        inRoom ? (saved ?? 1) : Double(current)
    }

    /// Личный тон и скорость сейчас не звучат, хотя сохраняются в настройках трека.
    static func ownSoundParts(_ sound: TrackSound, inRoom: Bool) -> [String]? {
        guard inRoom else { return sound.ownParts }
        var active = sound
        active.pitch = 0
        active.rate = 1
        let parts = active.ownParts
        return parts.isEmpty ? nil : parts
    }
}

/// Что сейчас у нас в плеере.
struct RoomLocal: Equatable, Sendable {
    var ref: String?
    var positionMs: Int
    /// Длительность трека в плеере; 0 — ещё не знаем.
    var durationMs: Int
    var playing: Bool
}

struct RoomPlan: Equatable, Sendable {
    /// Нужного трека в плеере нет — загрузить его (потом план строится заново).
    var load: String?
    /// Должен ли звук идти прямо сейчас.
    var play: Bool
    /// Куда перемотать; nil — не трогать.
    var seekMs: Int?
    /// Общая скорость с поправкой до 3 %.
    var rate: Double
    /// Трек ещё не стартовал: через сколько мс включить; nil — не ждём.
    var startInMs: Int?

    /// Запас у конца трека: позиция ближе этого к реальной длине — трек у лидера кончился, хвост не крутим.
    static let endEpsilonMs = 300

    static let idle = RoomPlan(load: nil, play: false, seekMs: nil, rate: 1, startInMs: nil)

    /// Играющий трек комнаты (`queue[pos]`); закрытая или пустая комната — nil.
    nonisolated static func currentRef(_ room: Room) -> String? {
        guard !room.closed, room.queue.indices.contains(room.pos) else { return nil }
        return room.queue[room.pos].ref
    }

    /// - Parameter force: «Синхронизировать» — слушатель просит встать на якорь прямо сейчас, даже если расхождение
    ///   мелкое (вместо подстройки сразу переходим к позиции лидера и общей скорости). Загрузка
    ///   трека, будущий якорь и конец трека остаются как есть. Зеркало ПК и Android (менять везде сразу).
    nonisolated static func make(_ room: Room, local: RoomLocal, serverNow: Int, force: Bool = false) -> RoomPlan {
        guard let ref = currentRef(room) else { return .idle }
        var plan = RoomPlan.idle
        plan.rate = room.sharedSpeed
        if local.ref != ref {
            plan.load = ref
            return plan
        }
        // трек у лидера доиграл (а следующего ещё нет или лидер не успел нажать): стоим на конце, трек не перезагружаем
        if room.playing, local.durationMs > 0,
           RoomCore.anchorPosition(room, serverNow: serverNow) >= local.durationMs - endEpsilonMs {
            return plan
        }
        switch RoomSync.action(room, localPosition: local.positionMs, serverNow: serverNow) {
        case let .wait(startIn):
            // якорь в будущем: встаём в начало и включаем ровно к старту
            plan.seekMs = local.positionMs > RoomSync.okMs || local.playing ? 0 : nil
            plan.startInMs = startIn
        case let .seek(position, _):
            plan.play = room.playing
            plan.seekMs = position
        case let .nudge(rate, _):
            plan.play = true
            if force || rate == plan.rate {
                plan.seekMs = RoomCore.anchorPosition(room, serverNow: serverNow)
            } else {
                plan.rate = rate
            }
        case .none:
            plan.play = room.playing
            if force { plan.seekMs = RoomCore.anchorPosition(room, serverNow: serverNow) }
        }
        return plan
    }

    /// «Синхронизировать» доступна каждому гостю, включая назначенного лидера.
    /// Зеркало ПК `canResync` и Android `RoomsLogic.canResync` (менять везде сразу).
    nonisolated static func canResync(_ room: Room, me: String) -> Bool {
        room.isMember(me) && room.host != me && currentRef(room) != nil
    }
}

/// Плеер, каким его видит комната. На iPhone — `PlaybackEngine` (расширение ниже), в тестах — подделка.
@MainActor
protocol RoomPlayer: AnyObject {
    var roomQueueGeneration: Int { get }
    /// Играет трек этой комнаты (контекст `room:<id>`) — его состояние; иначе nil (в плеере чужая музыка или пусто).
    func local(inRoom id: String) -> RoomLocal?
    /// Плеер ещё открывает трек — пока не трогаем.
    var isOpening: Bool { get }
    /// Трек комнаты в плеер, с паузой на старте; true — плеер его взял.
    func open(_ track: Track, inRoom id: String) -> Bool
    func syncRate(_ rate: Double?)
    func seek(toMs ms: Int)
    func resume()
    /// Пауза по воле комнаты (лидер остановил, трек ещё не стартовал).
    func pauseForRoom()
    /// Плеер на паузе не от комнаты (наушники, таймер сна, звонок, сам человек): не возобновляем, пока она не снята.
    var pausedOutsideRoom: Bool { get }
    /// Новое состояние комнаты — снова ведёт она.
    func releaseRoomHold()
    /// Трек, который плеер последним не смог открыть.
    var lastFailedRef: String? { get }
    /// Комната кончилась для плеера: если играл её трек — пауза и контекст сброшен.
    func clearRoomQueue(_ id: String)
    func endRoom(_ id: String)
}

/// Вторая дека принадлежит только комнате. Вход в роль хоста или личная подписка
/// гостя не дают права принять план без проверки обоих источников на этом устройстве.
@MainActor
protocol RoomBlendPlayer: RoomPlayer {
    func prepareRoomBlend(_ room: Room, next: Track) async -> Bool
    func applyRoomBlend(_ room: Room, now: Int, held: Bool, force: Bool) -> Bool
    func promoteRoomBlend(_ room: Room, previous: Room, held: Bool) -> Bool
    func discardRoomBlend()
}

@MainActor
final class RoomPlayback {
    static let tickMs = 1000

    /// Карточка трека по ref (кэш, потом сервис); нет — nil, трек у нас пропускается.
    typealias Resolve = @MainActor (String) async -> Track?

    private let player: RoomPlayer
    private let resolve: Resolve
    private let serverNow: @MainActor () -> Int
    private var room: Room?
    private var queueGeneration: Int?
    private var localPaused = false
    private var ticker: Task<Void, Never>?
    private var startTimer: Task<Void, Never>?
    // При возврате оптимистической команды rev и entryID могут совпасть с прежними.
    // Поколение различает две попытки открытия даже при A → B → A.
    private var selection = 0
    private var running: Int?
    private var again = false
    /// «Синхронизировать» нажата: ближайший шаг перематывает на якорь, даже если расхождение мелкое.
    private var forceSeek = false
    /// Ref, который не удалось найти: не долбим сервис каждую секунду, пока трек в комнате не сменится.
    private var missing: String?
    /// Трек в плеере не открылся (404): повторяем только когда комната дала новое состояние (rev), а не каждую секунду.
    private var stalled: (ref: String, rev: Int)?

    private let ready: @MainActor (Room, Bool) -> Void
    private var peer: RoomBlendPlayer? { player as? RoomBlendPlayer }
    private var preparing: Task<Void, Never>?
    private var prepareTimeout: Task<Void, Never>?
    private var frameTimer: Task<Void, Never>?
    private var prepared: Bool?
    private var attemptID = 0

    init(player: RoomPlayer, resolve: @escaping Resolve, serverNow: @escaping @MainActor () -> Int,
         ready: @escaping @MainActor (Room, Bool) -> Void = { _, _ in }) {
        self.ready = ready
        self.player = player
        self.resolve = resolve
        self.serverNow = serverNow
    }

    /// Следовать за комнатой; новый снимок — сразу сверка.
    func follow(_ room: Room) {
        if let known = self.room, known.id != room.id { stop() }
        let promoted = reconcileBlend(room)
        // Не оставлять комнату в вечном ожидании, если не ответил даже поиск текущей A.
        if room.blend?.stage == "preparing", prepareTimeout == nil, prepared == nil {
            let ticket = attemptID
            prepareTimeout = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
                guard let self, self.attemptID == ticket, self.prepared == nil,
                      let latest = self.room, latest.blend?.stage == "preparing" else { return }
                self.refuse(latest)
            }
        }
        // Голос, ответ о готовности и роль в очереди меняют rev, но не транспорт.
        // Даже пропустив промежуточные ответы при переподключении, не снимаем внешнюю паузу.
        if let known = self.room, known.hasChoices, room.hasChoices, !room.closed,
           known.queue == room.queue, known.pos == room.pos, known.playing == room.playing,
           known.anchor == room.anchor, known.sharedSpeed == room.sharedSpeed, known.leader == room.leader {
            if stalled?.rev == known.rev { stalled?.rev = room.rev }
            self.room = room
            if known.blend != room.blend { Task { await run() } }
            return
        }
        let wasPlaying = self.room?.playing == true
        if self.room?.id != room.id { queueGeneration = player.roomQueueGeneration }
        if let known = self.room, known.rev != room.rev, !localPaused, queueGeneration == player.roomQueueGeneration {
            player.releaseRoomHold()
        }
        if let known = self.room, !Self.sameEntry(known, room) {
            selection &+= 1
            missing = nil
            stalled = nil
            forceSeek = false
            clearStart()
            if !promoted, !room.closed, !room.queue.isEmpty, queueGeneration == player.roomQueueGeneration,
               player.local(inRoom: room.id)?.ref != nil {
                player.clearRoomQueue(room.id)
                queueGeneration = player.roomQueueGeneration
            }
        }
        self.room = room
        if room.closed {
            stop()
            return
        }
        if !room.playing {
            clearStart()
            if !room.queue.isEmpty, queueGeneration == player.roomQueueGeneration,
               let local = player.local(inRoom: room.id), wasPlaying || local.playing || player.isOpening {
                player.pauseForRoom()
            }
        }
        if room.queue.isEmpty {
            // Даже незавершённое открытие должно потерять право на автозапуск.
            // Сама комната остаётся открытой, личный плеер не трогаем.
            clearStart()
            ticker?.cancel()
            ticker = nil
            forceSeek = false
            missing = nil
            stalled = nil
            if player.local(inRoom: room.id) != nil, queueGeneration == player.roomQueueGeneration {
                player.clearRoomQueue(room.id)
                queueGeneration = player.roomQueueGeneration
            }
            return
        }
        if ticker == nil {
            ticker = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(for: .milliseconds(Self.tickMs))
                    if Task.isCancelled { return }
                    await self?.run()
                }
            }
        }
        Task { await run() }
    }

    private func cancelBlend() {
        attemptID &+= 1
        prepareTimeout?.cancel()
        prepareTimeout = nil
        preparing?.cancel()
        preparing = nil
        frameTimer?.cancel()
        frameTimer = nil
        prepared = nil
        if queueGeneration == player.roomQueueGeneration { peer?.discardRoomBlend() }
    }

    private func reconcileBlend(_ next: Room) -> Bool {
        guard let old = room, let plan = old.blend else { return false }
        if !next.closed, plan.id == next.blend?.id, Self.sameEntry(old, next), old.nextEntry == next.nextEntry,
           let current = next.blend, current.stage == "preparing" || current.stage == "armed",
           current.matches(next, lengths: (plan.aEnd, plan.bEnd)) { return false }
        defer { cancelBlend() }
        // Обычный ручной next не должен принять B на середине сведения.
        guard plan.stage == "armed", !next.closed, next.playing, next.pos == old.pos + 1,
              next.queue.indices.contains(next.pos), next.queue[next.pos] == old.nextEntry,
              next.anchor.position >= plan.bIn + plan.duration,
              queueGeneration == player.roomQueueGeneration, prepared == true,
              peer?.promoteRoomBlend(next, previous: old, held: localPaused || player.pausedOutsideRoom) == true
        else { return false }
        queueGeneration = player.roomQueueGeneration
        return true
    }

    private func refuse(_ snapshot: Room) {
        cancelBlend()
        prepared = false
        if snapshot.blend?.stage == "preparing" { ready(snapshot, false) }
    }

    /// Возвращает true, когда транспорт обеих дек уже ведут общие часы.
    private func mix(_ snapshot: Room, local: RoomLocal?) -> Bool {
        guard let plan = snapshot.blend, plan.stage == "preparing" || plan.stage == "armed" else { return false }
        guard let peer, let next = snapshot.nextEntry, plan.matches(snapshot, lengths: (plan.aEnd, plan.bEnd)),
              local?.ref == RoomPlan.currentRef(snapshot), player.lastFailedRef != local?.ref else {
            refuse(snapshot)
            return false
        }
        if prepared == nil, preparing == nil {
            let ticket = attemptID
            preparing = Task { [weak self, resolve] in
                let track = await resolve(next.ref)
                guard !Task.isCancelled, let self, ticket == self.attemptID,
                      self.queueGeneration == peer.roomQueueGeneration else { return }
                var success = false
                if let track, track.ref == next.ref, track.available {
                    success = await peer.prepareRoomBlend(snapshot, next: track)
                }
                guard !Task.isCancelled, ticket == self.attemptID else { return }
                self.prepareTimeout?.cancel()
                self.prepareTimeout = nil
                self.preparing = nil
                if success { self.prepared = true }
                else if let latest = self.room { self.refuse(latest); return }
                await self.run()
            }
        }
        guard let prepared else { return false }
        if !prepared {
            if plan.stage == "preparing" { ready(snapshot, false) }
            return false
        }
        let held = localPaused || player.pausedOutsideRoom
        let now = serverNow()
        guard peer.applyRoomBlend(snapshot, now: now, held: held, force: forceSeek) else {
            refuse(snapshot)
            return false
        }
        if plan.stage == "preparing" {
            ready(snapshot, true)
            return false
        }
        frameTimer?.cancel()
        frameTimer = nil
        if !held, snapshot.playing, let start = plan.start {
            let delay = max(20, min(500, start - now))
            if now < start + plan.duration {
                frameTimer = Task { [weak self] in
                    do { try await Task.sleep(for: .milliseconds(delay)) } catch { return }
                    _ = self?.renderFrame()
                }
            }
        }
        // До входа в стык оставляем стандартную синхронизацию A, включая будущий якорь.
        return RoomCore.anchorPosition(snapshot, serverNow: now) >= plan.aOut - 500
    }

    private func renderFrame() -> Bool {
        guard let room, room.blend?.stage == "armed", queueGeneration == player.roomQueueGeneration else { return false }
        return mix(room, local: player.local(inRoom: room.id))
    }

    private static func sameEntry(_ a: Room, _ b: Room) -> Bool {
        guard a.queue.indices.contains(a.pos), b.queue.indices.contains(b.pos) else {
            return a.queue.isEmpty && b.queue.isEmpty
        }
        let old = a.queue[a.pos], current = b.queue[b.pos]
        guard old.ref == current.ref else { return false }
        // У старого сервера нет entry_id. Не объединяем соседние копии одного трека.
        if old.entryID == nil && current.entryID == nil { return a.pos == b.pos }
        return old.entryID == current.entryID
    }

    func pauseLocally() {
        guard let room else { return }
        localPaused = true
        frameTimer?.cancel()
        clearStart()
        if queueGeneration == player.roomQueueGeneration, player.local(inRoom: room.id) != nil {
            player.pauseForRoom()
        }
    }

    /// Жёсткая подстройка прямо сейчас: на якорь лидера, не дожидаясь секундного тика (кнопка «Синхронизировать»).
    func resyncNow() {
        guard room != nil else { return }
        localPaused = false
        queueGeneration = player.roomQueueGeneration
        // Явный запрос повторяет поиск недоступного трека один раз. Тик его не повторяет.
        missing = nil
        if prepared == false { cancelBlend() }
        // нажатие — явное желание вернуться в комнату: чужую паузу (наушники, звонок) снимаем, как при новом состоянии комнаты
        player.releaseRoomHold()
        forceSeek = true
        Task { await run() }
    }

    /// Вышли из комнаты или её закрыли: плеер останавливаем, если он играл под комнату.
    func stop() {
        cancelBlend()
        selection &+= 1
        localPaused = false
        let previous = room
        room = nil
        forceSeek = false
        missing = nil
        stalled = nil
        ticker?.cancel()
        ticker = nil
        clearStart()
        if let previous, queueGeneration == player.roomQueueGeneration {
            player.endRoom(previous.id)
        }
        queueGeneration = nil
    }

    private func clearStart() {
        startTimer?.cancel()
        startTimer = nil
    }

    func run() async {
        let attempt = selection
        if running == attempt {
            again = true
            return
        }
        running = attempt
        defer { if running == attempt { running = nil } }
        repeat {
            again = false
            await step()
        } while selection == attempt && again
    }

    private func step() async {
        guard let room, !room.queue.isEmpty else { return }
        guard queueGeneration == player.roomQueueGeneration else {
            if room.blend?.stage == "preparing" { refuse(room) }
            return
        }
        guard !player.isOpening else { return }
        let local = player.local(inRoom: room.id)
        let plan = RoomPlan.make(room, local: local ?? RoomLocal(ref: nil, positionMs: 0, durationMs: 0, playing: false),
                                 serverNow: serverNow(), force: forceSeek)
        if room.blend != nil, plan.load == nil, mix(room, local: local) {
            forceSeek = false
            clearStart()
            return
        }
        // флаг гасим, когда шаг дошёл до плеера: пока грузим трек или плеер открывает его, просьба ждёт
        if plan.load == nil { forceSeek = false }
        // нечего грузить, а в плеере не комната (комната пустая, лидер ждёт): чужую музыку не трогаем
        if plan.load == nil, local == nil { return }
        if let ref = plan.load {
            await load(ref, in: room)
            return
        }
        clearStart()
        if localPaused {
            if local?.playing == true { player.pauseForRoom() }
            player.syncRate(room.sharedSpeed)
            return
        }
        player.syncRate(plan.rate)
        if let seek = plan.seekMs { player.seek(toMs: seek) }
        if let startIn = plan.startInMs {
            player.pauseForRoom()
            startTimer = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(startIn))
                if Task.isCancelled { return }
                await self?.run()
            }
            return
        }
        let playing = local?.playing ?? false
        if plan.play, !playing {
            if mayResume(local, in: room) { player.resume() }
        } else if !plan.play, playing {
            player.pauseForRoom()
        }
    }

    /// Можно ли включать плеер: не стоит ли на нём чужая пауза и не лежит ли трек, который только что не открылся.
    private func mayResume(_ local: RoomLocal?, in room: Room) -> Bool {
        if player.pausedOutsideRoom { return false }
        guard let ref = local?.ref, ref == player.lastFailedRef else {
            stalled = nil
            return true
        }
        let known = stalled
        stalled = (ref, room.rev)
        // первый провал уже показан тостом; повтор — только на новом состоянии комнаты
        return known != nil && known?.ref == ref && known?.rev != room.rev
    }

    private func load(_ ref: String, in room: Room) async {
        // трека не достать (не нашли / плеер не взял) — просьба «Синхронизировать» уходит вместе с ним, а не ждёт до следующего трека
        if ref == missing {
            if room.blend?.stage == "preparing" { refuse(room) }
            forceSeek = false
            return
        }
        let attempt = selection
        let track = await resolve(ref)
        // Во время поиска могли очистить очередь и вновь добавить тот же ref.
        guard selection == attempt, queueGeneration == player.roomQueueGeneration, let current = self.room,
              current.id == room.id,
              RoomPlan.currentRef(current) == ref else { return }
        guard let track, track.ref == ref else {
            if current.blend?.stage == "preparing" { refuse(current) }
            missing = ref
            forceSeek = false
            return
        }
        missing = nil
        // плеер мог не взять трек (файл пропал, офлайн) — тогда не крутимся по кругу
        if player.open(track, inRoom: room.id) {
            queueGeneration = player.roomQueueGeneration
            again = true
        } else {
            if current.blend?.stage == "preparing" { refuse(current) }
            missing = ref
            forceSeek = false
        }
    }
}

extension PlaybackEngine: RoomPlayer {
    func local(inRoom id: String) -> RoomLocal? {
        guard contextTitle == RoomContext.of(id) else { return nil }
        return RoomLocal(ref: current?.ref, positionMs: Int(position * 1000), durationMs: Int(duration * 1000), playing: isPlaying)
    }

    var isOpening: Bool { roomStartBlocked }

    func syncRate(_ rate: Double?) { setRoomRate(rate.map { Float($0) }) }

    func seek(toMs ms: Int) { seek(to: Double(ms) / 1000) }
}
