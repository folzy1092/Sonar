import XCTest
@testable import Sonar

/// Живая комната (`RoomLive`) — те же случаи, что ПК `room-live.test.ts`: предсказание и откат, чужой снимок поверх
/// неподтверждённого, `not_member`, повтор `leave` после переподключения, автопереход только у лидера.
/// Сеть и таймеры — подделки: время идёт, только когда тест сам «стреляет» таймером.
@MainActor
final class RoomLiveTests: XCTestCase {
    // MARK: стенд

    @MainActor
    final class FakeTimer {
        let ms: Int
        let work: @MainActor () -> Void
        var cancelled = false
        var fired = false
        init(ms: Int, work: @escaping @MainActor () -> Void) {
            self.ms = ms
            self.work = work
        }
    }

    @MainActor
    final class Follower: RoomFollower {
        var followed: [Room] = []
        var stops = 0
        var resyncs = 0
        var localPauses = 0
        func pauseLocally() { localPauses += 1 }
        func follow(_ room: Room) { followed.append(room) }
        func stop() { stops += 1 }
        func resyncNow() { resyncs += 1 }
    }

    @MainActor
    final class Rig {
        var me = "host"
        var selection = 0
        var onList: (@MainActor () -> Void)?
        var enter: (@MainActor (String, String) async throws -> Room)?
        var access: (@MainActor (String, RoomAccess.Change?) async throws -> RoomAccess)?
        var remove: (@MainActor (String, String, Int) async throws -> Room)?
        var onCreate: (@MainActor () -> Void)?
        var session = 0
        var blendProtocol = false
        var blendEnabled = true
        var deep = false
        var usable = true
        var localNow = 1000
        var attempted: [String] = []
        var sent: [String] = []
        var sendError: Error?
        var rooms: [Room] = []
        var invites: [RoomInvite] = []
        var timers: [FakeTimer] = []
        var said: [String] = []
        var saidActions: [[RoomToastAction]] = []
        var socketOn = false
        var listCalls = 0
        var failList = false
        var keep: [Bool] = []
        var tracks: [String: Track] = [:]
        var visibility: RoomSelection.Access? = .init(username: "host", session: 1, server: 1, privacy: 1,
                                                     visibility: 1, offline: 1)
        var cardRequests = 0
        var afterCards: (() -> Void)?
        var created: Room?
        var staged: [RoomSeed.Part] = []
        var manifests: [RoomSeed.Manifest] = []
        var onPart: (() -> Void)?
        let follower = Follower()
        var live: RoomLive!

        init() {
            // Задачи `RoomLive` (`fillTracks`, `sendJoin`, `load`…) переживают тест и зовут эти замыкания, когда `Rig` уже
            // освобождён: `unowned` тут роняет весь процесс тестов, поэтому только `weak` и безобидные значения по умолчанию.
            let deps = RoomLiveDeps(
                me: { [weak self] in self?.me ?? "" },
                selection: { [weak self] in self?.selection ?? 0 },
                usable: { [weak self] in self?.usable ?? false },
                localNow: { [weak self] in self?.localNow ?? 0 },
                send: { [weak self] text in
                    guard let self else { return }
                    self.attempted.append(text)
                    if let error = self.sendError { throw error }
                    self.sent.append(text)
                },
                list: { [weak self] in
                    guard let self else { return RoomList(rooms: [], invites: []) }
                    self.listCalls += 1
                    self.onList?()
                    if self.failList { throw URLError(.notConnectedToInternet) }
                    return RoomList(rooms: self.rooms, invites: self.invites)
                },
                limits: { [weak self] in
                    self?.blendProtocol == true ? RoomLimit(free: 4, deep: 8, blend: true) : nil
                },
                postPart: { [weak self] part in
                    self?.staged.append(part)
                    self?.onPart?()
                    return .init(part: part.part, total: part.total)
                },
                create: { [weak self] manifest in
                    self?.manifests.append(manifest)
                    self?.onCreate?()
                    guard let room = self?.created else { throw APIError(status: 409, code: "already_open", message: "") }
                    return room
                },
                invite: { _, _ in true },
                enter: { [weak self] id, value, _ in
                    guard let enter = self?.enter else { throw CancellationError() }
                    return try await enter(id, value)
                },
                access: { [weak self] id, change in
                    guard let access = self?.access else { throw CancellationError() }
                    return try await access(id, change)
                },
                remove: { [weak self] id, username, rev in
                    guard let remove = self?.remove else { throw CancellationError() }
                    return try await remove(id, username, rev)
                },
                after: { [weak self] ms, work in
                    guard let self else { return {} }
                    let timer = FakeTimer(ms: ms, work: work)
                    self.timers.append(timer)
                    return { timer.cancelled = true }
                },
                pause: { _ in await Task.yield() },
                fetchTracks: { [weak self] refs in
                    var out: [String: Track] = [:]
                    guard let self else { return out }
                    for ref in refs { if let track = self.tracks[ref] { out[ref] = track } }
                    self.cardRequests += 1
                    self.afterCards?()
                    return out
                },
                selectionAccess: { [weak self] in self?.visibility },
                selectionCards: { [weak self] known in
                    guard let self else { return [:] }
                    return self.tracks.filter { known[$0.key] != nil }
                },
                keepSocket: { [weak self] on in self?.keep.append(on) },
                connected: { [weak self] in self?.socketOn ?? false },
                say: { [weak self] text, actions in
                    self?.said.append(text)
                    self?.saidActions.append(actions)
                },
                session: { [weak self] in self?.session ?? 0 },
                blendAccess: { [weak self] in (self?.blendEnabled == true, self?.deep == true) })
            live = RoomLive(deps: deps, follower: follower)
        }

        func fire(_ ms: Int) {
            for timer in timers where timer.ms == ms && !timer.cancelled && !timer.fired {
                timer.fired = true
                timer.work()
            }
        }

        var liveTimers: [FakeTimer] { timers.filter { !$0.cancelled && !$0.fired } }

        var sentTypes: [String] { sent.compactMap { Self.object($0)?["type"] as? String } }

        /// Типы операций, ушедших в `room.op`.
        var sentOps: [String] {
            sent.compactMap { text in
                guard let obj = Self.object(text), obj["type"] as? String == "room.op" else { return nil }
                return (obj["op"] as? [String: Any])?["type"] as? String
            }
        }

        static func object(_ text: String) -> [String: Any]? {
            (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any]
        }
    }

    private func settle() async {
        for _ in 0 ..< 30 { await Task.yield() }
    }

    private func room(host: String = "host", leader: String? = nil, members: [String] = [], queue: [String] = ["sc:1", "sc:2"],
                      playing: Bool = false, rev: Int = 1) -> Room {
        var r = RoomCore.newRoom(id: "r1", host: RoomMember(username: host), queue: queue, serverNow: 1000)
        r.members += members.map { RoomMember(username: $0) }
        r.playing = playing
        r.rev = rev
        if let leader { r.leader = leader }
        return r
    }

