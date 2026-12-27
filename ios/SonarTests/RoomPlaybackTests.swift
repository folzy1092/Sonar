import XCTest
@testable import Sonar

/// Плеер под комнату: чистый план (`RoomPlan`) и «ведение» (`RoomPlayback`) с подделкой плеера — те же случаи,
/// что ПК `room-playback.test.ts`.
@MainActor
final class RoomPlaybackTests: XCTestCase {
    // MARK: помощники

    private func room(queue: [String] = ["sc:1", "sc:2"], playing: Bool = true, serverTs: Int = 1000, position: Int = 0,
                      pos: Int = 0, closed: Bool = false, rev: Int = 1) -> Room {
        var r = RoomCore.newRoom(id: "r1", host: RoomMember(username: "host"), queue: queue, serverNow: serverTs)
        r.playing = playing
        r.anchor = RoomAnchor(serverTs: serverTs, position: position)
        r.pos = pos
        r.closed = closed
        r.rev = rev
        return r
    }

    private func local(_ ref: String? = "sc:1", at position: Int = 0, duration: Int = 200_000, playing: Bool = false) -> RoomLocal {
        RoomLocal(ref: ref, positionMs: position, durationMs: duration, playing: playing)
    }

    // MARK: контекст

    func testContextMarksRoomPlayback() {
        XCTAssertEqual(RoomContext.of("abc"), "room:abc")
        XCTAssertTrue(RoomContext.isRoom("room:abc"))
        XCTAssertFalse(RoomContext.isRoom("Любимые"))
        XCTAssertFalse(RoomContext.isRoom(""))
        XCTAssertFalse(RoomContext.isRoom(nil))
    }

    // MARK: план

    func testPlanIsIdleForEmptyOrClosedRoom() {
        XCTAssertEqual(RoomPlan.make(room(queue: []), local: local(nil), serverNow: 5000), .idle)
        XCTAssertEqual(RoomPlan.make(room(closed: true), local: local(), serverNow: 5000), .idle)
        XCTAssertNil(RoomPlan.currentRef(room(queue: [])))
        XCTAssertNil(RoomPlan.currentRef(room(closed: true)))
        XCTAssertEqual(RoomPlan.currentRef(room(pos: 1)), "sc:2")
    }

    func testPlanLoadsTrackOfRoomWhenPlayerHasAnother() {
        let plan = RoomPlan.make(room(), local: local("sc:9"), serverNow: 5000)
        XCTAssertEqual(plan.load, "sc:1")
        XCTAssertFalse(plan.play)
        XCTAssertNil(plan.seekMs)
        XCTAssertEqual(RoomPlan.make(room(), local: local(nil), serverNow: 5000).load, "sc:1")
    }

    func testPlanStopsAtTrackEndWithoutReloading() {
        // лидер играет с 1000, к 5000 прошло 4 с, а трек всего 3 с — стоим, трек не перезагружаем
        let plan = RoomPlan.make(room(), local: local(at: 3000, duration: 3000, playing: true), serverNow: 5000)
        XCTAssertEqual(plan, .idle)
        XCTAssertNil(plan.load)
        XCTAssertFalse(plan.play)
    }

    func testPlanWaitsAtRealTrackEndWithinEpsilon() {
        // до конца реального трека меньше запаса — трек у лидера кончился, хвост не крутим и не перезагружаем
        let near = RoomPlan.make(room(), local: local(at: 199_000, duration: 200_000, playing: true), serverNow: 200_900)
        XCTAssertEqual(near, .idle)
        // заметно раньше конца — играем как обычно
        let early = RoomPlan.make(room(), local: local(at: 198_000, duration: 200_000, playing: true), serverNow: 199_000)
        XCTAssertTrue(early.play)
    }

    func testPlanKeepsPlayingWhenInSync() {
        let plan = RoomPlan.make(room(), local: local(at: 4100, playing: true), serverNow: 5000)
        XCTAssertTrue(plan.play)
        XCTAssertNil(plan.seekMs)
        XCTAssertEqual(plan.rate, 1)
        XCTAssertNil(plan.startInMs)
    }

