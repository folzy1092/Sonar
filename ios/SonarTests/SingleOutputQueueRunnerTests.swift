import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputQueueRunnerTests: XCTestCase {
    private let seconds: Int64 = 22
    private let rate: Int64 = 48_000
    private func fixture(count: Int, seekMarker: Bool = false) throws -> (URL, DownloadStore) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: Double(rate), channels: 2))
        var entries: [DownloadStore.Entry] = []
        for index in 0..<count {
            let track = makeTrack("sc:\(index + 1)", "synthetic", durationMs: Int(seconds * 1000))
            let name = DownloadStore.fileName(ref: track.ref, ext: "wav")
            let url = dir.appendingPathComponent(name)
            do {
                // Synthetic numeric stereo, bounded generation: no pre-baked fades or protected audio.
                let file = try AVAudioFile(forWriting: url, settings: format.settings)
                let b = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4096))
                let planes = try XCTUnwrap(b.floatChannelData)
                var frame: Int64 = 0
                while frame < seconds * rate {
                    let n = Int(min(4096, seconds * rate - frame))
                    b.frameLength = AVAudioFrameCount(n)
                    for i in 0..<n {
                        let t = Double(frame + Int64(i)) / Double(rate)
                        let marker = seekMarker && index == 0 && frame + Int64(i) >= 8 * rate ? 800 : 0
                        planes[0][i] = Float(0.18 * sin(2 * .pi * Double(400 + index * 400 + marker) * t))
                        planes[1][i] = Float(0.18 * sin(2 * .pi * Double(600 + index * 400 + marker) * t))
                    }
                    try file.write(from: b); frame += Int64(n)
                }
            }
            let attrs = try FileManager.default.attributesOfItem(atPath: url.path)
            let bytes = try XCTUnwrap((attrs[.size] as? NSNumber)?.int64Value)
            entries.append(.init(track: track, file: name, quality: "synthetic", bytes: bytes, cover: nil))
        }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        return (dir, DownloadStore(fetcher: FakeFetcher(body: Data()), directory: dir))
    }

    private func requests(_ overlaps: [Int64]) -> [SingleOutputQueueRunner.Request] {
        overlaps.enumerated().map { index, overlap in
            .init(ref: "sc:\(index + 1)", generation: UInt64(index + 1),
                  requirements: .init(rate: 1, liveBeatSync: false, liveRateOrPitchAutomation: false),
                  parameters: AudioTapParams.Values(), leveler: false, overlapToNext: overlap * rate)
        }
    }

    private func tone(_ plane: UnsafeMutablePointer<Float>, count: Int, hz: Double) -> Double {
        var re = 0.0, im = 0.0
        for i in 0..<count {
            let angle = Double(i) * 2 * .pi * hz / Double(rate)
            re += Double(plane[i]) * cos(angle); im += Double(plane[i]) * sin(angle)
        }
        return 2 * hypot(re, im) / Double(count)
    }

    func testFourLongSourcesWithSixEightTenSecondRealEnvelopesAndBoundedRefills() async throws {
        let (dir, store) = try fixture(count: 4); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering()
        let identity = r.identity
        try await r.start(requests([6, 8, 10, 0]))
        var frame: Int64 = 0
        var promoted: [String] = [], ended: [String] = []
        let duration = (4 * seconds - 24) * rate
        // The middle of each overlap must contain both independent frequencies on both channels,
        // with no cross-channel substitution or sudden zero windows through the long fades.
        let middleFrames: [Int64] = [19 * rate, 34 * rate, 47 * rate]
        var overlapChecks = 0
        while frame < duration {
            try await r.waitForPreparation()
            for count in try r.queuedCoverage() { XCTAssertLessThanOrEqual(count, 65_536) }
            let count = AVAudioFrameCount(min(2400, duration - frame))
            let block = try r.renderOffline(frames: count)
            let planes = try XCTUnwrap(block.floatChannelData)
            for channel in 0..<2 {
                for offset in stride(from: 0, to: Int(count), by: 240) where offset + 240 <= Int(count) && frame + Int64(offset) >= 1200 {
                    let energy = (offset..<(offset+240)).reduce(0.0) { $0 + Double(planes[channel][$1]) * Double(planes[channel][$1]) }
                    XCTAssertGreaterThan(sqrt(energy / 240), 0.012, "Unexpected quiet mixed window at \(frame+Int64(offset))")
                }
            }
            if let index = middleFrames.firstIndex(of: frame), count == 2400 {
                for channel in 0..<2 {
                    let a = Double(400 + index * 400 + channel * 200)
                    let b = a + 400
                    XCTAssertGreaterThan(tone(planes[channel], count: Int(count), hz: a), 0.04)
                    XCTAssertGreaterThan(tone(planes[channel], count: Int(count), hz: b), 0.04)
                    XCTAssertLessThan(tone(planes[channel], count: Int(count), hz: a + (channel == 0 ? 200 : -200)), 0.02)
                }
                overlapChecks += 1
            }
            frame += Int64(count)
            for event in try await r.step() {
                switch event {
                case let .promoted(lease): promoted.append(lease.source.ref)
                case let .ended(lease): ended.append(lease.source.ref)
                case .nextPreparationFailed: XCTFail("Unexpected candidate rejection")
                }
            }
            XCTAssertEqual(r.identity, identity)
        }
        XCTAssertEqual(overlapChecks, 3)
        XCTAssertEqual(promoted, ["sc:2", "sc:3", "sc:4"])
        XCTAssertEqual(ended, ["sc:4"])
        XCTAssertEqual(r.state, .ended)
        XCTAssertFalse(r.nativeOutputActive)
        XCTAssertTrue(r.stopObservation.quiescent)
    }

    func testUncommittedCancellationKeepsCurrentGraphAndDrySourceRunning() async throws {
        let (dir, store) = try fixture(count: 2); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering()
        try await r.start(requests([6, 0]))
        try await r.waitForPreparation()
        r.holdPrefixForTesting = true // a slow B decode must not block active refill
        let identity = r.identity
        var frame: Int64 = 0
        // Render over TWO native lookahead windows while B prefix is deliberately suspended.
        for _ in 0..<48 {
            let block = try r.renderOffline(frames: 2400)
            let p = try XCTUnwrap(block.floatChannelData)
            XCTAssertGreaterThan(tone(p[0], count: 2400, hz: 400), 0.09)
            let events = try await r.step()
            XCTAssertTrue(events.isEmpty)
            XCTAssertEqual(r.identity, identity)
            frame += 2400
        }
        try await r.cancelNext()
        r.holdPrefixForTesting = false
        var ended: [String] = []
        while frame < seconds * rate {
            let n = AVAudioFrameCount(min(2400, seconds * rate - frame))
            let block = try r.renderOffline(frames: n)
            if frame >= 16 * rate {
                let p = try XCTUnwrap(block.floatChannelData)
                XCTAssertGreaterThan(tone(p[0], count: Int(n), hz: 400), 0.09)
                XCTAssertLessThan(tone(p[0], count: Int(n), hz: 800), 0.02)
            }
            frame += Int64(n)
            for event in try await r.step() {
                switch event {
                case .promoted: XCTFail("Cancelled reservation became audible")
                case let .ended(lease): ended.append(lease.source.ref)
                case .nextPreparationFailed: break
                }
            }
            XCTAssertEqual(r.identity, identity)
        }
        XCTAssertEqual(ended, ["sc:1"])
    }

    func testPreparationCannotStartWithoutSynchronousCommitAndStopFencesIt() async throws {
        let (dir, store) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering()
        try await r.prepare(requests([0]))
        XCTAssertEqual(r.state, .prepared)
        XCTAssertFalse(r.nativeOutputActive)
        XCTAssertFalse(r.nativeStartConfirmed)
        XCTAssertTrue(r.stopObservation.quiescent, "Value staging must not queue/schedule native audio")
        XCTAssertThrowsError(try r.renderOffline(frames: 2400))
        r.stop()
        XCTAssertTrue(r.stopObservation.quiescent)
        XCTAssertThrowsError(try r.startPrepared())
    }

    func testMissedRefillFailsWithoutSeekingOrFakePromotion() async throws {
        let (dir, store) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering()
        try await r.start(requests([0]))
        // Advance the actual graph without refilling beyond its bounded initial horizon.
        for _ in 0..<13 { _ = try r.renderOffline(frames: 4096) }
        do { _ = try await r.step(); XCTFail("Underrun was presented as progress") }
        catch SingleOutputGraphCoordinator.Failure.underflow { }
        XCTAssertEqual(r.state, .failed)
        XCTAssertTrue(r.stopObservation.quiescent)
        XCTAssertTrue(r.eventsBeforeFailure.isEmpty)
    }
    /// Drive only actual rendered frames, one bounded refill at a time.
    private func render(_ r: SingleOutputQueueRunner, frames: Int64) async throws -> [SingleOutputQueueRunner.Event] {
        var advanced: Int64 = 0
        var events: [SingleOutputQueueRunner.Event] = []
        while advanced < frames {
            try await r.waitForPreparation()
            let count = AVAudioFrameCount(min(frames - advanced, 2400))
            _ = try r.renderOffline(frames: count)
            events += try await r.step()
            advanced += Int64(count)
        }
        return events
    }

    func testPauseAndResumeKeepsQueueAndClockBeforeDuringAfterTransition() async throws {
        let (dir, store) = try fixture(count: 2); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering(); try await r.start(requests([6, 0]))
        let identity = r.identity
        var all: [SingleOutputQueueRunner.Event] = []
        for (advance, expectedRef, expectedFrame) in [(rate, "sc:1", rate), (17 * rate, "sc:1", 18 * rate),
                                                     (5 * rate, "sc:2", 7 * rate)] {
            all += try await render(r, frames: advance)
            let before = try XCTUnwrap(r.position)
            let queued = r.queuedRequests.map(\.ref)
            XCTAssertEqual(before.lease.source.ref, expectedRef)
            XCTAssertEqual(before.mediaFrame, expectedFrame)
            all += try await r.pause()
            XCTAssertEqual(r.state, .paused); XCTAssertTrue(r.isPaused)
            XCTAssertEqual(r.position, before)
            XCTAssertEqual(r.queuedRequests.map(\.ref), queued)
            XCTAssertFalse(r.stopObservation.quiescent)
            XCTAssertThrowsError(try r.renderOffline(frames: 2400))
            let pausedEvents = try await r.step()
            XCTAssertTrue(pausedEvents.isEmpty)
            XCTAssertEqual(r.position, before)
            try r.resume()
            XCTAssertEqual(r.state, .running)
            XCTAssertEqual(r.position, before)
            XCTAssertEqual(r.identity, identity)
        }
        XCTAssertEqual(all.compactMap { event -> String? in if case let .promoted(lease) = event { return lease.source.ref }; return nil }, ["sc:2"])
        XCTAssertTrue(r.nativeOutputActive)
    }

    func testPauseAndExplicitSeekFenceAStalledUnadmittedPrefix() async throws {
        let (dir, store) = try fixture(count: 2); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering(); try await r.start(requests([6, 0]))
        try await r.waitForPreparation()
        r.holdPrefixForTesting = true
        _ = try r.renderOffline(frames: 2400)
        _ = try await r.step() // B reserved and its background prefix deliberately stalled
        let before = try XCTUnwrap(r.position)
        _ = try await r.pause() // cannot wait on B's held worker
        XCTAssertEqual(r.position, before)
        XCTAssertEqual(r.state, .paused)
        let plan = try await r.stopForSeek(to: 3 * rate, expected: before.lease, generation: 30)
        XCTAssertEqual(plan.requests.map(\.ref), ["sc:1", "sc:2"])
        XCTAssertTrue(plan.oldStop.quiescent)
        XCTAssertEqual(r.state, .stopped)
        XCTAssertFalse(r.nativeOutputActive)
        r.holdPrefixForTesting = false
        let new = try SingleOutputQueueRunner(store: store); defer { new.stop() }
        try new.enableOfflineRendering(); try await new.prepare(plan); try new.startPrepared()
        let next = try await render(new, frames: 4800)
        XCTAssertTrue(next.isEmpty)
        XCTAssertEqual(new.position?.mediaFrame, 3 * rate + 4800)
        XCTAssertNotEqual(new.position?.lease.graph, before.lease.graph)
        XCTAssertFalse(r.nativeOutputActive)
    }

    func testSeekGenerationMustExceedEveryQueuedGenerationBeforeAnyStop() async throws {
        let (dir, store) = try fixture(count: 3); defer { try? FileManager.default.removeItem(at: dir) }
        let r = try SingleOutputQueueRunner(store: store); defer { r.stop() }
        try r.enableOfflineRendering(); try await r.start(requests([6, 8, 0]))
        _ = try await render(r, frames: 4800)
        let before = try XCTUnwrap(r.position)
        let identity = r.identity
        XCTAssertTrue(r.nativeStartConfirmed)
        XCTAssertEqual(before.lease.source.generation, 1)
        XCTAssertEqual(r.maximumQueuedSourceGeneration, 3)
        for invalid in [UInt64(1), 2, 3] { // current, prepared/incoming, and future tail
            do {
                _ = try await r.stopForSeek(to: rate, expected: before.lease, generation: invalid)
                XCTFail("Colliding or older generation granted a destructive seek")
            } catch SingleOutputQueueRunner.Failure.invalidSeek { }
            XCTAssertEqual(r.state, .running)
            XCTAssertEqual(r.identity, identity)
            XCTAssertEqual(r.position, before)
            XCTAssertEqual(r.queuedRequests.map(\.generation), [2, 3])
            XCTAssertTrue(r.nativeOutputActive)
            XCTAssertFalse(r.stopObservation.quiescent)
        }
        // Actual native schedules, not only the cached cursor, keep playing the same track.
        let block = try r.renderOffline(frames: 2400)
        let channels = try XCTUnwrap(block.floatChannelData)
        XCTAssertGreaterThan(tone(channels[0], count: 2400, hz: 400), 0.07)
        let events = try await r.step()
        XCTAssertTrue(events.isEmpty)
        XCTAssertEqual(r.position?.lease, before.lease)
        XCTAssertEqual(r.position?.mediaFrame, before.mediaFrame + 2400)
        let plan = try await r.stopForSeek(to: rate, expected: before.lease, generation: 4)
        XCTAssertTrue(plan.oldStop.quiescent)
        XCTAssertFalse(r.nativeStartConfirmed)
        XCTAssertEqual(plan.requests.map(\.generation), [4, 2, 3])
        XCTAssertEqual(Set(plan.requests.map(\.generation)).count, plan.requests.count)
    }

    func testExplicitSeekDuringAndAfterPromotionRebuildsOnceAndKeepsQueue() async throws {
        let (dir, store) = try fixture(count: 3, seekMarker: true); defer { try? FileManager.default.removeItem(at: dir) }
        let original = try SingleOutputQueueRunner(store: store); defer { original.stop() }
        try original.enableOfflineRendering(); try await original.start(requests([6, 8, 0]))
        _ = try await render(original, frames: 18 * rate) // A/B overlap, A still logical owner
        let oldA = try XCTUnwrap(original.position?.lease)
        XCTAssertEqual(oldA.source.ref, "sc:1")
        let seek = try await original.stopForSeek(to: 12 * rate, expected: oldA, generation: 90)
        XCTAssertFalse(seek.wasPaused)
        XCTAssertEqual(seek.requests.map(\.ref), ["sc:1", "sc:2", "sc:3"])
        XCTAssertEqual(seek.requests.map(\.generation), [90, 2, 3])
        XCTAssertTrue(seek.oldStop.quiescent); XCTAssertTrue(original.stopObservation.quiescent)
        XCTAssertFalse(original.nativeOutputActive); XCTAssertEqual(original.state, .stopped)

        let rebuilt = try SingleOutputQueueRunner(store: store); defer { rebuilt.stop() }
        try rebuilt.enableOfflineRendering(); try await rebuilt.prepare(seek)
        XCTAssertFalse(rebuilt.nativeOutputActive); XCTAssertTrue(rebuilt.stopObservation.quiescent)
        XCTAssertEqual(rebuilt.state, .prepared)
        XCTAssertEqual(rebuilt.position?.mediaFrame, 12 * rate)
        XCTAssertNotEqual(rebuilt.position?.lease.graph, oldA.graph)
        XCTAssertNotEqual(rebuilt.position?.lease.source.identity, oldA.source.identity)
        XCTAssertNotEqual(rebuilt.identity, original.identity)
        let reuse = try SingleOutputQueueRunner(store: store); defer { reuse.stop() }
        do { try await reuse.prepare(seek); XCTFail("Consumed seek plan was replayed") }
        catch SingleOutputQueueRunner.Failure.seekPlanConsumed { }
        try rebuilt.startPrepared()
        XCTAssertFalse(original.nativeOutputActive); XCTAssertTrue(rebuilt.nativeOutputActive)
        // Independent source-region marker: 12s starts AFTER the 8s frequency boundary.
        _ = try rebuilt.renderOffline(frames: 2400); _ = try await rebuilt.step()
        let block = try rebuilt.renderOffline(frames: 2400)
        let signal = try XCTUnwrap(block.floatChannelData)
        XCTAssertGreaterThan(tone(signal[0], count: 2400, hz: 1200), 0.07)
        XCTAssertLessThan(tone(signal[0], count: 2400, hz: 400), 0.025)
        _ = try await rebuilt.step()
        XCTAssertEqual(rebuilt.position?.mediaFrame, 12 * rate + 4800)
        // A stale pre-seek UI event must not stop or seek the new graph.
        do { _ = try await rebuilt.stopForSeek(to: 0, expected: oldA, generation: 91); XCTFail("Stale source lease accepted") }
        catch SingleOutputQueueRunner.Failure.staleWork { }
        XCTAssertTrue(rebuilt.nativeOutputActive)
        let events = try await render(rebuilt, frames: 10 * rate - 4800)
        XCTAssertEqual(events.compactMap { event -> String? in if case let .promoted(lease) = event { return lease.source.ref }; return nil }, ["sc:2"])
        let b = try XCTUnwrap(rebuilt.position?.lease)
        XCTAssertEqual(b.source.ref, "sc:2")
        XCTAssertEqual(rebuilt.position?.mediaFrame, 6 * rate)
        // The current B generation is 2, C is 3, but retired sought A had 90.
        // A generation below that high-water mark cannot be reused after promotion.
        XCTAssertEqual(rebuilt.maximumQueuedSourceGeneration, 90)
        for invalid in [UInt64(3), 4, 90] {
            do { _ = try await rebuilt.stopForSeek(to: 0, expected: b, generation: invalid); XCTFail("Old generation accepted after promotion") }
            catch SingleOutputQueueRunner.Failure.invalidSeek { }
            XCTAssertTrue(rebuilt.nativeOutputActive)
            XCTAssertEqual(rebuilt.position?.lease, b)
        }
        _ = try await rebuilt.pause()
        // A paused seek near EOF uses a dry first tail and a staged B prefix. It does NOT
        // start a graph until the caller explicitly admits the prepared runner.
        let tail = try await rebuilt.stopForSeek(to: seconds * rate - 1200, expected: b, generation: 92)
        XCTAssertTrue(tail.wasPaused)
        XCTAssertEqual(tail.requests.map(\.ref), ["sc:2", "sc:3"])
        XCTAssertEqual(tail.requests.map(\.generation), [92, 3])
        XCTAssertTrue(tail.oldStop.quiescent); XCTAssertFalse(rebuilt.nativeOutputActive)
        let next = try SingleOutputQueueRunner(store: store); defer { next.stop() }
        try next.enableOfflineRendering(); try await next.prepare(tail)
        XCTAssertEqual(next.state, .prepared); XCTAssertFalse(next.nativeOutputActive)
        XCTAssertEqual(next.position?.mediaFrame, seconds * rate - 1200)
        try next.startPrepared()
        XCTAssertFalse(rebuilt.nativeOutputActive)
        let tailEvents = try await render(next, frames: 2400)
        XCTAssertEqual(tailEvents.compactMap { event -> String? in if case let .promoted(lease) = event { return lease.source.ref }; return nil }, ["sc:3"])
        XCTAssertEqual(next.position?.mediaFrame, 1200)
        XCTAssertTrue(next.nativeOutputActive)
    }

}
#endif