    private func state(_ room: Room, pauseCheck: String? = nil) -> Data {
        var out = Data(#"{"type":"room.state","#.utf8)
        if let pauseCheck { out.append(Data(#""pause_check":"\#(pauseCheck)","#.utf8)) }
        out.append(Data(#""room":"#.utf8))
        out.append((try? JSONEncoder().encode(room)) ?? Data())
        out.append(Data("}".utf8))
        return out
    }

    private func event(_ json: String) -> Data { Data(json.utf8) }

    /// Стенд с уже открытой моей комнатой (она пришла из REST).
    private func joined(_ source: Room? = nil) async -> Rig {
        let rig = Rig()
        rig.rooms = [source ?? room()]
        await rig.live.load()
        await settle()
        return rig
    }

    private func blendRig(_ source: Room, username: String = "host", deep: Bool = true) async -> Rig {
        let rig = Rig()
        rig.me = username
        rig.rooms = [source]
        rig.blendProtocol = true
        rig.deep = deep
        for item in source.queue { rig.tracks[item.ref] = makeTrack(item.ref, "A", durationMs: 30000) }
        await rig.live.load()
        await settle()
        return rig
    }

    func testBlendProtocolHostOnlyNoOptimisticStart() async throws {
        var value = room(members: ["guest"], playing: true)
        let old = await joined(value)
        old.live.blend(.offer, in: value)
        let guest = await blendRig(value, username: "guest")
        guest.live.blend(.offer, in: value)
        let host = await blendRig(value, deep: false)
        host.live.blend(.offer, in: value)
        await settle()
        for rig in [old, guest, host] { XCTAssertTrue(rig.sentOps.isEmpty) }
        XCTAssertEqual(host.sent.first, RoomWire.join("r1", blend: true))
        host.deep = true
        host.live.blend(.offer, in: value)
        await settle()
        XCTAssertEqual(host.sentOps, ["blend.offer"])
        let request = try XCTUnwrap(Rig.object(host.sent.last ?? ""))
        let op = try XCTUnwrap(request["op"] as? [String: Any])
        XCTAssertEqual(op["a"] as? String, "q0")
        XCTAssertEqual(op["b"] as? String, "q1")
        XCTAssertEqual(op["duration_ms"] as? Int, 6000)
        XCTAssertEqual(op["a_end_ms"] as? Int, 30000)
        XCTAssertEqual(op.count, 8)
        XCTAssertNil(host.live.room?.blend)
        value.rev += 1
        value.blend = roomTestPlan(ready: ["host"])
        host.live.onState(value)
        host.live.blend(.start, in: value)
        value.rev += 1
        value.blend = roomTestPlan(ready: ["host", "guest"])
        host.live.onState(value)
        guest.live.onState(value)
        guest.live.blend(.start, in: value)
        guest.live.blend(.cancel, in: value)
        host.live.blend(.start, in: value)
        await settle()
        XCTAssertEqual(host.sentOps, ["blend.offer", "blend.start"])
        XCTAssertTrue(guest.sentOps.isEmpty)
        XCTAssertEqual(host.live.room?.blend?.stage, "preparing")
        host.deep = false
        host.live.blend(.cancel, in: value)
        await settle()
        XCTAssertEqual(host.sentOps.last, "blend.cancel")
    }

    func testBlendCommandCannotSurviveReloginAsSameUsername() async {
        let value = room(playing: true)
        let host = await blendRig(value)
        host.live.blend(.offer, in: value)
        host.session += 1
        await settle()
        XCTAssertTrue(host.sentOps.isEmpty)
        host.live.syncUsable()
        XCTAssertNil(host.live.room)
    }

    func testIncompatibleBlendDoesNotBegin() async {
        let value = room(playing: true)
        let host = await blendRig(value)
        host.live.blend(.offer, in: value)
        await settle()
        host.live.receive(event(#"{"type":"room.error","room":"r1","code":"incompatible"}"#))
        XCTAssertEqual(host.said.last, RoomLive.roomErrorText("bad_plan"))
        XCTAssertNil(host.live.room?.blend)
        XCTAssertEqual(host.live.room?.playing, true)
        host.blendEnabled = false
        host.live.blend(.offer, in: value)
        await settle()
        XCTAssertEqual(host.sentOps, ["blend.offer"])
    }

    func testFreeGuestRetriesLostReadyAndRejectsLateFailure() async {
        var value = room(members: ["guest"], playing: true)
        value.blend = roomTestPlan()
        let rig = await blendRig(value, username: "guest", deep: false)
        rig.sendError = URLError(.notConnectedToInternet)
        rig.live.reportBlend(value, ready: true)
        await settle()
        rig.sendError = nil
        rig.localNow += 2999
        rig.live.reportBlend(value, ready: true)
        await settle()
        XCTAssertTrue(rig.sentOps.isEmpty)
        rig.localNow += 1
        rig.live.reportBlend(value, ready: true)
        await settle()
        XCTAssertEqual(rig.sentOps, ["blend.ready"])
        value.rev += 1
        value.blend = roomTestPlan(ready: ["guest"])
        rig.live.onState(value)
        rig.localNow += 3000
        rig.live.reportBlend(value, ready: true)
        await settle()
        XCTAssertEqual(rig.sentOps.count, 1)
        rig.live.reportBlend(value, ready: false)
        await settle()
        XCTAssertEqual(rig.sentOps.count, 2)
        XCTAssertTrue(rig.sent.last?.contains(#""ready":false"#) == true)
    }

    func testLostRejectionRetriesEvenWhenFirstTrackIsStillOpening() async {
        var value = room(members: ["guest"], playing: true)
        value.blend = roomTestPlan()
        let rig = await blendRig(value, username: "guest", deep: false)
        rig.sendError = URLError(.timedOut)
        rig.live.reportBlend(value, ready: false)
        await settle()
        rig.sendError = nil
        rig.localNow += 3000
        rig.fire(3000)
        await settle()
        XCTAssertEqual(rig.sentOps, ["blend.ready"])
        XCTAssertTrue(rig.sent.last?.contains(#""ready":false"#) == true)
        value.rev += 1
        value.blend = roomTestPlan("unavailable")
        rig.live.onState(value)
        rig.localNow += 3000
        rig.fire(3000)
        await settle()
        XCTAssertEqual(rig.sentOps.count, 1)
    }

    func testFreeLeaderRetriesFinishWithoutOrdinaryNextUntilConfirmed() async {
        var value = room(leader: "guest", members: ["guest"], playing: true)
        value.blend = roomTestPlan("armed")
        let rig = await blendRig(value, username: "guest", deep: false)
        let host = await blendRig(value)
        rig.localNow += 30000
        host.localNow += 30000
        rig.fire(30000)
        host.fire(30000)
        await settle()
        XCTAssertEqual(rig.sentOps, ["blend.finish"])
        XCTAssertEqual(host.sentOps, [])
        rig.localNow += 3000
        rig.fire(3000)
        await settle()
        XCTAssertEqual(rig.sentOps, ["blend.finish", "blend.finish"])
        value.rev += 1
        value.pos = 1
        value.blend = nil
        rig.live.onState(value)
        rig.fire(3000)
        await settle()
        XCTAssertEqual(rig.sentOps.count, 2)
    }

    // MARK: вход и предсказание

    func testOpensMyRoomFromListAndJoinsBySocket() async {
        let rig = await joined()
        XCTAssertEqual(rig.live.room?.id, "r1")
        XCTAssertTrue(rig.live.loaded)
        XCTAssertEqual(rig.sentTypes, ["room.join"])
        XCTAssertEqual(rig.follower.followed.last?.id, "r1")
        XCTAssertEqual(rig.keep.last, true)
    }

    func testPredictionShownAtOnceAndSentWithClientRev() async {
        let rig = await joined()
        rig.live.op(.play(position: nil))
        XCTAssertEqual(rig.live.room?.playing, true)
        await settle()
        XCTAssertEqual(rig.sentOps, ["play"])
        let message = Rig.object(rig.sent.last ?? "")
        XCTAssertEqual(message?["client_rev"] as? Int, 1)
        XCTAssertEqual(message?["room"] as? String, "r1")
    }

    func testClearNeedsConfirmedRevisionAndWaitsForStateOnStale() async throws {
        let rig = await joined()
        let first = try XCTUnwrap(rig.live.room)
        rig.live.op(.queueAdd(ref: "sc:9"))
        XCTAssertFalse(rig.live.queueConfirmed)
        rig.live.op(.queueClear)
        await settle()
        XCTAssertEqual(rig.sentOps, ["queue.add"])
        let confirmed = try RoomCore.apply(first, by: "host", .queueAdd(ref: "sc:9"), serverNow: 1000).get()
        rig.live.receive(state(confirmed))
        XCTAssertTrue(rig.live.queueConfirmed)
        rig.live.op(.queueClear)
        await settle()
        XCTAssertEqual(rig.sentOps, ["queue.add", "queue.clear"])
        XCTAssertEqual(Rig.object(rig.sent.last ?? "")?["client_rev"] as? Int, confirmed.rev)
        XCTAssertEqual(rig.live.room?.queue, [])
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"stale"}"#))
        XCTAssertEqual(rig.follower.followed.last?.queue, [])
        let newer = try RoomCore.apply(confirmed, by: "host", .queueAdd(ref: "sc:10"), serverNow: 1000).get()
        rig.live.receive(state(newer))
        XCTAssertEqual(rig.live.room, newer)
        XCTAssertTrue(rig.live.queueConfirmed)
    }

    func testForeignRevisionCannotAcknowledgePauseBeforeOrAfterStale() async {
        for foreignFirst in [true, false] {
            let initial = room(playing: true, rev: 7)
            let rig = await joined(initial)
            let first = rig.follower.followed.count
            rig.live.transport(.pause)
            await settle()
            var foreign = initial
            foreign.rev = 8
            foreign.members.append(RoomMember(username: "ann"))
            if foreignFirst {
                rig.live.receive(state(foreign))
                XCTAssertTrue(rig.live.room?.isMember("ann") == true)
                XCTAssertFalse(rig.live.queueConfirmed)
            }
            rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"stale"}"#))
            rig.live.receive(state(initial))
            XCTAssertFalse(rig.follower.followed.dropFirst(first).contains(where: \.playing))
            rig.live.receive(state(foreign))
            XCTAssertTrue(rig.live.queueConfirmed)
            XCTAssertTrue(rig.live.effectivePlaying)
            XCTAssertEqual(rig.sentOps, ["pause"])
        }
    }

    func testForeignQueueEditKeepsHostPausedUntilActualPauseConfirmation() async {
        let rig = await joined(room(playing: true, rev: 7))
        rig.live.transport(.pause)
        var changed = room(queue: ["sc:1", "sc:2", "sc:3"], playing: true, rev: 8)
        rig.live.receive(state(changed))
        XCTAssertEqual(rig.live.room?.queue.count, 3)
        XCTAssertFalse(rig.live.effectivePlaying)
        changed.playing = false
        changed.rev = 9
        rig.live.receive(state(changed))
        XCTAssertTrue(rig.live.queueConfirmed)
        XCTAssertFalse(rig.live.effectivePlaying)
        rig.live.onConnected()
        await settle()
        XCTAssertTrue(rig.sent.compactMap { Rig.object($0)?["pause_check"] as? String }.isEmpty)
    }

    func testLostPauseSendKeepsFourPauseCommandsSilentUntilVerifiedOrExplicitPlay() async throws {
        for explicit in [false, true] {
            let initial = room(playing: true, rev: 7)
            let rig = await joined(initial)
            let first = rig.follower.followed.count
            rig.sendError = URLError(.networkConnectionLost)
            // Четыре источника SetPlaying(false), в том числе повторное уведомление после ошибки.
            rig.live.transport(.pause)
            await settle()
            rig.live.transport(.pause)
            rig.live.transport(.pause)
            rig.live.transport(.pause)
            await settle()
            XCTAssertFalse(rig.live.effectivePlaying)
            XCTAssertFalse(rig.live.queueConfirmed)
            XCTAssertEqual(rig.attempted.filter { Rig.object($0)?["type"] as? String == "room.op" }.count, 1)
            XCTAssertTrue(rig.sentOps.isEmpty)
            rig.sendError = nil
            rig.live.onConnected()
            await settle()
            let checks = rig.sent.compactMap { Rig.object($0)?["pause_check"] as? String }
            let check = try XCTUnwrap(checks.last)
            // Старый сервер на room.join выдаёт обычный снимок без pause_check.
            rig.live.receive(state(initial))
            await rig.live.load()
            XCTAssertFalse(rig.live.effectivePlaying)
            XCTAssertFalse(rig.follower.followed.dropFirst(first).contains(where: \.playing))
            if explicit {
                rig.live.transport(.play)
                rig.live.receive(state(room(playing: false, rev: 8), pauseCheck: check))
                await settle()
                XCTAssertEqual(rig.sentOps, ["play"])
            } else {
                rig.live.receive(state(initial, pauseCheck: check))
                XCTAssertTrue(rig.live.queueConfirmed)
            }
            XCTAssertTrue(rig.live.effectivePlaying)
        }
    }

    func testOnlyLatestPauseCheckCanReconcileAnEqualRevision() async throws {
        let initial = room(playing: true, rev: 7)
        let rig = await joined(initial)
        rig.live.transport(.pause)
        rig.fire(RoomLive.predictTTLMs)
        await settle()
        let first = try XCTUnwrap(rig.sent.compactMap { Rig.object($0)?["pause_check"] as? String }.last)
        XCTAssertNotNil(UUID(uuidString: first))
        rig.live.onConnected()
        await settle()
        let second = try XCTUnwrap(rig.sent.compactMap { Rig.object($0)?["pause_check"] as? String }.last)
        XCTAssertNotEqual(first, second)
        rig.live.receive(state(initial))
        rig.live.receive(state(initial, pauseCheck: first))
        rig.live.receive(state(room(playing: true, rev: 6), pauseCheck: second))
        XCTAssertFalse(rig.live.effectivePlaying)
        XCTAssertFalse(rig.live.queueConfirmed)
        rig.live.receive(state(initial, pauseCheck: second))
        XCTAssertTrue(rig.live.effectivePlaying)
        XCTAssertTrue(rig.live.queueConfirmed)
        XCTAssertEqual(rig.said.last, t("Сервер не подтвердил паузу. Комната продолжает играть."))
        rig.live.transport(.pause)
        rig.live.receive(state(initial, pauseCheck: second))
        XCTAssertFalse(rig.live.effectivePlaying)
    }

    func testLatePauseCheckCannotUndoManualPlayOrNewRoomSession() async throws {
        for leave in [true, false] {
            let initial = room(playing: true, rev: 7)
            let rig = await joined(initial)
            rig.live.transport(.pause)
            rig.fire(RoomLive.predictTTLMs)
            await settle()
            let check = try XCTUnwrap(rig.sent.compactMap { Rig.object($0)?["pause_check"] as? String }.last)
            if leave {
                rig.live.leave()
                rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"not_member"}"#))
                await rig.live.load()
            } else { rig.live.transport(.play) }
            rig.live.receive(state(room(playing: false, rev: 10), pauseCheck: check))
            XCTAssertTrue(rig.live.effectivePlaying)
        }
    }

    func testTimeoutAndStaleNeverResumeFromBeforeTheHostPause() async {
        let rig = await joined(room(playing: true))
        rig.live.transport(.pause)
        rig.fire(RoomLive.predictTTLMs)
        await settle()
        XCTAssertEqual(rig.sentOps, ["pause"])
        XCTAssertEqual(rig.sentTypes.last, "room.join")
        rig.live.receive(state(room(playing: true)))
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"stale"}"#))
        XCTAssertEqual(rig.follower.followed.last?.playing, false)
        rig.live.receive(state(room(playing: false, rev: 2)))
        XCTAssertEqual(rig.live.room?.playing, false)
        XCTAssertTrue(rig.live.queueConfirmed)
    }

    func testRevokedDJAndOldServerCannotSendSharedSpeed() async {
        let rig = Rig()
        rig.me = "ann"
        var r = room(members: ["ann"])
        r.djs = ["ann"]
        rig.rooms = [r]
        await rig.live.load()
        XCTAssertNil(rig.live.speedRestriction)
        r.djs = []
        r.rev += 1
        rig.live.receive(state(r))
        XCTAssertNotNil(rig.live.speedRestriction)
        rig.live.transport(.speed(1.25))
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("forbidden"))
        r.djs = ["ann"]
        r.speed = nil
        r.rev += 1
        rig.live.receive(state(r))
        rig.live.transport(.speed(1.25))
        await settle()
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("incompatible"))
        XCTAssertTrue(rig.sentOps.isEmpty)
    }

    func testPredictionRollsBackAfterTTL() async {
        let rig = await joined()
        rig.live.op(.play(position: nil))
        XCTAssertEqual(rig.live.room?.playing, true)
        rig.fire(RoomLive.predictTTLMs)
        XCTAssertEqual(rig.live.room?.playing, false)
        XCTAssertEqual(rig.follower.followed.last?.playing, false)
    }

    func testPredictionRollsBackOnServerError() async {
        let rig = await joined()
        rig.live.op(.play(position: nil))
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"forbidden"}"#))
        XCTAssertEqual(rig.live.room?.playing, false)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("forbidden"))
    }

    func testPredictionRollsBackWhenSendFails() async {
        let rig = await joined()
        rig.sendError = APIError(status: 0, code: "no_live", message: "")
        rig.live.op(.play(position: nil))
        await settle()
        XCTAssertEqual(rig.live.room?.playing, false)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("no_live"))
    }

    func testOperationWithoutRightsIsRefusedWithoutSending() async {
        let rig = Rig()
        rig.me = "ann"
        rig.rooms = [room(members: ["ann"])]
        await rig.live.load()
        await settle()
        let before = rig.sent.count
        rig.live.op(.play(position: nil))
        await settle()
        XCTAssertEqual(rig.sent.count, before)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("forbidden"))
        XCTAssertEqual(rig.live.room?.playing, false)
    }

    // MARK: чужие снимки

    func testForeignSnapshotKeepsUnconfirmedOperationOnTop() async throws {
        let rig = await joined()
        let base = try XCTUnwrap(rig.live.room)
        rig.live.op(.queueAdd(ref: "sc:9"))
        rig.live.op(.play(position: nil))
        XCTAssertEqual(rig.live.room?.queue.count, 3)
        XCTAssertEqual(rig.live.room?.playing, true)
        // сервер принял только первую операцию: rev вырос на 1, «play» ещё ждёт
        var snapshot = base
        snapshot.queue.append(RoomItem(ref: "sc:9", addedBy: "host"))
        snapshot.rev = 2
        rig.live.receive(state(snapshot))
        XCTAssertEqual(rig.live.room?.queue.count, 3)
        XCTAssertEqual(rig.live.room?.playing, true)
        // подтвердили и «play»: предсказания нет, остаётся правда сервера
        var confirmed = snapshot
        confirmed.playing = true
        confirmed.rev = 3
        rig.live.receive(state(confirmed))
        XCTAssertEqual(rig.live.room?.rev, 3)
        XCTAssertEqual(rig.live.room?.playing, true)
        rig.fire(RoomLive.predictTTLMs)
        XCTAssertEqual(rig.live.room?.playing, true)
    }

    func testForeignSnapshotWithoutOurOperationsReplacesRoom() async throws {
        let rig = await joined(room(members: ["ann"]))
        var snapshot = try XCTUnwrap(rig.live.room)
        snapshot.members.append(RoomMember(username: "bob"))
        snapshot.rev = 2
        rig.live.receive(state(snapshot))
        XCTAssertEqual(rig.live.room?.members.count, 3)
    }

    func testStaleSnapshotDoesNotTouchRoomOrPrediction() async throws {
        let rig = await joined()
        let base = try XCTUnwrap(rig.live.room)
        rig.live.op(.play(position: nil))
        var stale = base
        stale.queue = []
        rig.live.receive(state(stale)) // тот же rev — повтор, не новее
        XCTAssertEqual(rig.live.room?.queue.count, 2)
        XCTAssertEqual(rig.live.room?.playing, true)
    }

    func testSnapshotOfOtherRoomIsIgnored() async throws {
        let rig = await joined()
        var other = room()
        other.id = "zzz"
        other.rev = 9
        rig.live.receive(state(other))
        XCTAssertEqual(rig.live.room?.id, "r1")
    }

    // MARK: not_member, закрытие, выход из аккаунта

    func testNotMemberForgetsRoomAndStopsPlayer() async {
        let rig = await joined()
        let stops = rig.follower.stops
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"not_member"}"#))
        XCTAssertNil(rig.live.room)
        XCTAssertGreaterThan(rig.follower.stops, stops)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("not_member"))
    }