    func testPlanNudgesRateForSmallDrift() {
        let behind = RoomPlan.make(room(), local: local(at: 3000, playing: true), serverNow: 5000) // цель 4000, отстаём на 1 с
        XCTAssertTrue(behind.play)
        XCTAssertEqual(behind.rate, 1 + RoomSync.rate, accuracy: 1e-9)
        XCTAssertNil(behind.seekMs)
        let ahead = RoomPlan.make(room(), local: local(at: 5000, playing: true), serverNow: 5000) // убежали на 1 с
        XCTAssertEqual(ahead.rate, 1 - RoomSync.rate, accuracy: 1e-9)
    }

    func testPlanSeeksForBigDriftAndOnPause() {
        let far = RoomPlan.make(room(), local: local(at: 0, playing: true), serverNow: 30_000)
        XCTAssertEqual(far.seekMs, 29_000)
        XCTAssertTrue(far.play)
        let paused = RoomPlan.make(room(playing: false, position: 12_000), local: local(at: 0, playing: true), serverNow: 30_000)
        XCTAssertEqual(paused.seekMs, 12_000)
        XCTAssertFalse(paused.play)
    }

    func testPlanWaitsForFutureAnchor() {
        let plan = RoomPlan.make(room(serverTs: 7000), local: local(at: 0), serverNow: 6000)
        XCTAssertEqual(plan.startInMs, 1000)
        XCTAssertFalse(plan.play)
        XCTAssertNil(plan.seekMs)
        // трек уже тронулся с места или играет — сначала в начало
        XCTAssertEqual(RoomPlan.make(room(serverTs: 7000), local: local(at: 5000), serverNow: 6000).seekMs, 0)
        XCTAssertEqual(RoomPlan.make(room(serverTs: 7000), local: local(at: 0, playing: true), serverNow: 6000).seekMs, 0)
    }

    // «Синхронизировать»: force заменяет подстройку и «всё хорошо» перемоткой на якорь (зеркало ПК `room-playback.test.ts`).

    func testForceSeeksToAnchorInsteadOfKeepingSyncedPlayback() {
        let plan = RoomPlan.make(room(), local: local(at: 4100, playing: true), serverNow: 5000, force: true)
        XCTAssertEqual(plan.seekMs, 4000)
        XCTAssertTrue(plan.play)
        XCTAssertEqual(plan.rate, 1)
        XCTAssertNil(plan.startInMs)
    }

    func testForceReplacesRateNudgeWithSeekAtNormalSpeed() {
        let plan = RoomPlan.make(room(), local: local(at: 3000, playing: true), serverNow: 5000, force: true)
        XCTAssertEqual(plan.seekMs, 4000)
        XCTAssertTrue(plan.play)
        XCTAssertEqual(plan.rate, 1)
    }

    func testForceOnPausedRoomSeeksAndStaysPaused() {
        let paused = room(playing: false, position: 30_000)
        let plan = RoomPlan.make(paused, local: local(at: 30_000, playing: false), serverNow: 40_000, force: true)
        XCTAssertEqual(plan.seekMs, 30_000)
        XCTAssertFalse(plan.play)
    }

    func testForceKeepsLoadFutureAnchorAndTrackEnd() {
        XCTAssertEqual(RoomPlan.make(room(), local: local("sc:9"), serverNow: 5000, force: true).load, "sc:1")
        XCTAssertNil(RoomPlan.make(room(), local: local("sc:9"), serverNow: 5000, force: true).seekMs)
        let future = RoomPlan.make(room(serverTs: 7000), local: local(at: 0), serverNow: 6000, force: true)
        XCTAssertEqual(future.startInMs, 1000)
        XCTAssertNil(future.seekMs)
        XCTAssertFalse(future.play)
        let end = RoomPlan.make(room(), local: local(at: 199_900, duration: 200_000, playing: true), serverNow: 201_000, force: true)
        XCTAssertEqual(end, .idle)
    }

    func testNoForceKeepsOldPlan() {
        XCTAssertEqual(RoomPlan.make(room(), local: local(at: 4100, playing: true), serverNow: 5000),
                       RoomPlan.make(room(), local: local(at: 4100, playing: true), serverNow: 5000, force: false))
        XCTAssertNil(RoomPlan.make(room(), local: local(at: 4100, playing: true), serverNow: 5000).seekMs)
    }

    // «Синхронизировать» — кому видна (зеркало ПК `canResync`, Android `RoomsLogic.canResync`).

    private func roomWithMembers(leader: String = "host", queue: [String] = ["sc:1", "sc:2"], closed: Bool = false) -> Room {
        var r = room(queue: queue, closed: closed)
        r.members = [RoomMember(username: "host"), RoomMember(username: "bob"), RoomMember(username: "cat")]
        r.leader = leader
        return r
    }

