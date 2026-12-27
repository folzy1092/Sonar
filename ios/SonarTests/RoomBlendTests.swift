import AVFoundation
import XCTest
@testable import Sonar

func roomTestPlan(_ stage: String = "preparing", ready: [String] = [], start: Int = 25000) -> RoomBlend {
    let gains = (0...32).map { i -> [Double] in
        let angle = Double(i) * Double.pi / 64
        return [(cos(angle) * 1e7).rounded() / 1e7, (sin(angle) * 1e7).rounded() / 1e7]
    }
    return RoomBlend(id: "b9", stage: stage, a: "q0", b: "q1", version: 1,
                     aEnd: 30000, aOut: 24000, bIn: 1000, bEnd: 30000, duration: 6000,
                     start: stage == "armed" ? start : nil, gains: gains, rates: [1, 1], ready: ready)
}

@MainActor
final class RoomBlendTests: XCTestCase {
    private func room() -> Room {
        var value = RoomCore.newRoom(id: "r1", host: RoomMember(username: "host", queueEditor: false),
                                     queue: ["sc:1", "sc:2", "sc:1"], serverNow: 1000)
        value.playing = true
        value.blend = roomTestPlan()
        return value
    }

    func testOptimisticPauseAndResumeKeepPhaseWhileSeekAndPairReplacementDiscardPlan() throws {
        var value = room()
        value.blend = roomTestPlan("armed")
        let pause = try RoomCore.apply(value, by: "host", .pause(position: 27000), serverNow: 28000).get()
        XCTAssertNotNil(pause.blend)
        XCTAssertNil(pause.blend?.start)
        let play = try RoomCore.apply(pause, by: "host", .play(position: nil), serverNow: 38000).get()
        XCTAssertEqual(play.blend?.start, 35000)
        let frame = play.blend?.frame(play, now: 38000, lengths: (30000, 30000), held: false)
        XCTAssertEqual(frame?.bMs, 4000)
        for op in [RoomOp.seek(position: 27000), .next, .speedSet(1.1), .queueClear, .queueRemove(index: 1)] {
            XCTAssertNil(try RoomCore.apply(play, by: "host", op, serverNow: 38000).get().blend)
        }
    }

    func testRejectMissingAUnavailableBAndFailedEngine() async {
        for bad in ["sc:1", "sc:2", "engine"] {
            let player = RoomPlaybackTests.FakePlayer()
            player.acceptsBlend = bad != "engine"
            var results: [Bool] = []
            let playback = RoomPlayback(player: player, resolve: { ref in
                ref == bad ? nil : makeTrack(ref, "A", durationMs: 30000)
            }, serverNow: { 1000 }, ready: { _, ok in results.append(ok) })
            playback.follow(room())
            for _ in 0..<32 { await Task.yield() }
            XCTAssertFalse(results.isEmpty)
            XCTAssertFalse(results.contains(true))
            playback.stop()
        }
    }

    func testOnePreparationAcrossRevisionsLocalHoldAndExactPromotion() async {
        let player = RoomPlaybackTests.FakePlayer()
        var results: [Bool] = []
        final class Clock { var now = 1000 }
        let clock = Clock()
        let playback = RoomPlayback(player: player, resolve: { makeTrack($0, "A", durationMs: 30000) },
            serverNow: { clock.now }, ready: { _, ok in results.append(ok) })
        var value = room()
        playback.follow(value)
        for _ in 0..<32 { await Task.yield() }
        XCTAssertEqual(results.last, true)
        value.rev += 1
        value.blend = roomTestPlan("armed")
        clock.now = 28000
        playback.follow(value)
        await playback.run()
        XCTAssertEqual(player.frames.last?.bMs, 4000)
        XCTAssertEqual(player.frames.last?.runB, true)
        playback.pauseLocally()
        clock.now = 29000
        await playback.run()
        XCTAssertEqual(player.frames.last?.runB, false)
        playback.resyncNow()
        await playback.run()
        XCTAssertEqual(player.frames.last?.bMs, 5000)
        XCTAssertEqual(player.frames.last?.runB, true)
        XCTAssertEqual(player.calls.filter { $0 == "prepare:sc:2" }.count, 1)
        clock.now = 31500
        await playback.run()
        XCTAssertEqual(player.frames.last?.finished, true)
        value.blend = nil
        value.rev += 1
        value.pos = 1
        value.anchor = .init(serverTs: clock.now, position: 7500)
        playback.follow(value)
        await playback.run()
        XCTAssertTrue(player.calls.contains("promote:sc:2"))
        XCTAssertFalse(player.calls.contains("open:sc:2"))
        playback.stop()
    }

    func testNoLateReadyOrAudioAfterCancellationDuringLookup() async {
        var waiting: CheckedContinuation<Track?, Never>?
        let player = RoomPlaybackTests.FakePlayer()
        var results: [Bool] = []
        var value = room()
        let playback = RoomPlayback(player: player, resolve: { ref in
            if ref == "sc:2" { return await withCheckedContinuation { waiting = $0 } }
            return makeTrack(ref, "A")
        }, serverNow: { 1000 }, ready: { _, ok in results.append(ok) })
        playback.follow(value)
        for _ in 0..<32 { await Task.yield() }
        XCTAssertNotNil(waiting)
        value.blend = nil
        value.rev += 1
        playback.follow(value)
        waiting?.resume(returning: makeTrack("sc:2", "A"))
        for _ in 0..<32 { await Task.yield() }
        XCTAssertTrue(results.isEmpty)
        XCTAssertFalse(player.calls.contains("prepare:sc:2"))
        playback.stop()
    }