    func testClosedSnapshotStaysOnScreenAndStopsPlayerUntilDismissed() async throws {
        let rig = await joined()
        var closed = try XCTUnwrap(rig.live.room)
        closed.closed = true
        closed.rev = 2
        let stops = rig.follower.stops
        rig.live.receive(state(closed))
        XCTAssertEqual(rig.live.room?.closed, true)
        XCTAssertGreaterThan(rig.follower.stops, stops)
        rig.live.dismissClosed()
        XCTAssertNil(rig.live.room)
    }

    func testResyncNowReachesPlayerOnlyInsideOpenRoom() async throws {
        let rig = Rig()
        rig.live.resyncNow() // комнаты ещё нет
        XCTAssertEqual(rig.follower.resyncs, 0)
        let joinedRig = await joined()
        joinedRig.live.resyncNow()
        XCTAssertEqual(joinedRig.follower.resyncs, 1)
        var closed = try XCTUnwrap(joinedRig.live.room)
        closed.closed = true
        closed.rev = 2
        joinedRig.live.receive(state(closed))
        joinedRig.live.resyncNow() // закрытая комната — слушать нечего
        XCTAssertEqual(joinedRig.follower.resyncs, 1)
    }

    func testLostSignInForgetsRoom() async {
        let rig = await joined()
        rig.usable = false
        rig.live.syncUsable()
        XCTAssertNil(rig.live.room)
        XCTAssertEqual(rig.keep.last, false)
    }

    func testOtherAccountDoesNotInheritRoom() async {
        let rig = await joined()
        rig.me = "ann"
        rig.rooms = []
        await rig.live.load()
        XCTAssertNil(rig.live.room)
    }

    // MARK: вход по приглашению

