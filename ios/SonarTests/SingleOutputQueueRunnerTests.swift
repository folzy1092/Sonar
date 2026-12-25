import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputQueueRunnerTests: XCTestCase {
    private let seconds: Int64 = 22
    private let rate: Int64 = 48_000
    private func fixture(count: Int) throws -> (URL, DownloadStore) {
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
                        planes[0][i] = Float(0.18 * sin(2 * .pi * Double(400 + index * 400) * t))
                        planes[1][i] = Float(0.18 * sin(2 * .pi * Double(600 + index * 400) * t))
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
}
#endif
