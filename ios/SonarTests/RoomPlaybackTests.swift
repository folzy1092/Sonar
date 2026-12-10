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

    // MARK: ведение

    @MainActor
    final class FakePlayer: RoomPlayer {
        var state: RoomLocal?
        var opening = false
        var accepts = true
        var calls: [String] = []
        var pausedOutsideRoom = false
        var lastFailedRef: String?
        /// resume ничего не включает: трек не открывается.
        var stuck = false

        func local(inRoom id: String) -> RoomLocal? { state }
        var isOpening: Bool { opening }

        func open(_ track: Track, inRoom id: String) -> Bool {
            calls.append("open:\(track.ref)")
            guard accepts else { return false }
            state = RoomLocal(ref: track.ref, positionMs: 0, durationMs: track.durationMs, playing: false)
            return true
        }

        func syncRate(_ rate: Double?) { calls.append("rate:\(rate.map { String($0) } ?? "nil")") }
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

        func endRoom() { calls.append("end") }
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
        player.calls = []
        playback.follow(room(closed: true))
        XCTAssertEqual(player.calls, ["rate:nil", "end"])
        playback.stop()
    }

    func testStopReleasesRateAndEndsRoom() async {
        let player = FakePlayer()
        let playback = await follow(room(queue: []), player: player)
        playback.stop()
        XCTAssertEqual(player.calls, ["rate:nil", "end"])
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