    func testOldRoomCannotCommitDelayedPreparationInNewRoomWithSamePlanID() async {
        var delayed: CheckedContinuation<Track?, Never>?
        let player = RoomPlaybackTests.FakePlayer()
        var replies: [String] = []
        var count = 0
        let playback = RoomPlayback(player: player, resolve: { ref in
            if ref == "sc:2" {
                count += 1
                if count == 1 { return await withCheckedContinuation { delayed = $0 } }
            }
            return makeTrack(ref, "A")
        }, serverNow: { 1000 }, ready: { value, ok in
            if ok { replies.append(value.id) }
        })
        var value = room()
        playback.follow(value)
        for _ in 0..<32 { await Task.yield() }
        XCTAssertNotNil(delayed)
        value.id = "other"
        playback.follow(value)
        for _ in 0..<32 { await Task.yield() }
        delayed?.resume(returning: makeTrack("sc:2", "B"))
        for _ in 0..<32 { await Task.yield() }
        XCTAssertEqual(Set(replies), ["other"])
        XCTAssertEqual(player.calls.filter { $0 == "prepare:sc:2" }.count, 1)
        playback.stop()
    }

    private func file(_ url: URL, hz: Double) throws {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 8000, channels: 1))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 240000))
        pcm.frameLength = pcm.frameCapacity
        let samples = try XCTUnwrap(pcm.floatChannelData)[0]
        for i in 0..<Int(pcm.frameLength) {
            samples[i] = Float(0.01 * sin(2 * .pi * hz * Double(i) / 8000))
        }
        try AVAudioFile(forWriting: url, settings: format.settings).write(from: pcm)
    }

    func testEngineDiscardsPreparedBOnOfflineBeforeReturningForLocalA() async throws {
        let engine = PlaybackEngine.shared
        try XCTSkipIf(engine.current != nil || OfflineFlag.isOn, "Не заменять личную очередь и режим устройства")
        let value = room()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let first = dir.appendingPathComponent("one.wav"), second = dir.appendingPathComponent("two.wav")
        defer {
            engine.endRoom(value.id)
            OfflineFlag.set(false)
            try? FileManager.default.removeItem(at: dir)
        }
        try file(first, hz: 220)
        try file(second, hz: 330)
        let a = makeTrack("sc:1", "A", durationMs: 30000)
        let b = makeTrack("sc:2", "B", durationMs: 30000)
        let firstItem = AVPlayerItem(url: first)
        engine.play([a], at: 0, context: RoomContext.of(value.id), prepared: .init(ref: a.ref,
            playable: .init(source: .file(url: first, quality: ""), via: nil), item: firstItem))
        for _ in 0..<150 where firstItem.status == .unknown || engine.isOpening {
            try await Task.sleep(for: .milliseconds(20))
        }
        let preview = await engine.installRoomBlend(value, next: b,
            playable: .init(source: .file(url: second, quality: ""), via: nil, preview: true))
        XCTAssertFalse(preview)
        let ok = await engine.installRoomBlend(value, next: b,
            playable: .init(source: .file(url: second, quality: ""), via: nil))
        XCTAssertTrue(ok)
        XCTAssertTrue(engine.applyRoomBlend(value, now: 1000, held: true, force: false))
        OfflineFlag.set(true)
        engine.offlineChanged()
        OfflineFlag.set(false)
        XCTAssertFalse(engine.applyRoomBlend(value, now: 1000, held: true, force: false))
        XCTAssertEqual(engine.current?.ref, a.ref)
        XCTAssertFalse(engine.isPlaying)
    }

    func testRealNativePairPositionsAndRunsMutedThenHoldsAndReleases() async throws {
        var value = room()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let first = dir.appendingPathComponent("a.wav"), second = dir.appendingPathComponent("b.wav")
        try file(first, hz: 220)
        try file(second, hz: 330)
        let a = AVPlayerItem(url: first), b = AVPlayerItem(url: second)
        let player = AVQueuePlayer(items: [a]), output = AVQueuePlayer(items: [b])
        player.isMuted = true
        output.isMuted = true
        defer { player.pause(); output.pause() }
        for _ in 0..<150 where a.status == .unknown || b.status == .unknown {
            try await Task.sleep(for: .milliseconds(20))
        }
        let pair = RoomBlendDeck(room: value, plan: try XCTUnwrap(value.blend), first: a, second: b,
                                 output: output, track: makeTrack("sc:2", "B", durationMs: 30000), quality: "", hls: false)
        let ready = await pair.position(value)
        XCTAssertTrue(ready)
        XCTAssertEqual(output.rate, 0)
        XCTAssertEqual(output.currentTime().seconds, 1, accuracy: 0.1)
        value.blend = roomTestPlan("armed")
        let lengths = try XCTUnwrap(pair.lengths)
        let mix = try XCTUnwrap(value.blend?.frame(value, now: 28000, lengths: lengths, held: false))
        pair.sync(mix, now: 28000, force: false)
        for _ in 0..<100 where output.currentTime().seconds <= 4.02 { try await Task.sleep(for: .milliseconds(20)) }
        XCTAssertGreaterThan(output.currentTime().seconds, 4.02)
        XCTAssertEqual(output.rate, 1)
        let hold = try XCTUnwrap(value.blend?.frame(value, now: 28200, lengths: lengths, held: true))
        pair.sync(hold, now: 28200, force: false)
        XCTAssertEqual(output.rate, 0)
        pair.stop()
        XCTAssertNil(output.currentItem)
        XCTAssertTrue(player.currentItem === a)
    }
}