    func testListenerWithCurrentTrackCanResync() {
        XCTAssertTrue(RoomPlan.canResync(roomWithMembers(), me: "bob"))
        XCTAssertTrue(RoomPlan.canResync(roomWithMembers(leader: "bob"), me: "cat"))
    }

    func testDelegatedLeaderCanResyncButHostAndNonMemberCannot() {
        XCTAssertFalse(RoomPlan.canResync(roomWithMembers(), me: "host"))
        XCTAssertTrue(RoomPlan.canResync(roomWithMembers(leader: "bob"), me: "bob"))
        XCTAssertFalse(RoomPlan.canResync(roomWithMembers(), me: "zed"))
    }

    func testNobodyCanResyncWithoutTrackOrInClosedRoom() {
        XCTAssertFalse(RoomPlan.canResync(roomWithMembers(queue: []), me: "bob"))
        XCTAssertFalse(RoomPlan.canResync(roomWithMembers(closed: true), me: "bob"))
    }

    // MARK: ведение

    @MainActor
    final class FakePlayer: RoomBlendPlayer {
        var acceptsBlend = true
        var frames: [RoomBlend.Frame] = []
        func prepareRoomBlend(_ room: Room, next: Track) async -> Bool {
            calls.append("prepare:" + next.ref)
            return acceptsBlend
        }
        func applyRoomBlend(_ room: Room, now: Int, held: Bool, force: Bool) -> Bool {
            if let frame = room.blend?.frame(room, now: now, lengths: (30000, 30000), held: held) {
                frames.append(frame)
            }
            return true
        }
        func promoteRoomBlend(_ room: Room, previous: Room, held: Bool) -> Bool {
            guard let ref = RoomPlan.currentRef(room) else { return false }
            state?.ref = ref
            calls.append("promote:" + ref)
            return true
        }
        func discardRoomBlend() {}

        var roomQueueGeneration = 0
        private(set) var roomRate: Double?
        var state: RoomLocal?
        var opening = false
        var accepts = true
        var calls: [String] = []
        var pausedOutsideRoom = false
        var lastFailedRef: String?
        /// resume ничего не включает: трек не открывается.
        var stuck = false
        /// С какой позиции плеер открывает трек (по умолчанию с начала).
        var openPosition = 0

        func local(inRoom id: String) -> RoomLocal? { state }
        var isOpening: Bool { opening }

        func open(_ track: Track, inRoom id: String) -> Bool {
            calls.append("open:\(track.ref)")
            guard accepts else { return false }
            roomQueueGeneration += 1
            state = RoomLocal(ref: track.ref, positionMs: openPosition, durationMs: track.durationMs, playing: false)
            return true
        }

        func syncRate(_ rate: Double?) {
            roomRate = rate
            calls.append("rate:\(rate.map { String($0) } ?? "nil")")
        }
        func seek(toMs ms: Int) { calls.append("seek:\(ms)") }
        func resume() {
            calls.append("resume")
            pausedOutsideRoom = false
            if !stuck { state?.playing = true }
        }

        func pauseForRoom() {
            calls.append("pause")
            state?.playing = false
        }

        func releaseRoomHold() {
            calls.append("release")
            pausedOutsideRoom = false
        }

        func clearRoomQueue(_ id: String) {
            calls.append("clear")
            roomQueueGeneration += 1
            state = nil
        }

        func endRoom(_ id: String) {
            roomRate = nil
            calls.append("end")
        }
    }

    private final class Counter {
        var resolved: [String] = []
    }

    private func follow(_ room: Room, player: FakePlayer, serverNow: Int = 1000, counter: Counter = Counter(),
                        found: Bool = true) async -> RoomPlayback {
        let playback = RoomPlayback(
            player: player,
            resolve: { ref in
                counter.resolved.append(ref)
                return found ? makeTrack(ref, "A") : nil
            },
            serverNow: { serverNow })
        playback.follow(room)
        await playback.run()
        for _ in 0 ..< 20 { await Task.yield() }
        return playback
    }