    func testAcceptJoinsAndWaitsForSnapshot() async throws {
        let rig = Rig()
        rig.me = "ann"
        await rig.live.load() // как в приложении: экран сначала опрашивает комнаты
        await rig.live.accept("r1")
        XCTAssertEqual(rig.sentTypes, ["room.join"])
        XCTAssertNil(rig.live.room)
        rig.live.receive(state(room(members: ["ann"])))
        XCTAssertEqual(rig.live.room?.id, "r1")
        XCTAssertTrue(rig.liveTimers.allSatisfy { $0.ms != RoomLive.joinTTLMs }) // таймер входа снят
    }

    func testJoinTimeoutGivesUpAndIgnoresLateSnapshot() async {
        let rig = Rig()
        rig.me = "ann"
        await rig.live.load() // как в приложении: экран сначала опрашивает комнаты
        await rig.live.accept("r1")
        rig.fire(RoomLive.joinTTLMs)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("timeout"))
        rig.live.receive(state(room(members: ["ann"])))
        XCTAssertNil(rig.live.room)
    }

    func testJoinRefusedShowsReasonAndNoRoom() async {
        let rig = Rig()
        rig.me = "ann"
        await rig.live.load() // как в приложении: экран сначала опрашивает комнаты
        await rig.live.accept("r1")
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"full"}"#))
        XCTAssertNil(rig.live.room)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("full"))
    }

    func testAcceptRefusedWhileMyOwnRoomIsOpen() async {
        let rig = await joined()
        await rig.live.accept("other")
        XCTAssertEqual(rig.live.room?.id, "r1")
        XCTAssertEqual(rig.sentTypes, ["room.join"]) // второго join нет
    }

    func testInviteEventAddsCardAndDeclineHidesIt() async {
        let rig = Rig()
        rig.me = "ann"
        rig.live.receive(event(#"{"type":"room.invite","room_id":"r7","from":"host"}"#))
        XCTAssertEqual(rig.live.invites, [RoomInvite(roomId: "r7", from: "host")])
        rig.live.receive(event(#"{"type":"room.invite","room_id":"r7","from":"host"}"#))
        XCTAssertEqual(rig.live.invites.count, 1)
        rig.live.decline("r7")
        XCTAssertTrue(rig.live.invites.isEmpty)
        rig.invites = [RoomInvite(roomId: "r7", from: "host")]
        await rig.live.load()
        XCTAssertTrue(rig.live.invites.isEmpty) // отказанное не возвращается опросом
    }

    private func challenge(_ rig: Rig, code: String = "password_required") async throws -> RoomLive.Entry {
        rig.live.receive(event(#"{"type":"room.invite","room_id":"r1","from":"lisa"}"#))
        await rig.live.accept("r1")
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"\#(code)"}"#))
        return try XCTUnwrap(rig.live.entry)
    }

    func testPasswordRetryThenSubscribeWithoutPassword() async throws {
        let rig = Rig()
        let entry = try await challenge(rig)
        XCTAssertTrue(entry.needsPassword)
        rig.enter = { _, _ in throw APIError(status: 403, code: "wrong_password", message: "") }
        await rig.live.submitEntry(entry, password: "wrong")
        XCTAssertEqual(rig.live.entry?.message, RoomAccess.message("wrong_password"))
        XCTAssertEqual(rig.sent.count, 1)
        let result = room(host: "lisa", members: ["host"])
        rig.enter = { id, value in
            XCTAssertEqual(id, "r1")
            XCTAssertEqual(value, "  abc  ")
            return result
        }
        await rig.live.submitEntry(entry, password: "  abc  ")
        await settle()
        XCTAssertNil(rig.live.entry)
        XCTAssertEqual(rig.sent.count, 2)
        XCTAssertTrue(rig.sent.allSatisfy { $0.contains("room.join") && !$0.contains("password") && !$0.contains("abc") })
        rig.live.onState(result)
        XCTAssertEqual(rig.live.room?.id, "r1")
    }

    func testChatReturnWithDisconnectedSocketKeepsAcceptedMembership() async throws {
        let rig = Rig()
        rig.live.screenOpened()
        let entry = try await challenge(rig)
        let result = room(host: "lisa", members: ["host"])
        rig.enter = { [weak rig] _, _ in
            rig?.live.screenClosed()
            rig?.sendError = URLError(.networkConnectionLost)
            return result
        }
        await rig.live.submitEntry(entry, password: "test")
        await settle()
        XCTAssertEqual(rig.live.room?.id, "r1")
        XCTAssertTrue(rig.live.invites.isEmpty)
        XCTAssertNil(rig.live.entry)
        XCTAssertEqual(rig.keep.last, true)
        rig.sendError = nil
        rig.rooms = [result]
        rig.live.screenOpened()
        rig.live.onConnected()
        await settle()
        XCTAssertEqual(rig.sentTypes.filter { $0 == "room.join" }.count, 2)
        XCTAssertTrue(rig.sent.allSatisfy { !$0.contains("password") && !$0.contains("test") })
        XCTAssertEqual(rig.live.room?.id, "r1")
    }

    func testChatReturnPreservesPendingChallengeOnlyWhileInviteLives() async throws {
        let rig = Rig()
        rig.live.screenOpened()
        let entry = try await challenge(rig)
        rig.live.screenClosed()
        rig.invites = [entry.invite]
        rig.live.screenOpened()
        await rig.live.load()
        XCTAssertEqual(rig.live.entry, entry)
        rig.invites = []
        await rig.live.load()
        XCTAssertNil(rig.live.entry)
        await rig.live.submitEntry(entry, password: "test")
        XCTAssertEqual(rig.sentTypes, ["room.join"])
    }

    func testPausedRetryCancelAndLateSubmit() async throws {
        let rig = Rig()
        let entry = try await challenge(rig, code: "entry_paused")
        XCTAssertFalse(entry.needsPassword)
        await rig.live.submitEntry(entry, password: "")
        XCTAssertEqual(rig.sent.count, 2)
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"password_required"}"#))
        let retry = try XCTUnwrap(rig.live.entry)
        rig.live.cancelEntry(retry)
        XCTAssertEqual(rig.live.invites, [entry.invite])
        await rig.live.submitEntry(retry, password: "test")
        XCTAssertNil(rig.live.entry)
        XCTAssertEqual(rig.sent.count, 2)
    }

    func testPasswordResponseAfterAccountSwitch() async throws {
        let rig = Rig()
        let entry = try await challenge(rig)
        let result = room()
        rig.enter = { [weak rig] _, _ in
            rig?.me = "other"
            rig?.live.syncUsable()
            return result
        }
        await rig.live.submitEntry(entry, password: "test")
        XCTAssertNil(rig.live.entry)
        XCTAssertNil(rig.live.room)
        XCTAssertEqual(rig.sent.count, 1)
    }

    func testAccessIgnoresLateHostReply() async throws {
        let rig = Rig()
        rig.rooms = [room()]
        await rig.live.load()
        rig.access = { [weak rig] _, _ in
            rig?.me = "other"
            return RoomAccess(version: 1, paused: true, passwordRequired: false)
        }
        do {
            _ = try await rig.live.hostAccess("r1", account: "host", change: .pause(0, true))
            XCTFail()
        } catch is CancellationError {}
    }

    func testMemberRemovalRequiresHostAndCurrentCapability() async throws {
        let rig = await joined(room(members: ["ann"]))
        XCTAssertNil(rig.live.removalTarget("ann"))
        for supported: Bool? in [nil, false, true] {
            rig.access = { _, _ in .init(version: 1, paused: false, passwordRequired: false, canRemove: supported) }
            _ = try await rig.live.hostAccess("r1", account: "host", change: nil)
            XCTAssertEqual(rig.live.removalTarget("ann") != nil, supported == true)
            XCTAssertNil(rig.live.removalTarget("host"))
            XCTAssertNil(rig.live.removalTarget("missing"))
        }
        rig.me = "ann"
        XCTAssertNil(rig.live.removalTarget("host"))
        rig.live.syncUsable()
        XCTAssertFalse(rig.live.canRemoveMembers)
        await rig.live.load()
        do {
            _ = try await rig.live.hostAccess("r1", account: "ann", change: nil)
            XCTFail()
        } catch is CancellationError {}
        XCTAssertNil(rig.live.removalTarget("host"))
    }

    func testBlockOfRoomMemberInvalidatesInvitationFromThirdPerson() async throws {
        let rig = Rig()
        let entry = try await challenge(rig)
        XCTAssertEqual(entry.invite.from, "lisa")
        rig.live.clearPeer("bob")
        XCTAssertNil(rig.live.entry)
        XCTAssertTrue(rig.live.invites.isEmpty)
        await rig.live.submitEntry(entry, password: "test")
        XCTAssertEqual(rig.sentTypes, ["room.join"])
        rig.live.receive(event(#"{"type":"room.invite","room_id":"r1","from":"lisa"}"#))
        await settle()
        XCTAssertNil(rig.live.entry)
        XCTAssertTrue(rig.live.invites.isEmpty)
        rig.invites = [RoomInvite(roomId: "r7", from: "sam")]
        await rig.live.load()
        XCTAssertEqual(rig.live.invites, rig.invites)
    }

    func testSocialRefreshWithoutSocketRestoresHostAndStopsDepartedGuest() async throws {
        let initial = room(leader: "ann", members: ["ann", "sam"], playing: true, rev: 7)
        let host = await joined(initial)
        let guest = Rig()
        guest.me = "ann"
        guest.rooms = [initial]
        await guest.live.load()
        await settle()
        let updated = try RoomCore.apply(initial, by: "ann", .leave, serverNow: 1000).get()
        host.rooms = [updated]
        guest.rooms = []
        host.live.clearPeer("ann")
        guest.live.clearPeer("sam")
        await host.live.load()
        await guest.live.load()
        XCTAssertEqual(host.live.room?.leader, "host")
        XCTAssertFalse(try XCTUnwrap(host.live.room).isMember("ann"))
        XCTAssertNil(guest.live.room)
        XCTAssertFalse(guest.live.effectivePlaying)
        guest.live.receive(state(initial))
        XCTAssertNil(guest.live.room)
    }

    func testHostRemovesLeaderAndGuestStopsOnNewSnapshot() async throws {
        var initial = room(leader: "ann", members: ["ann", "sam"], playing: true, rev: 7)
        initial.djs = ["ann", "sam"]
        let updated = try RoomCore.apply(initial, by: "ann", .leave, serverNow: 1000).get()
        let rig = await joined(initial)
        rig.access = { _, _ in .init(version: 4, paused: false, passwordRequired: false, canRemove: true) }
        _ = try await rig.live.hostAccess("r1", account: "host", change: nil)
        let target = try XCTUnwrap(rig.live.removalTarget("ann"))
        var requests = 0
        rig.remove = { [weak rig] id, name, rev in
            requests += 1
            XCTAssertEqual(id, "r1")
            XCTAssertEqual(name, "ann")
            XCTAssertEqual(rev, 7)
            XCTAssertTrue(rig?.live.room?.isMember("ann") == true)
            XCTAssertNil(rig?.live.removalTarget("ann"))
            return updated
        }
        await rig.live.removeMember(target)
        XCTAssertEqual(requests, 1)
        XCTAssertEqual(rig.live.room?.leader, "host")
        XCTAssertEqual(rig.live.room?.djs, ["sam"])
        XCTAssertFalse(try XCTUnwrap(rig.live.room).isMember("ann"))
        let guest = Rig()
        guest.me = "ann"
        guest.rooms = [initial]
        await guest.live.load()
        let before = guest.follower.stops
        guest.live.receive(state(updated))
        XCTAssertNil(guest.live.room)
        XCTAssertFalse(guest.live.effectivePlaying)
        XCTAssertEqual(guest.follower.stops, before + 1)
        guest.live.receive(state(initial))
        guest.rooms = [updated]
        guest.live.onConnected()
        await settle()
        XCTAssertNil(guest.live.room)
        XCTAssertEqual(guest.follower.stops, before + 1)
    }

    func testMemberRemovalStaleConfirmationFailuresAndLateResponse() async throws {
        let initial = room(members: ["ann"], rev: 3)
        let rig = await joined(initial)
        rig.access = { _, _ in .init(version: 4, paused: false, passwordRequired: false, canRemove: true) }
        _ = try await rig.live.hostAccess("r1", account: "host", change: nil)
        let first = try XCTUnwrap(rig.live.removalTarget("ann"))
        rig.remove = { _, _, _ in XCTFail(); throw CancellationError() }
        rig.live.receive(state(room(members: ["ann"], rev: 4)))
        await rig.live.removeMember(first)
        let target = try XCTUnwrap(rig.live.removalTarget("ann"))
        for code in ["stale", "not_member"] {
            let before = rig.sent.count
            rig.remove = { _, _, _ in throw APIError(status: 409, code: code, message: "") }
            await rig.live.removeMember(target)
            await settle()
            XCTAssertGreaterThan(rig.sent.count, before)
            XCTAssertEqual(rig.sentTypes.last, "room.join")
            XCTAssertTrue(rig.live.room?.isMember("ann") == true)
            XCTAssertNil(rig.live.removing)
        }
        let newer = room(members: ["ann"], rev: 6)
        let removed = room(rev: 5)
        rig.remove = { [weak rig] _, _, _ in
            rig?.live.onState(newer)
            return removed
        }
        await rig.live.removeMember(target)
        XCTAssertEqual(rig.live.room, newer)
        let later = try XCTUnwrap(rig.live.removalTarget("ann"))
        let last = room(rev: 7)
        rig.remove = { [weak rig] _, _, _ in
            rig?.me = "other"
            rig?.live.syncUsable()
            return last
        }
        await rig.live.removeMember(later)
        XCTAssertNil(rig.live.room)
        XCTAssertFalse(rig.live.canRemoveMembers)
    }

    func testMemberRemovalPostAndAccessVersion() async throws {
        let reply = try JSONEncoder().encode(room(rev: 8))
        let client = APIClient(base: URL(string: "https://example.invalid/api")!) { request in
            if request.url?.path == "/api/rooms/r1/access" {
                return (Data(#"{"version":7,"paused":false,"password_required":false,"can_remove":true}"#.utf8), 200)
            }
            XCTAssertEqual(request.url?.path, "/api/rooms/r1/remove")
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(String(decoding: request.httpBody ?? Data(), as: UTF8.self), #"{"rev":7,"username":"ann"}"#)
            return (reply, 200)
        }
        let access = try await client.roomAccess("r1", change: nil)
        XCTAssertEqual(access.canRemove, true)
        let updated = try await client.removeRoomMember("r1", username: "ann", rev: 7)
        XCTAssertEqual(updated.rev, 8)
    }

    func testEntryPostAndLegacyAccess() async throws {
        let reply = try JSONEncoder().encode(room())
        let client = APIClient(base: URL(string: "https://example.invalid/api")!) { request in
            if request.url?.path == "/api/rooms/r1/access" { return (Data(), 404) }
            XCTAssertEqual(request.url?.absoluteString, "https://example.invalid/api/rooms/r1/enter")
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(String(decoding: request.httpBody ?? Data(), as: UTF8.self),
                           #"{"password":" a ","transport_version":2}"#)
            return (reply, 200)
        }
        do {
            _ = try await client.roomAccess("r1", change: nil)
            XCTFail()
        } catch let error as APIError {
            XCTAssertEqual(error.status, 404)
        }
        let entered = try await client.enterRoom("r1", password: " a ")
        XCTAssertEqual(entered.id, "r1")
    }

    func testAccessErrorsDoNotConsumeInvite() async throws {
        let rig = Rig()
        let entry = try await challenge(rig)
        for code in ["too_many", "full", "incompatible", "entry_paused"] {
            rig.enter = { _, _ in throw APIError(status: 409, code: code, message: "ignored") }
            await rig.live.submitEntry(entry, password: "test")
            XCTAssertEqual(rig.live.entry?.message, RoomAccess.message(code))
            XCTAssertEqual(rig.live.entry?.needsPassword, code != "entry_paused")
            XCTAssertEqual(rig.sent.count, 1)
        }
        rig.live.cancelEntry(entry)
        XCTAssertEqual(rig.live.invites, [entry.invite])
    }

    func testWrongRoomResponseCannotSubscribe() async throws {
        let rig = Rig()
        let entry = try await challenge(rig)
        var result = room()
        result.id = "different"
        rig.enter = { _, _ in result }
        await rig.live.submitEntry(entry, password: "test")
        XCTAssertEqual(rig.sent.count, 1)
        XCTAssertNil(rig.live.room)
    }

    func testAccessPayloads() async throws {
        let client = APIClient(base: URL(string: "https://example.invalid/api")!) { request in
            XCTAssertEqual(request.url?.path, "/api/rooms/r1/access")
            XCTAssertEqual(request.httpMethod, "GET")
            XCTAssertNil(request.httpBody)
            return (Data(#"{"version":7,"paused":false,"password_required":true}"#.utf8), 200)
        }
        let result = try await client.roomAccess("r1", change: nil)
        XCTAssertTrue(result.passwordRequired)
        XCTAssertNil(result.canRemove)
        func encoded(_ change: RoomAccess.Change) throws -> String {
            String(decoding: try APIClient.encoder.encode(change), as: UTF8.self)
        }
        XCTAssertEqual(try encoded(.pause(result.version, true)), #"{"paused":true,"version":7}"#)
        XCTAssertEqual(try encoded(.removePassword(8)), #"{"password":null,"version":8}"#)
        XCTAssertEqual(try encoded(.password(9, " a ")), #"{"password":" a ","version":9}"#)
        XCTAssertFalse(RoomAccess.valid("   "))
        XCTAssertFalse(RoomAccess.valid(String(repeating: "а", count: 129)))
        XCTAssertTrue(RoomAccess.valid(String(repeating: "а", count: 128)))
    }

    // MARK: выход

    func testLeaveIsRepeatedAfterReconnectUntilConfirmed() async throws {
        let rig = await joined(room(members: ["ann"]))
        rig.live.leave()
        await settle()
        XCTAssertNil(rig.live.room)
        XCTAssertEqual(rig.sentTypes.filter { $0 == "room.leave" }.count, 1)
        // связь оборвалась и вернулась, а выход не подтверждён — шлём ещё раз
        rig.live.onConnected()
        await settle()
        XCTAssertEqual(rig.sentTypes.filter { $0 == "room.leave" }.count, 2)
        // сервер прислал снимок без меня — выход подтверждён
        var after = room(members: ["ann"])
        after.members.removeAll { $0.username == "host" }
        after.rev = 2
        rig.live.receive(state(after))
        rig.rooms = []
        rig.live.onConnected()
        await settle()
        XCTAssertEqual(rig.sentTypes.filter { $0 == "room.leave" }.count, 2)
        XCTAssertNil(rig.live.room)
    }

    func testLeaveConfirmedByNotMemberError() async {
        let rig = await joined()
        rig.live.leave()
        await settle()
        rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"not_member"}"#))
        rig.rooms = []
        rig.live.onConnected()
        await settle()
        XCTAssertEqual(rig.sentTypes.filter { $0 == "room.leave" }.count, 1)
    }

    func testStateOfRoomWeAreLeavingDoesNotBringItBack() async {
        let rig = await joined()
        rig.live.leave()
        await settle()
        var late = room()
        late.rev = 5
        rig.live.receive(state(late)) // опоздавший снимок, где я ещё участник
        XCTAssertNil(rig.live.room)
    }

    // MARK: автопереход

    func testHostTransportAfterDelegationSendsVisibleRevisionForEachClick() async {
        let rig = await joined(room(leader: "ann", members: ["ann"], playing: true))
        rig.live.transport(.toggle)
        rig.live.transport(.toggle)
        rig.live.transport(.speed(1.25)) // надо дождаться подтверждения
        await settle()
        XCTAssertEqual(rig.sentOps, ["pause", "play"])
        XCTAssertEqual(rig.sent.compactMap { Rig.object($0)?["client_rev"] as? Int }, [1, 2])
        rig.live.receive(state(room(leader: "ann", members: ["ann"], playing: true, rev: 3)))
        rig.live.transport(.speed(1.25))
        await settle()
        XCTAssertEqual(rig.sentOps, ["pause", "play", "speed.set"])
        XCTAssertEqual(rig.live.room?.sharedSpeed, 1.25)
    }

    func testGuestPausePersistsAcrossHostCommandsAndReconnectUntilReturn() async {
        let rig = Rig()
        rig.me = "ann"
        var r = room(leader: "ann", members: ["ann"], playing: true)
        rig.rooms = [r]
        await rig.live.load()
        rig.live.transport(.pause)
        rig.live.transport(.speed(1.25))
        rig.live.onConnected()
        for playing in [false, true] {
            r.rev += 1
            r.playing = playing
            rig.live.receive(state(r))
            XCTAssertTrue(rig.live.localPaused)
            XCTAssertFalse(rig.live.effectivePlaying)
        }
        rig.live.transport(.play)
        await settle()
        XCTAssertTrue(rig.live.effectivePlaying)
        XCTAssertEqual(rig.follower.localPauses, 1)
        XCTAssertEqual(rig.follower.resyncs, 1)
        XCTAssertEqual(rig.sentOps, [])
        rig.live.transport(.pause)
        rig.live.leave()
        XCTAssertFalse(rig.live.localPaused)
    }

    func testAdvanceRequiresConfirmedPlayAndAccountsForSpeedAndFutureStart() async throws {
        let rig = Rig()
        rig.tracks = ["sc:1": makeTrack("sc:1", "A", durationMs: 12_501)]
        var r = room()
        r.speed = 1.25
        rig.rooms = [r]
        await rig.live.load()
        rig.live.transport(.play)
        await settle()
        XCTAssertEqual(rig.liveTimers.map(\.ms), [RoomLive.predictTTLMs])
        r.rev += 1
        r.playing = true
        r.anchor.serverTs = 2000
        rig.live.receive(state(r))
        await settle()
        XCTAssertEqual(rig.liveTimers.map(\.ms), [11_001])
        let old = try XCTUnwrap(rig.liveTimers.first)
        rig.live.transport(.pause)
        old.work()
        await settle()
        XCTAssertEqual(rig.sentOps, ["play", "pause"])
    }

    func testOnlyLeaderAdvancesWhenTrackEnds() async {
        let rig = Rig()
        rig.tracks = ["sc:1": makeTrack("sc:1", "A", durationMs: 200_000), "sc:2": makeTrack("sc:2", "B")]
        rig.localNow = 191_000
        rig.rooms = [room(playing: true)] // якорь: 1000 мс, позиция 0 — к 191 000 играет 190 с из 200 с
        await rig.live.load()
        await settle()
        let waits = rig.liveTimers.map(\.ms).filter { $0 != RoomLive.predictTTLMs }
        XCTAssertEqual(waits, [10_000])
        rig.fire(10_000)
        await settle()
        XCTAssertEqual(rig.sentOps, ["next"])
        XCTAssertEqual(rig.live.room?.pos, 1)
    }

    func testListenerNeverAdvances() async {
        let rig = Rig()
        rig.me = "ann"
        rig.tracks = ["sc:1": makeTrack("sc:1", "A", durationMs: 200_000)]
        rig.localNow = 191_000
        rig.rooms = [room(members: ["ann"], playing: true)]
        await rig.live.load()
        await settle()
        XCTAssertTrue(rig.liveTimers.isEmpty)
        XCTAssertEqual(rig.sentOps, [])
    }

    func testAdvanceIsSentOncePerSnapshot() async {
        let rig = Rig()
        rig.tracks = ["sc:1": makeTrack("sc:1", "A", durationMs: 200_000)]
        rig.localNow = 191_000
        rig.rooms = [room(playing: true)]
        await rig.live.load()
        await settle()
        rig.fire(10_000)
        await settle()
        rig.fire(RoomLive.predictTTLMs) // сервер молчит — откат на тот же снимок
        await settle()
        XCTAssertEqual(rig.live.room?.pos, 0)
        XCTAssertTrue(rig.liveTimers.isEmpty, "на тот же rev и трек второй `next` не планируем")
        XCTAssertEqual(rig.sentOps, ["next"])
    }

    func testLastTrackDoesNotScheduleAdvance() async {
        let rig = Rig()
        rig.tracks = ["sc:1": makeTrack("sc:1", "A", durationMs: 200_000)]
        rig.localNow = 191_000
        rig.rooms = [room(queue: ["sc:1"], playing: true)]
        await rig.live.load()
        await settle()
        XCTAssertTrue(rig.liveTimers.isEmpty)
    }

    // MARK: предложения, часы, прочее

    private func selectionRig() async -> (Rig, Room) {
        let rig = Rig()
        let before = room(host: "other", members: ["host"],
                          queue: ["sc:1", "sc:2", "sc:1", "sc:3", "local:private", "sc:4"], rev: 7)
        for ref in before.queue.map(\.ref) { rig.tracks[ref] = makeTrack(ref, "A") }
        rig.tracks["sc:2"]?.available = false
        rig.rooms = [before]
        await rig.live.load()
        await settle()
        var final = before
        final.rev += 1
        final.queue.swapAt(0, 3)
        final.queue[5].entryID = "unseen"
        return (rig, final)
    }

    func testSongsOnlyAfterConfirmedExitWithLocalRecheckAndNoSecondSave() async throws {
        var (rig, final) = await selectionRig()
        let n = rig.cardRequests
        rig.live.leave()
        XCTAssertNil(rig.live.roomSongs)
        rig.live.receive(state(final))
        XCTAssertNil(rig.live.roomSongs)
        final.members.removeLast()
        var old = final
        old.rev -= 1
        rig.live.receive(state(old))
        XCTAssertNil(rig.live.roomSongs)
        rig.live.receive(state(final))
        let first = try XCTUnwrap(rig.live.roomSongs)
        XCTAssertEqual(first.songs.map(\.ref), ["sc:3", "sc:1"])
        XCTAssertFalse(first.changed)
        var creations = [[String]]()
        func create(_ tracks: [Track]) -> Bool {
            creations.append(tracks.map(\.ref))
            return true
        }
        rig.tracks["sc:3"]?.available = false
        rig.tracks["sc:1"]?.title = "Новое название"
        rig.live.saveSongs(first.id, save: create)
        let reviewed = try XCTUnwrap(rig.live.roomSongs)
        XCTAssertTrue(reviewed.changed)
        XCTAssertEqual(reviewed.songs.map(\.title), ["Новое название"])
        rig.live.dismissSongs(first.id)
        rig.live.saveSongs(first.id, save: create)
        XCTAssertTrue(creations.isEmpty)
        rig.live.saveSongs(reviewed.id) { _ in false }
        XCTAssertEqual(rig.live.roomSongs?.id, reviewed.id)
        rig.live.saveSongs(reviewed.id, save: create)
        rig.live.saveSongs(reviewed.id, save: create)
        XCTAssertNil(rig.live.roomSongs)
        XCTAssertEqual(creations, [["sc:1"]])
        XCTAssertEqual(rig.cardRequests, n)
    }

    func testClosedSongsRejectPrivateSessionReturnAccountSwitchAndLostAccess() async throws {
        for issue in 0...7 {
            var (rig, final) = await selectionRig()
            final.closed = true
            rig.live.receive(state(final))
            let preview = try XCTUnwrap(rig.live.roomSongs)
            switch issue {
            case 0: rig.visibility?.privacy += 2
            case 1: rig.visibility = nil
            case 2: rig.visibility?.session += 1
            case 3: rig.visibility?.visibility += 2
            case 4: rig.visibility?.offline += 2
            case 5: rig.me = "someone"
            case 6: rig.usable = false
            default: rig.visibility?.server += 2
            }
            XCTAssertNil(rig.live.roomSongs)
            rig.live.saveSongs(preview.id) { _ in XCTFail("Unexpected save \(issue)"); return false }
        }
    }

    func testSongsNeverOfferedOnRemovalOldReplyOrUnconfirmedExit() async {
        for issue in 0...5 {
            var (rig, final) = await selectionRig()
            final.members.removeLast()
            switch issue {
            case 0: break
            case 1: rig.live.leave(); final.rev -= 1
            case 2: rig.live.leave(); await rig.live.accept("other")
            case 3: rig.live.leave(); rig.visibility?.privacy += 2
            case 4: rig.live.leave(); rig.live.receive(event(#"{"type":"room.error","room":"r1","code":"not_member"}"#))
            default: rig.live.leave(); final.queue[0].ref = "sc:1"; final.queue = [final.queue[0]]
            }
            rig.live.receive(state(final))
            XCTAssertNil(rig.live.roomSongs, "\(issue)")
        }
    }

    func testSongsRequireTwoKnownVisiblePreferences() {
        let allowed = ["friends", "everyone"]
        for key in allowed {
            for other in allowed { XCTAssertTrue(RoomSelection.visible(room: key, playing: other)) }
            for other in ["", "unknown", "nobody", "false", "private"] {
                XCTAssertFalse(RoomSelection.visible(room: key, playing: other))
                XCTAssertFalse(RoomSelection.visible(room: other, playing: key))
            }
        }
    }

    func testOldCardsCannotFillNewRoomAfterLeave() async {
        let rig = Rig()
        rig.tracks["sc:1"] = makeTrack("sc:1", "A")
        rig.rooms = [room()]
        rig.afterCards = { [weak rig] in rig?.live.leave() }
        await rig.live.load()
        await settle()
        XCTAssertTrue(rig.live.tracks.isEmpty)
        XCTAssertNil(rig.live.roomSongs)
    }

    func testChoiceWireIsRevisionBoundWithoutLocalMetadata() throws {
        for (op, expected) in [
            (RoomOp.queueVote(entryID: "q2", on: true), #"{"entry_id":"q2","on":true,"type":"queue.vote"}"#),
            (.queueReady(entryID: "q1", ready: true), #"{"entry_id":"q1","ready":true,"type":"queue.ready"}"#),
            (.queueReady(entryID: "q1", ready: false), #"{"entry_id":"q1","ready":false,"type":"queue.ready"}"#),
            (.queueReady(entryID: "q1", ready: nil), #"{"entry_id":"q1","ready":null,"type":"queue.ready"}"#),
            (.queueEditorSet(username: "guest", on: false), #"{"on":false,"type":"queue.editor.set","username":"guest"}"#)
        ] {
            XCTAssertEqual(RoomWire.opMessage(room: "r1", op: op, clientRev: 11),
                           #"{"client_rev":11,"op":\#(expected),"room":"r1","type":"room.op"}"#)
        }
        let fields = #"{"username":"guest","queue_editor":false,"vote_entry":"q1","next_ready":false}"#
        let member = try JSONDecoder().decode(RoomMember.self, from: event(fields))
        XCTAssertEqual(member, RoomMember(username: "guest", queueEditor: false, voteEntry: "q1", nextReady: false))
        XCTAssertEqual(try JSONDecoder().decode(RoomMember.self, from: event(#"{"username":"guest"}"#)).queueEditor, nil)
    }

    func testRoomAnswerDoesNotChangePlayingOrAcceptAnotherPersonAsLocal() async {
        var source = room(host: "ann", members: ["host"], playing: true, rev: 23)
        source.members[0].queueEditor = false
        source.members[1].queueEditor = false
        let rig = await joined(source)
        let op = RoomOp.queueReady(entryID: "q1", ready: false)
        rig.live.op(op)
        rig.live.op(.queueVote(entryID: "q1", on: true))
        await settle()
        XCTAssertTrue(rig.sent.contains(RoomWire.opMessage(room: "r1", op: op, clientRev: 23)))
        XCTAssertEqual(rig.live.room?.members[1].nextReady, false)
        XCTAssertNil(rig.live.room?.members[1].voteEntry)
        XCTAssertEqual(rig.live.room?.playing, true)
        source.rev = 24
        source.members[0].nextReady = true
        rig.live.receive(state(source))
        XCTAssertNil(rig.live.room?.members[1].nextReady)
        XCTAssertEqual(rig.live.room?.members[0].nextReady, true)
        XCTAssertTrue(rig.live.queueConfirmed)
        rig.live.receive(state(source))
        XCTAssertEqual(rig.live.room, source)
    }

    func testQueuePermissionRevocationInvalidatesMenuAndSuggestions() async throws {
        var source = room(host: "ann", members: ["host"], rev: 11)
        source.members[0].queueEditor = false
        source.members[1].queueEditor = true
        let rig = await joined(source)
        let track = makeTrack("sc:5", "A")
        let old = try XCTUnwrap(rig.live.trackAction(track))
        XCTAssertTrue(old.edit)
        let offer = event(#"{"type":"room.suggested","room":"r1","by":"ann","ref":"sc:5"}"#)
        rig.live.receive(offer)
        let suggestion = try XCTUnwrap(rig.live.suggestions.first)
        XCTAssertNil(rig.live.trackAction(makeTrack("local:secret", "A")))
        source.members[1].queueEditor = false
        source.rev += 1
        rig.live.receive(state(source))
        rig.live.receive(offer)
        XCTAssertTrue(rig.live.suggestions.isEmpty)
        rig.live.resolveSuggestion(suggestion, toQueue: true)
        XCTAssertFalse(rig.live.submitTrack(track, using: old))
        rig.live.op(.queueAdd(ref: track.ref))
        XCTAssertEqual(rig.live.room, source)
        let action = try XCTUnwrap(rig.live.trackAction(track))
        XCTAssertFalse(action.edit)
        XCTAssertTrue(rig.live.submitTrack(track, using: action))
        await rig.live.suggest("file:///test")
        await settle()
        XCTAssertEqual(rig.sent.filter { $0.contains("room.suggest") }, [RoomWire.suggest("r1", ref: "sc:5")])
        XCTAssertFalse(rig.sent.contains { $0.contains("queue.add") })
        rig.me = "other"
        XCTAssertFalse(rig.live.submitTrack(track, using: action))
        XCTAssertNil(rig.live.trackAction(track))
    }

    func testSuggestionsAreDedupedAndLimitedToMyRoom() async {
        let rig = await joined()
        let json = #"{"type":"room.suggested","room":"r1","by":"ann","ref":"sc:5"}"#
        rig.live.receive(event(json))
        rig.live.receive(event(json))
        rig.live.receive(event(#"{"type":"room.suggested","room":"zzz","by":"ann","ref":"sc:6"}"#))
        XCTAssertEqual(rig.live.suggestions, [RoomSuggestion(by: "ann", ref: "sc:5")])
        rig.live.resolveSuggestion(RoomSuggestion(by: "ann", ref: "sc:5"), toQueue: true)
        XCTAssertTrue(rig.live.suggestions.isEmpty)
        XCTAssertEqual(rig.live.room?.queue.last?.ref, "sc:5")
    }

    func testPongsGiveServerClock() async {
        let rig = Rig()
        rig.localNow = 1100 // пинг ушёл в 1000, ответ пришёл в 1100: сервер ответил посередине, на 1050
        rig.live.receive(event(#"{"type":"pong","t0":1000,"server_ts":6050}"#))
        XCTAssertEqual(rig.live.clock, ClockEstimate(offset: 5000, rtt: 100))
        XCTAssertEqual(rig.live.now(), 6100)
    }

    func testCreateOpensRoomAndReportsRefusal() async {
        let rig = Rig()
        let refused = await rig.live.create()
        XCTAssertFalse(refused)
        XCTAssertEqual(rig.said.last, RoomLive.roomErrorText("already_open"))
        rig.created = room()
        let made = await rig.live.create()
        XCTAssertTrue(made)
        await settle()
        XCTAssertEqual(rig.live.room?.id, "r1")
        XCTAssertEqual(rig.sentTypes, ["room.join"])
    }

    func testClosedRetryDoesNotJoinAndNextCreationUsesFreshID() async {
        let rig = Rig()
        var closed = room()
        closed.closed = true
        closed.members = []
        rig.created = closed
        let sent = RoomSeed(nil, playing: false, generation: 0, mode: .empty)
        var retry: RoomSeed? = sent
        let first = await rig.live.create(seed: sent, onClosed: { retry = nil })
        await settle()
        XCTAssertFalse(first)
        XCTAssertNil(retry)
        XCTAssertNil(rig.live.room)
        XCTAssertFalse(rig.live.busy)
        XCTAssertTrue(rig.sentTypes.isEmpty)
        XCTAssertEqual(rig.said.last, t("Комната закрыта"))
        rig.created = room()
        let second = await rig.live.create()
        await settle()
        XCTAssertTrue(second)
        XCTAssertNotEqual(rig.manifests.first?.requestID, rig.manifests.last?.requestID)
        XCTAssertEqual(rig.sentTypes, ["room.join"])
    }

    func testListAndCreateCannotJoinAfterABAOrLeave() async {
        for list in [true, false] {
            for change in ["account", "selection", "leave"] {
                let rig = Rig()
                rig.rooms = [room()]
                rig.created = room()
                let invalidate = { @MainActor [weak rig] in
                    guard let rig else { return }
                    switch change {
                    case "account":
                        rig.me = "other"
                        rig.live.syncUsable()
                        rig.me = "host"
                        rig.live.syncUsable()
                    case "selection":
                        rig.selection += 2
                    default:
                        rig.live.leave()
                    }
                }
                if list {
                    rig.onList = invalidate
                    await rig.live.load()
                    XCTAssertEqual(rig.listCalls, 1)
                } else {
                    rig.onCreate = invalidate
                    let made = await rig.live.create()
                    XCTAssertFalse(made)
                    XCTAssertEqual(rig.manifests.count, 1)
                }
                await settle()
                XCTAssertNil(rig.live.room)
                XCTAssertTrue(rig.follower.followed.isEmpty)
                XCTAssertFalse(rig.sentTypes.contains("room.join"))
                XCTAssertFalse(rig.live.busy)
            }
        }
    }

    func testCancelledFinalizationCannotOpenRoomAfterLeavingPreview() async {
        let rig = Rig()
        rig.created = room()
        rig.onCreate = { withUnsafeCurrentTask { $0?.cancel() } }
        let task = Task { await rig.live.create() }
        let result = await task.value
        await settle()
        XCTAssertFalse(result)
        XCTAssertFalse(rig.live.busy)
        XCTAssertNil(rig.live.room)
        XCTAssertEqual(rig.manifests.count, 1)
        XCTAssertTrue(rig.sentTypes.isEmpty)
    }

    func testSeedHandoffStopsAtAccountOrQueueChangeAndCarriesChatInvite() async {
        let snapshot = PlaybackSnapshot(tracks: [makeTrack("sc:1", "A")], order: [0], pos: 0, position: 31,
            context: "Личное", shuffle: false, repeatMode: .off, autoRefs: [])
        let seed = RoomSeed(snapshot, playing: true, generation: 1, mode: .all)
        for reason in ["account", "queue", "ok"] {
            let rig = Rig()
            rig.created = room(queue: seed.refs)
            var valid = true
            rig.onPart = { [weak rig] in
                if reason == "account" { rig?.me = "another" }
                if reason == "queue" { valid = false }
            }
            let made = await rig.live.create(invite: ["friend"], seed: seed, stillCurrent: { valid })
            XCTAssertEqual(rig.staged.count, 1)
            XCTAssertEqual(made, reason == "ok")
            XCTAssertEqual(rig.live.room != nil, reason == "ok")
            XCTAssertEqual(rig.manifests.count, reason == "ok" ? 1 : 0)
            if made {
                XCTAssertEqual(rig.manifests.first?.invite, ["friend"])
                XCTAssertEqual(rig.manifests.first?.positionMs, 31_000)
            }
        }
    }

    func testClosedRoomReleasesSocket() async {
        let rig = await joined()
        XCTAssertEqual(rig.keep.last, true)
        var closed = room(rev: 2)
        closed.closed = true
        rig.live.receive(state(closed))
        XCTAssertEqual(rig.live.room?.closed, true) // закрытая комната остаётся на экране
        XCTAssertEqual(rig.keep.last, false) // но сокет ей больше не нужен
    }

    private func watchedListCalls(socketOn: Bool) async -> Int {
        let rig = Rig()
        rig.socketOn = socketOn
        let watcher = Task { await rig.live.watch() }
        for _ in 0 ..< 60 { await Task.yield() }
        watcher.cancel()
        await watcher.value
        return rig.listCalls
    }

    func testOpenSocketRetriesMissingInitialSnapshotAndStopsAfterRecovery() async {
        let rig = Rig()
        rig.socketOn = true
        rig.failList = true
        await rig.live.load()
        XCTAssertTrue(rig.live.listLoad.failed)
        XCTAssertFalse(rig.live.loaded)
        rig.failList = false
        rig.invites = [RoomInvite(roomId: "r1", from: "lisa")]
        await rig.live.pollListIfNeeded()
        XCTAssertTrue(rig.live.loaded)
        XCTAssertFalse(rig.live.listLoad.failed)
        XCTAssertEqual(rig.live.invites.map(\.roomId), ["r1"])
        await rig.live.pollListIfNeeded()
        XCTAssertEqual(rig.listCalls, 2)
    }

    func testWatchPollsRestOnlyWithoutSocket() async {
        let withSocket = await watchedListCalls(socketOn: true)
        XCTAssertEqual(withSocket, 1) // только первое чтение при открытии экрана
        let withoutSocket = await watchedListCalls(socketOn: false)
        XCTAssertGreaterThan(withoutSocket, 1)
    }

    func testOldInviteToastCannotAbandonNewGuestRoomOrReviveDismissedInvite() async {
        for change in ["guest", "dismissed", "differentUser", "sameUserAgain", "offline", "failedJoin"] {
            let rig = Rig()
            rig.me = "ann"
            var opened = 0
            RoomLive.openHook = { opened += 1 }
            defer { RoomLive.openHook = nil }
            rig.live.receive(event(#"{"type":"room.invite","room_id":"r7","from":"host"}"#))
            let action = rig.saidActions.last?.first
            XCTAssertNotNil(action)
            switch change {
            case "guest":
                await rig.live.accept("r1")
                rig.live.receive(state(room(members: ["ann"])))
            case "dismissed": rig.live.decline("r7")
            case "differentUser": rig.me = "bob"
            case "sameUserAgain":
                rig.me = "bob"
                rig.live.syncUsable()
                rig.me = "ann"
                rig.live.syncUsable()
                rig.live.receive(event(#"{"type":"room.invite","room_id":"r7","from":"host"}"#))
            case "failedJoin": rig.sendError = URLError(.notConnectedToInternet)
            default: rig.usable = false
            }
            let before = rig.sent
            action?.run()
            await settle()
            if change != "failedJoin" { XCTAssertEqual(rig.sent, before, change) }
            XCTAssertEqual(opened, 0, change)
            if change == "guest" { XCTAssertEqual(rig.live.room?.id, "r1") }
        }
    }

    func testInviteToastEnterAcceptsAndOpensRoomsScreen() async {
        let rig = Rig()
        rig.me = "ann"
        var opened = 0
        RoomLive.openHook = { opened += 1 }
        defer { RoomLive.openHook = nil }
        rig.live.receive(event(#"{"type":"room.invite","room_id":"r7","from":"host"}"#))
        let action = rig.saidActions.last?.first
        XCTAssertNotNil(action)
        action?.run()
        await settle()
        XCTAssertEqual(opened, 1)
        // экран комнат уже открыт — второй раз не открываем
        rig.live.screenOpened()
        action?.run()
        await settle()
        XCTAssertEqual(opened, 1)
    }

    func testSocketIsKeptOnlyWhileScreenOrRoomExists() async {
        let rig = Rig()
        rig.live.screenOpened()
        XCTAssertEqual(rig.keep.last, true)
        rig.live.screenClosed()
        XCTAssertEqual(rig.keep.last, false)
        rig.rooms = [room()]
        await rig.live.load()
        XCTAssertEqual(rig.keep.last, true)
    }

    // MARK: чистые функции

    func testParseKnownEventsAndRejectGarbage() {
        XCTAssertEqual(RoomWire.parse(event(#"{"type":"pong","t0":1,"server_ts":2}"#)), .pong(t0: 1, serverTs: 2))
        XCTAssertEqual(RoomWire.parse(event(#"{"type":"room.error","room":"r","code":"full"}"#)), .error(room: "r", code: "full"))
        XCTAssertEqual(RoomWire.parse(event(#"{"type":"room.suggested","room":"r","by":"a","ref":"sc:1"}"#)),
                       .suggested(room: "r", by: "a", ref: "sc:1"))
        XCTAssertEqual(RoomWire.parse(event(#"{"type":"room.invite","room_id":"r","from":"a"}"#)), .invite(roomId: "r", from: "a"))
        XCTAssertEqual(RoomWire.parse(state(room())), .state(room()))
        XCTAssertNil(RoomWire.parse(event(#"{"type":"dm.message"}"#)))
        XCTAssertNil(RoomWire.parse(event(#"{"type":"pong","t0":1e30,"server_ts":2}"#))) // не влезает в Int — не падаем
        XCTAssertNil(RoomWire.parse(event(#"{"type":"room.error","room":"r"}"#)))
        XCTAssertNil(RoomWire.parse(event(#"{"type":"room.state","room":{}}"#)))
        XCTAssertNil(RoomWire.parse(event("не json")))
    }

    func testOpMessageShape() throws {
        let pause = try XCTUnwrap(Rig.object(RoomWire.opMessage(room: "r1", op: .pause(position: 1234), clientRev: 3)))
        XCTAssertEqual(pause["type"] as? String, "room.op")
        XCTAssertEqual(pause["room"] as? String, "r1")
        XCTAssertEqual(pause["client_rev"] as? Int, 3)
        let op = try XCTUnwrap(pause["op"] as? [String: Any])
        XCTAssertEqual(op["type"] as? String, "pause")
        XCTAssertEqual(op["position_ms"] as? Int, 1234)

        let play = try XCTUnwrap(Rig.object(RoomWire.opMessage(room: "r1", op: .play(position: nil), clientRev: 1))?["op"] as? [String: Any])
        XCTAssertNil(play["position_ms"])
        let dj = try XCTUnwrap(Rig.object(RoomWire.opMessage(room: "r1", op: .djSet(username: "ann", on: true), clientRev: 1))?["op"] as? [String: Any])
        XCTAssertEqual(dj["username"] as? String, "ann")
        XCTAssertEqual(dj["on"] as? Bool, true)
        let move = try XCTUnwrap(Rig.object(RoomWire.opMessage(room: "r1", op: .queueMove(from: 2, to: 0), clientRev: 1))?["op"] as? [String: Any])
        XCTAssertEqual(move["type"] as? String, "queue.move")
        XCTAssertEqual(move["from"] as? Int, 2)
        XCTAssertEqual(move["to"] as? Int, 0)
        XCTAssertEqual(RoomWire.join("r1"), #"{"room":"r1","transport_version":2,"type":"room.join"}"#)
        XCTAssertEqual(RoomWire.leave("r1"), #"{"room":"r1","type":"room.leave"}"#)
    }

    func testCapacityFollowsHostSubscription() {
        let limit = RoomLimit(free: 4, deep: 8)
        XCTAssertEqual(RoomLive.roomCapacity(limit, memberCount: 2, hostIsMeAndDeep: false), 4)
        XCTAssertEqual(RoomLive.roomCapacity(limit, memberCount: 2, hostIsMeAndDeep: true), 8)
        XCTAssertEqual(RoomLive.roomCapacity(limit, memberCount: 5, hostIsMeAndDeep: false), 8)
    }

    func testErrorTextsHideTechnicalCodes() {
        let fallback = RoomLive.roomErrorText("")
        for code in ["forbidden", "full", "already_open", "not_allowed", "closed", "not_member", "bad_index", "no_user", "not_found",
                     "self", "too_many", "no_live", "signed_out"] {
            XCTAssertNotEqual(RoomLive.roomErrorText(code), fallback, code)
        }
        XCTAssertEqual(RoomLive.roomErrorText("weird_code"), fallback)
        XCTAssertEqual(RoomLive.failText(APIError(status: 409, code: "already_open", message: "x")), RoomLive.roomErrorText("already_open"))
        XCTAssertEqual(RoomLive.failText(APIError(status: 0, code: "account_banned", message: "бан")), fallback)
        XCTAssertEqual(RoomLive.failText(URLError(.timedOut)), fallback)
    }

    func testToastKeysAreTranslated() {
        for key in ["{name} предлагает трек в комнату", "{name} зовёт тебя в комнату", "{name} позван в комнату",
                    "{name} уже в комнате", "Сначала закрой свою комнату", "Предложение отправлено", "Войти", "Синхронизировать"] {
            XCTAssertNotNil(I18n.windowsEN[key] ?? I18n.iosEN[key], key)
        }
    }

    func testRoomInviteCardKeyIsTranslatedEverywhere() {
        for dict in [I18n.communityEN, I18n.communityUK, I18n.communityES, I18n.communityDE, I18n.communityPL] {
            XCTAssertNotNil(dict["Открыть комнату"])
        }
        for dict in [I18n.windowsEN, I18n.windowsUK, I18n.windowsES, I18n.windowsDE, I18n.windowsPL] {
            XCTAssertNotNil(dict["Синхронизировать"])
        }
    }
}