    func testRateLimitSeeksOnlyWhenNudgeCannotCorrectDrift() {
        var r = room()
        r.speed = 2
        XCTAssertEqual(RoomPlan.make(r, local: local(at: 7000, playing: true), serverNow: 5000).seekMs, 8000)
        XCTAssertNil(RoomPlan.make(r, local: local(at: 9000, playing: true), serverNow: 5000).seekMs)
        r.speed = 0.5
        XCTAssertEqual(RoomPlan.make(r, local: local(at: 3000, playing: true), serverNow: 5000).seekMs, 2000)
        let behind = RoomPlan.make(r, local: local(at: 1000, playing: true), serverNow: 5000)
        XCTAssertNil(behind.seekMs)
        XCTAssertEqual(behind.rate, 0.515, accuracy: 0.000001)
    }

    func testSharedRateUsesRelativeDriftAndExplicitReturnRestoresBase() {
        var r = room()
        r.speed = 1.25
        XCTAssertEqual(RoomPlan.make(r, local: local(at: 4000, playing: true), serverNow: 5000).rate, 1.25 * 1.03)
        XCTAssertEqual(RoomPlan.make(r, local: local(at: 6000, playing: true), serverNow: 5000).rate, 1.25 * 0.97)
        XCTAssertEqual(RoomPlan.make(r, local: local(at: 6000, playing: true), serverNow: 5000, force: true).rate, 1.25)
    }

    func testGuestPauseSurvivesTwoTrackChangesAndHostPauseUntilExplicitReturn() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player)
        defer { playback.stop() }
        playback.pauseLocally()
        player.calls.removeAll()
        for (i, position) in [1, 2, 2, 2].enumerated() {
            playback.follow(room(queue: ["sc:1", "sc:2", "sc:3"], playing: i != 2, pos: position, rev: i + 2))
            await playback.run()
            XCTAssertFalse(player.calls.contains("resume"))
        }
        playback.resyncNow()
        await playback.run()
        for _ in 0 ..< 20 { await Task.yield() }
        XCTAssertEqual(player.state?.ref, "sc:3")
        XCTAssertEqual(player.state?.playing, true)
    }

    func testLoadsRoomTrackAndStartsPlaying() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player)
        XCTAssertEqual(player.calls.first, "open:sc:1")
        XCTAssertTrue(player.calls.contains("resume"))
        XCTAssertEqual(player.state?.playing, true)
        playback.stop()
    }

    func testDoesNothingForRoomWithoutTrack() async {
        let player = FakePlayer()
        let playback = await follow(room(queue: []), player: player)
        XCTAssertEqual(player.calls, [])
        playback.stop()
    }

    func testClearingQueuePausesEvenDuringOpeningAndAcceptsNewEntry() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player)
        defer { playback.stop() }
        player.opening = true
        playback.follow(room(queue: [], playing: false, rev: 2))
        XCTAssertNil(player.state)
        XCTAssertEqual(player.calls.last, "clear")
        XCTAssertFalse(player.calls.contains("end"))
        player.opening = false
        playback.follow(room(queue: ["sc:3"], rev: 3))
        await playback.run()
        XCTAssertEqual(player.state?.ref, "sc:3")
        XCTAssertEqual(player.state?.playing, true)
    }

    func testClearingQueueDuringResolutionDiscardsLateTrack() async {
        let player = FakePlayer()
        let cleared = room(queue: [], playing: false, rev: 2)
        weak var follower: RoomPlayback?
        let playback = RoomPlayback(player: player, resolve: { _ in
            follower?.follow(cleared)
            return makeTrack("sc:1", "A")
        }, serverNow: { 1000 })
        follower = playback
        defer { playback.stop() }
        playback.follow(room())
        await playback.run()
        XCTAssertTrue(player.calls.contains("release"))
        XCTAssertFalse(player.calls.contains("open:sc:1"))
        XCTAssertFalse(player.calls.contains("resume"))
    }

    func testStopsAtTrackEnd() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 3000, durationMs: 3000, playing: true)
        let playback = await follow(room(), player: player, serverNow: 5000)
        XCTAssertTrue(player.calls.contains("pause"))
        XCTAssertFalse(player.calls.contains { $0.hasPrefix("open") || $0 == "resume" })
        playback.stop()
    }

    func testPausedRoomPausesPlayerAndSeeksToAnchor() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 0, durationMs: 200_000, playing: true)
        let playback = await follow(room(playing: false, position: 12_000), player: player, serverNow: 5000)
        XCTAssertTrue(player.calls.contains("seek:12000"))
        XCTAssertTrue(player.calls.contains("pause"))
        playback.stop()
    }

    func testWaitsForPlayerWhileItOpensTrack() async {
        let player = FakePlayer()
        player.opening = true
        let counter = Counter()
        let playback = await follow(room(), player: player, counter: counter)
        XCTAssertEqual(player.calls, [])
        XCTAssertEqual(counter.resolved, [])
        playback.stop()
    }

    func testMissingTrackIsNotRequestedAgain() async {
        let player = FakePlayer()
        let counter = Counter()
        let playback = await follow(room(), player: player, counter: counter, found: false)
        await playback.run()
        await playback.run()
        XCTAssertEqual(counter.resolved, ["sc:1"])
        XCTAssertEqual(player.calls, [])
        playback.stop()
    }

    func testExplicitResyncRetriesMissingOnceAndCanRecover() async {
        let player = FakePlayer()
        var requested = 0
        let playback = RoomPlayback(player: player, resolve: { ref in
            requested += 1
            return requested == 2 ? makeTrack(ref, "A") : nil
        }, serverNow: { 1000 })
        defer { playback.stop() }
        playback.follow(room())
        await playback.run()
        await playback.run()
        XCTAssertEqual(requested, 1)
        playback.resyncNow()
        await playback.run()
        await playback.run()
        XCTAssertEqual(requested, 2)
        XCTAssertEqual(player.state?.playing, true)
    }

    func testRefusedOpenDoesNotLoop() async {
        let player = FakePlayer()
        player.accepts = false
        let counter = Counter()
        let playback = await follow(room(), player: player, counter: counter)
        await playback.run()
        XCTAssertEqual(player.calls.filter { $0.hasPrefix("open") }.count, 1)
        playback.stop()
    }

    func testClosedRoomStopsPlayerAndReleasesRate() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player)
        XCTAssertEqual(player.roomRate, 1)
        player.calls = []
        playback.follow(room(closed: true))
        XCTAssertEqual(player.calls, ["end"])
        XCTAssertNil(player.roomRate)
        playback.stop()
    }

    func testStopReleasesRateAndEndsRoom() async {
        let player = FakePlayer()
        let playback = await follow(room(queue: []), player: player)
        playback.stop()
        XCTAssertEqual(player.calls, ["end"])
    }

    func testPersonalChoiceDuringRoomIsNotOverwrittenByTickOrLeave() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player)
        player.roomQueueGeneration += 1
        player.state = nil
        player.calls = []
        playback.follow(room(rev: 2))
        await playback.run()
        playback.follow(room(queue: [], playing: false, rev: 3))
        playback.stop()
        XCTAssertTrue(player.calls.isEmpty)
    }

    func testLateRoomResolutionCannotOverwritePersonalSelection() async {
        let player = FakePlayer()
        var requested = false
        let playback = RoomPlayback(player: player, resolve: { ref in
            requested = true
            player.roomQueueGeneration += 1
            return makeTrack(ref, "A")
        }, serverNow: { 1000 })
        playback.follow(room())
        await playback.run()
        playback.stop()
        XCTAssertTrue(requested)
        XCTAssertTrue(player.calls.isEmpty)
    }

    func testFailedDuplicateIsRetriedOnlyForDifferentEntry() async throws {
        let player = FakePlayer()
        let initial = room(queue: ["sc:1", "sc:1"])
        let moved = try RoomCore.apply(initial, by: "host", .queueMove(from: 0, to: 1), serverNow: 1000).get()
        var requests = 0
        let playback = RoomPlayback(player: player, resolve: { ref in
            requests += 1
            return requests == 1 ? nil : makeTrack(ref, "A")
        }, serverNow: { 1000 })
        defer { playback.stop() }
        playback.follow(initial)
        await playback.run()
        playback.follow(moved)
        await playback.run()
        XCTAssertEqual(requests, 1)
        playback.follow(try RoomCore.apply(moved, by: "host", .jump(index: 0), serverNow: 1000).get())
        await playback.run()
        XCTAssertEqual(requests, 2)
        XCTAssertEqual(player.state?.ref, "sc:1")
    }

    func testNewDuplicateDoesNotWaitForOldResolutionAndRejectsItsReply() async {
        let player = FakePlayer()
        let first = room(queue: ["sc:1", "sc:1"])
        let next = room(queue: ["sc:1", "sc:1"], pos: 1, rev: 2)
        var requests = 0
        weak var follower: RoomPlayback?
        let playback = RoomPlayback(player: player, resolve: { ref in
            requests += 1
            if requests == 1 {
                follower?.follow(next)
                await follower?.run()
                XCTAssertEqual(player.state?.durationMs, 20_000)
                return makeTrack(ref, "Old", durationMs: 10_000)
            }
            return makeTrack(ref, "New", durationMs: 20_000)
        }, serverNow: { 1000 })
        follower = playback
        defer { playback.stop() }
        playback.follow(first)
        await playback.run()
        XCTAssertEqual(player.state?.durationMs, 20_000)
        XCTAssertEqual(player.calls.filter { $0 == "open:sc:1" }.count, 1)
    }

    func testReturningToSameSnapshotAfterRollbackRejectsFirstReply() async {
        let player = FakePlayer()
        let first = room()
        let next = room(pos: 1, rev: 2)
        var requests = 0
        weak var follower: RoomPlayback?
        let playback = RoomPlayback(player: player, resolve: { ref in
            requests += 1
            if requests == 1 {
                follower?.follow(next)
                follower?.follow(first)
                return makeTrack(ref, "Old", durationMs: 10_000)
            }
            return makeTrack(ref, "New", durationMs: 20_000)
        }, serverNow: { 1000 })
        follower = playback
        defer { playback.stop() }
        playback.follow(first)
        await playback.run()
        await playback.run()
        XCTAssertEqual(player.state?.durationMs, 20_000)
    }

    func testOpeningOldDuplicateIsDroppedButMoveKeepsCurrent() async throws {
        let initial = room(queue: ["sc:1", "sc:1"])
        let player = FakePlayer()
        let playback = await follow(initial, player: player)
        defer { playback.stop() }
        player.calls.removeAll()
        let moved = try RoomCore.apply(initial, by: "host", .queueMove(from: 0, to: 1), serverNow: 1000).get()
        playback.follow(moved)
        await playback.run()
        XCTAssertFalse(player.calls.contains("clear"))
        XCTAssertFalse(player.calls.contains("open:sc:1"))
        player.opening = true
        playback.follow(try RoomCore.apply(moved, by: "host", .jump(index: 0), serverNow: 1000).get())
        XCTAssertNil(player.state)
        XCTAssertEqual(player.calls.last, "clear")
    }

    func testPersonalTempoIsScopedToRestoredRowAndSoundChipOmitsInactiveSettings() throws {
        let target = try XCTUnwrap(FixedTempoSelection(seed: BlendFixtures.track("sc:1", bpm: 120), expectedRef: "sc:1"))
        let tempo = RoomQueueReturn.Tempo(fixed: target, manual: 0.9)
        XCTAssertEqual(tempo.fixed?.bpm, 120)
        XCTAssertEqual(tempo.rate(moved: false, hasTrackSound: false), 0.9)
        XCTAssertNil(tempo.rate(moved: true, hasTrackSound: false))
        XCTAssertNil(tempo.rate(moved: false, hasTrackSound: true))
        let personal = TrackSound(rate: 0.85, pitch: -2, reverb: 0.5)
        XCTAssertEqual(RoomRules.ownSoundParts(personal, inRoom: true), ["Reverb"])
        XCTAssertNil(RoomRules.ownSoundParts(TrackSound(rate: 0.85, pitch: -2), inRoom: true))
        XCTAssertEqual(RoomRules.ownSoundParts(personal, inRoom: false), personal.ownParts)
    }

    func testRoomReturnIsBoundToAccountAndContextAndPreservesDuplicate() {
        let saved = PlaybackSnapshot(tracks: [makeTrack("sc:1", "A"), makeTrack("sc:1", "B"), makeTrack("sc:3", "C")],
            order: [2, 1, 0], pos: 1, position: 31, context: "Личное", shuffle: true, repeatMode: .off, autoRefs: [])
        let fixed = FixedTempoSelection(seed: BlendFixtures.track("sc:1", bpm: 120), expectedRef: "sc:1")
        let before = RoomQueueReturn(account: "me", roomID: "r1", snapshot: saved, tempo: .init(fixed: fixed, manual: 0.9))
        let playback = before.personalPlayback(account: "me", roomID: "r1", context: "room:r1")
        XCTAssertEqual(playback?.snapshot.current?.artist, "B")
        XCTAssertEqual(playback?.tempo?.fixed?.bpm, 120)
        XCTAssertEqual(playback?.tempo?.manual, 0.9)
        XCTAssertNil(before.personalPlayback(account: "other", roomID: "r1", context: "room:r1"))
        XCTAssertNil(before.personalPlayback(account: "me", roomID: "r2", context: "room:r2"))
        XCTAssertNil(before.personalPlayback(account: "me", roomID: "r1", context: "Личное"))
        XCTAssertEqual(before.personalQueue(account: "me", roomID: "r1", context: "room:r1"), saved)
        XCTAssertNil(before.personalQueue(account: "other", roomID: "r1", context: "room:r1"))
        XCTAssertNil(before.personalQueue(account: "me", roomID: "r2", context: "room:r2"))
        XCTAssertNil(before.personalQueue(account: "me", roomID: "r1", context: "Личное"))
    }

    func testFailedTrackIsRetriedOnlyOnNewRoomState() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 0, durationMs: 200_000, playing: false)
        player.lastFailedRef = "sc:1"
        player.stuck = true
        let playback = await follow(room(rev: 1), player: player)
        await playback.run()
        await playback.run()
        XCTAssertFalse(player.calls.contains("resume")) // провал уже показан, каждую секунду не повторяем
        playback.follow(room(rev: 2))
        await playback.run()
        await playback.run()
        await playback.run()
        XCTAssertEqual(player.calls.filter { $0 == "resume" }.count, 1) // новое состояние — одна попытка
        playback.stop()
    }

    func testHealthyTrackResumesAfterEarlierFailureOfAnother() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 0, durationMs: 200_000, playing: false)
        player.lastFailedRef = "sc:9"
        let playback = await follow(room(), player: player)
        XCTAssertTrue(player.calls.contains("resume"))
        playback.stop()
    }

    func testChoicesDoNotReleaseExternalPauseOrRetryFailureEvenAcrossReconnect() async {
        for paused in [true, false] {
            let player = FakePlayer()
            player.state = local()
            player.pausedOutsideRoom = paused
            player.lastFailedRef = paused ? nil : "sc:1"
            player.stuck = !paused
            var source = room()
            source.members[0].queueEditor = false
            source.members.append(RoomMember(username: "ann", queueEditor: false))
            let playback = await follow(source, player: player)
            for change in 0...3 {
                source.rev += 1
                switch change {
                case 0: source.members[1].nextReady = false
                case 1: source.members[1].voteEntry = "q1"
                case 2: source.members[1].queueEditor = true
                default: source.rev += 3
                }
                playback.follow(source)
                await playback.run()
                XCTAssertFalse(player.calls.contains("release"))
                XCTAssertFalse(player.calls.contains("resume"))
            }
            source.rev += 1
            source.anchor.position = 5000
            playback.follow(source)
            await playback.run()
            XCTAssertTrue(player.calls.contains("release"))
            XCTAssertTrue(player.calls.contains("resume"))
            playback.stop()
        }
    }

    func testSystemPauseIsNotLiftedByTickUntilNewRoomState() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 0, durationMs: 200_000, playing: false)
        player.pausedOutsideRoom = true // наушники, таймер сна, звонок или сам человек
        let playback = await follow(room(rev: 1), player: player)
        await playback.run()
        await playback.run()
        XCTAssertFalse(player.calls.contains("resume"))
        playback.follow(room(rev: 1)) // тот же rev — повтор снимка, пауза остаётся
        await playback.run()
        XCTAssertFalse(player.calls.contains("resume"))
        playback.follow(room(rev: 2))
        await playback.run()
        XCTAssertTrue(player.calls.contains("release"))
        XCTAssertTrue(player.calls.contains("resume"))
        playback.stop()
    }

    func testRoomPauseStillPausesPlayerDespiteHold() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 0, durationMs: 200_000, playing: true)
        player.pausedOutsideRoom = true
        let playback = await follow(room(playing: false), player: player)
        XCTAssertTrue(player.calls.contains("pause"))
        playback.stop()
    }

    // MARK: «Синхронизировать» в ведении

    private func seeks(_ player: FakePlayer) -> [String] { player.calls.filter { $0.hasPrefix("seek") } }

    func testResyncNowSeeksToAnchorOnceThenStepsAreOrdinary() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 4100, durationMs: 200_000, playing: true) // цель 4000, расхождение мелкое
        let playback = await follow(room(), player: player, serverNow: 5000)
        XCTAssertEqual(seeks(player), [])
        playback.resyncNow()
        for _ in 0 ..< 20 { await Task.yield() }
        XCTAssertEqual(seeks(player), ["seek:4000"])
        XCTAssertTrue(player.calls.contains("release")) // чужая пауза снята
        XCTAssertEqual(player.calls.last(where: { $0.hasPrefix("rate") }), "rate:1.0")
        playback.follow(room(rev: 2)) // следующий шаг обычный: перемотки по кругу нет
        await playback.run()
        XCTAssertEqual(seeks(player), ["seek:4000"])
        playback.stop()
    }

    func testResyncNowWaitsForTrackLoadAndThenSeeks() async {
        let player = FakePlayer()
        player.openPosition = 4100
        // в плеере пусто: комната грузит трек; плеер открывает его на позиции 4100 (цель 4000, расхождение мелкое)
        let playback = RoomPlayback(player: player, resolve: { ref in makeTrack(ref, "A") }, serverNow: { 5000 })
        playback.follow(room())
        playback.resyncNow() // попали во время загрузки: просьба не теряется
        await playback.run()
        for _ in 0 ..< 20 { await Task.yield() }
        XCTAssertTrue(player.calls.contains("open:sc:1"))
        XCTAssertEqual(seeks(player), ["seek:4000"])
        playback.stop()
    }

    func testResyncNowIsDroppedWhenTrackCannotBeFound() async {
        let player = FakePlayer()
        let playback = await follow(room(), player: player, serverNow: 5000, found: false)
        playback.resyncNow() // повторный поиск также не дал трек, флаг гасится
        for _ in 0 ..< 20 { await Task.yield() }
        player.state = RoomLocal(ref: "sc:1", positionMs: 4100, durationMs: 200_000, playing: true) // трек появился сам
        playback.follow(room(rev: 2))
        await playback.run()
        XCTAssertEqual(seeks(player), []) // по старой просьбе не перематываем
        playback.stop()
    }

    func testResyncNowDoesNothingBeforeFollowAndAfterStop() async {
        let player = FakePlayer()
        player.state = RoomLocal(ref: "sc:1", positionMs: 4100, durationMs: 200_000, playing: true)
        let playback = RoomPlayback(player: player, resolve: { ref in makeTrack(ref, "A") }, serverNow: { 5000 })
        playback.resyncNow() // комнаты ещё нет
        for _ in 0 ..< 20 { await Task.yield() }
        XCTAssertEqual(player.calls, [])
        playback.follow(room())
        await playback.run()
        playback.stop()
        player.calls = []
        playback.resyncNow() // после stop комнаты уже нет
        for _ in 0 ..< 20 { await Task.yield() }
        XCTAssertEqual(player.calls, [])
    }

    // MARK: правила плеера в комнате (движок тяжёлый — решения вынесены в чистые функции)

    func testLoopIsOffInRoomOnly() {
        XCTAssertEqual(RoomRules.loop(.all, inRoom: true), .off)
        XCTAssertEqual(RoomRules.loop(.one, inRoom: true), .off)
        XCTAssertEqual(RoomRules.loop(.all, inRoom: false), .all)
        XCTAssertEqual(RoomRules.loop(.one, inRoom: false), .one)
    }

    func testRoomContextIsCutFromRestoredSnapshot() {
        XCTAssertEqual(RoomRules.restoredContext("room:abc"), "")
        XCTAssertEqual(RoomRules.restoredContext("Любимые"), "Любимые")
        XCTAssertEqual(RoomRules.restoredContext(""), "")
    }

    func testRateInRoomIsAlwaysRoomRate() {
        XCTAssertEqual(RoomRules.rate(own: 1.5, inRoom: true, roomRate: nil), 1)
        XCTAssertEqual(RoomRules.rate(own: 1.5, inRoom: true, roomRate: 1.03), 1.03)
        XCTAssertEqual(RoomRules.rate(own: 1.5, inRoom: false, roomRate: 1.03), 1.5)
    }

    func testSoundRateWrittenToTrackIsSavedOneNotRoomRate() {
        XCTAssertEqual(RoomRules.soundRate(current: 1.03, inRoom: true, saved: 0.8), 0.8)
        XCTAssertEqual(RoomRules.soundRate(current: 1.03, inRoom: true, saved: nil), 1)
        XCTAssertEqual(RoomRules.soundRate(current: 1.25, inRoom: false, saved: 0.8), 1.25)
    }
}
