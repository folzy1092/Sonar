import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputGraphCoordinatorTests: XCTestCase {
    private typealias Coordinator = SingleOutputGraphCoordinator
    private typealias Source = SingleOutputQueueTimeline.Source
    private typealias Lease = SingleOutputQueueTimeline.Lease
    private typealias Chunk = SingleOutputPCMChunk
    private let requirements = SingleOutputSourceFeed.Requirements(rate: 1, liveBeatSync: false, liveRateOrPitchAutomation: false)

    private func testStore(_ dir: URL) throws -> DownloadStore {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        var entries: [DownloadStore.Entry] = []
        for index in 0..<4 {
            let track = makeTrack("sc:\(index + 1)", "synthetic", durationMs: 125)
            let name = DownloadStore.fileName(ref: track.ref, ext: "wav")
            let url = dir.appendingPathComponent(name)
            let b = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 6_000))
            b.frameLength = 6_000
            let planes = try XCTUnwrap(b.floatChannelData)
            for i in 0..<6_000 {
                let attack = index > 0 ? min(1.0, Double(i) / 1199) : 1
                let release = index < 3 ? min(1.0, Double(5999 - i) / 1199) : 1
                let gain = 0.18 * min(attack, release)
                planes[0][i] = Float(gain * sin(2 * .pi * Double(400 + index * 400) * Double(i) / 48_000))
                planes[1][i] = Float(gain * sin(2 * .pi * Double(800 + index * 400) * Double(i) / 48_000))
            }
            // File closed before indexing, no network fetch. All source samples are synthesized above.
            do { let f = try AVAudioFile(forWriting: url, settings: format.settings); try f.write(from: b) }
            let bytes = try XCTUnwrap((FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value)
            entries.append(.init(track: track, file: name, quality: "synthetic", bytes: bytes, cover: nil))
        }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        return DownloadStore(fetcher: FakeFetcher(body: Data()), directory: dir)
    }

    private func open(_ store: DownloadStore, index: Int, generation: UInt64? = nil,
                      startFrame: Int64 = 0) async throws -> SingleOutputSourceFeed {
        try await SingleOutputSourceFeed.open(store: store, ref: "sc:\(index + 1)",
            generation: generation ?? UInt64(index + 1), startFrame: startFrame, requirements: requirements,
            parameters: AudioTapParams.Values(), leveler: false)
    }

    private func chunks(_ feed: SingleOutputSourceFeed, lease: Lease) async throws -> [Chunk] {
        try await feed.bind(to: lease)
        var result: [Chunk] = []
        while let block = try await feed.read(expected: lease, maxFrames: 1200) { result.append(block) }
        return result
    }

    private func temp() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    func testFourSourcesPromoteWithOneNativeIdentityAndNoQuietMixedWindows() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try testStore(dir)
        let c = try Coordinator()
        defer { c.stop() }
        try c.enableOfflineRendering()
        let identity = c.identity
        let first = try await open(store, index: 0)
        var active = try c.prepareFirst(first.source)
        let original = try await chunks(first, lease: active)
        for b in original {
            try c.append(b, to: active)
        }
        try c.seal(active)
        var rendered = 0
        for index in 1...3 {
            let nextStart = Int64(index * 4800)
            let outgoingEnd = nextStart + 1200
            let feed = try await open(store, index: index)
            let incoming = try c.reserveNext(feed.source, expectedActive: active, at: nextStart)
            let prepared = try await chunks(feed, lease: incoming)
            XCTAssertThrowsError(try c.admit(outgoing: active, incoming: incoming, end: outgoingEnd, prepared: original))
            XCTAssertThrowsError(try c.append(prepared[0], to: incoming)) // no audible B before admission
            XCTAssertThrowsError(try c.admit(outgoing: active, incoming: incoming, end: outgoingEnd,
                                             prepared: [prepared[0]])) // overlap only, no post-overlap coverage
            _ = try c.admit(outgoing: active, incoming: incoming, end: outgoingEnd, prepared: prepared)
            try c.seal(incoming)
            if index == 1 { try c.start() }
            while rendered < Int(outgoingEnd) {
                let block = try c.renderOffline(frames: 1200)
                let planes = try XCTUnwrap(block.floatChannelData)
                for offset in stride(from: 0, to: 1200, by: 240) where rendered + offset >= 1200 {
                    for channel in 0..<2 {
                        let energy = (offset..<(offset + 240)).reduce(0.0) {
                            $0 + Double(planes[channel][$1]) * Double(planes[channel][$1])
                        }
                        XCTAssertGreaterThan(sqrt(energy / 240), 0.008)
                    }
                }
                rendered += Int(block.frameLength)
                let update = try c.poll()
                if rendered == Int(outgoingEnd) {
                    XCTAssertEqual(update.promotion?.active, incoming)
                    XCTAssertEqual(update.promotion?.retired, active)
                    XCTAssertEqual(c.position?.mediaFrame, 1200)
                } else { XCTAssertNil(update.promotion) }
                XCTAssertNil(update.naturalEnd)
                XCTAssertEqual(c.identity, identity)
                XCTAssertTrue(c.isRunning)
            }
            XCTAssertThrowsError(try c.append(prepared[0], to: active))
            active = incoming
        }
        while rendered < 20_400 {
            rendered += Int(try c.renderOffline(frames: 1200).frameLength)
            let event = try c.poll()
            XCTAssertNil(event.promotion)
            XCTAssertEqual(event.naturalEnd, rendered == 20_400 ? active : nil)
        }
        XCTAssertNil(try c.poll().naturalEnd)
        XCTAssertThrowsError(try c.reserveNext(first.source, expectedActive: active, at: 20_400))
    }

    func testFeedCannotRelabelDuplicateSourceOrReuseCancelledLease() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try testStore(dir)
        let first = try await open(store, index: 0, generation: 1)
        let duplicate = try await open(store, index: 0, generation: 1)
        XCTAssertNotEqual(first.source, duplicate.source)
        let c = try Coordinator(); defer { c.stop() }
        let active = try c.prepareFirst(first.source)
        do { try await duplicate.bind(to: active); XCTFail("Duplicate ref relabeled as another file-open") }
        catch SingleOutputSourceFeed.Failure.staleLease { }
        try await first.bind(to: active)
        let block = try await first.read(expected: active, maxFrames: 1200)
        let actual = try XCTUnwrap(block)
        XCTAssertEqual(actual.lease, active)
        XCTAssertEqual(actual.startFrame, 0)
        XCTAssertEqual(actual.frameCount, 1200)
        XCTAssertTrue(actual.left.allSatisfy(\.isFinite))
        XCTAssertNotEqual(actual.left, actual.right)
        let position = try await first.decodedPosition(expected: active)
        XCTAssertEqual(position, 1200)
        try c.append(actual, to: active)
        XCTAssertThrowsError(try c.append(actual, to: active)) // replay has wrong media cursor
        await first.cancel()
        do { _ = try await first.read(expected: active); XCTFail("Cancelled feed continued") }
        catch SingleOutputSourceFeed.Failure.invalidated { }
    }

    func testFeedRejectsMissingTruncatedWrongModeAndRemovedDownloads() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try testStore(dir)
        do { _ = try await open(store, index: 4); XCTFail("Unknown ref admitted") }
        catch SingleOutputSourceFeed.Failure.ineligibleSource { }
        do {
            _ = try await SingleOutputSourceFeed.open(store: store, ref: "sc:1", generation: 1,
                requirements: .init(rate: 1.01, liveBeatSync: false, liveRateOrPitchAutomation: false),
                parameters: AudioTapParams.Values(), leveler: false)
            XCTFail("Unsupported playback speed admitted")
        } catch SingleOutputSourceFeed.Failure.unsupportedPlayback { }
        let url = try XCTUnwrap(store.localURL("sc:2"))
        try Data([0, 1, 2, 3]).write(to: url)
        do { _ = try await open(store, index: 1); XCTFail("Mismatched indexed byte length admitted") }
        catch SingleOutputSourceFeed.Failure.ineligibleSource { }
        let indexed = try XCTUnwrap(store.localURL("sc:3"))
        let replaced = try await open(store, index: 2)
        let replacementData = try Data(contentsOf: indexed)
        // Atomic replacement retains byte count but changes file identity.
        try replacementData.write(to: indexed, options: .atomic)
        let replacementCoordinator = try Coordinator(); defer { replacementCoordinator.stop() }
        let oldLease = try replacementCoordinator.prepareFirst(replaced.source)
        try await replaced.bind(to: oldLease)
        do { _ = try await replaced.read(expected: oldLease); XCTFail("Replaced file was treated as the original source") }
        catch SingleOutputSourceFeed.Failure.ineligibleSource { }
        let feed = try await open(store, index: 0)
        let c = try Coordinator(); defer { c.stop() }
        let lease = try c.prepareFirst(feed.source)
        try await feed.bind(to: lease)
        store.remove("sc:1")
        do { _ = try await feed.read(expected: lease); XCTFail("Removed download continued decoding") }
        catch SingleOutputSourceFeed.Failure.ineligibleSource { }
    }

    func testPauseBeforeAndInsideHandoffAndAtPromotionPreservesSchedules() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try testStore(dir)
        let c = try Coordinator(); defer { c.stop() }
        try c.enableOfflineRendering()
        let identity = c.identity
        let aFeed = try await open(store, index: 0), bFeed = try await open(store, index: 1)
        let a = try c.prepareFirst(aFeed.source)
        for chunk in try await chunks(aFeed, lease: a) { try c.append(chunk, to: a) }
        try c.seal(a)
        let b = try c.reserveNext(bFeed.source, expectedActive: a, at: 4800)
        _ = try c.admit(outgoing: a, incoming: b, end: 6000, prepared: try await chunks(bFeed, lease: b))
        try c.seal(b); try c.start()
        _ = try c.renderOffline(frames: 2400)
        for (frame, remaining) in [(2400, 3000), (5400, 600)] {
            let update = try c.pause()
            XCTAssertNil(update.promotion); XCTAssertNil(update.naturalEnd)
            XCTAssertTrue(c.isPaused)
            XCTAssertFalse(c.positionNeedsReconciliation) // manual/offline evidence is exact
            XCTAssertFalse(c.pausedOwnerUncertain)
            XCTAssertFalse(c.stopObservation.quiescent, "Paused graph still owns queued schedules")
            XCTAssertEqual(c.position?.lease, a)
            XCTAssertEqual(c.position?.mediaFrame, Int64(frame))
            XCTAssertThrowsError(try c.poll())
            XCTAssertThrowsError(try c.renderOffline(frames: 1200))
            XCTAssertEqual(try c.renderCursor(), Int64(frame))
            try c.resume()
            XCTAssertEqual(c.position?.mediaFrame, Int64(frame))
            XCTAssertEqual(c.identity, identity)
            let block = try c.renderOffline(frames: AVAudioFrameCount(remaining))
            let planes = try XCTUnwrap(block.floatChannelData)
            for channel in 0..<2 {
                // Native resumed PCM has real energy, not a cursor-only success.
                let power = (0..<Int(block.frameLength)).reduce(0.0) { $0 + pow(Double(planes[channel][$1]), 2) }
                XCTAssertGreaterThan(sqrt(power / Double(block.frameLength)), 0.008)
            }
        }
        // No poll yet at 6000; the pause command itself must observe the promotion once.
        let boundary = try c.pause()
        XCTAssertEqual(boundary.promotion?.active, b)
        XCTAssertEqual(boundary.promotion?.retired, a)
        XCTAssertEqual(c.position?.mediaFrame, 1200)
        XCTAssertFalse(c.canReserveNext, "retirement is still fenced while frozen")
        try c.resume()
        XCTAssertNil(try c.poll().promotion)
        XCTAssertTrue(c.canReserveNext)
        XCTAssertEqual(c.identity, identity)
    }

    func testLivePauseAllowanceNeverFabricatesPromotionOrSelectsAmbiguousOwner() {
        let live = SingleOutputPauseEvidence(lowerBound: 5400, upperAcceptanceBound: 6100, exactManual: false)
        XCTAssertTrue(Coordinator.pauseMayCrossBoundary(live, boundary: 6000))
        XCTAssertFalse(Coordinator.pauseMayCrossBoundary(live, boundary: 6200))
        XCTAssertFalse(Coordinator.pauseMayCrossBoundary(live, boundary: 5300))
        let exact = SingleOutputPauseEvidence(lowerBound: 5400, upperAcceptanceBound: 5400, exactManual: true)
        XCTAssertFalse(Coordinator.pauseMayCrossBoundary(exact, boundary: 6000))
    }

    func testRebuiltGraphMapsNonzeroMediaOriginAndActualEOF() async throws {
        let dir = try temp(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try testStore(dir)
        let old = try Coordinator(); defer { old.stop() }
        let original = try await open(store, index: 0)
        let oldLease = try old.prepareFirst(original.source)
        let oldChunks = try await chunks(original, lease: oldLease)
        old.stop()
        XCTAssertTrue(old.stopObservation.quiescent)
        let graph = try Coordinator(); defer { graph.stop() }
        try graph.enableOfflineRendering()
        let target: Int64 = 2300
        let feed = try await open(store, index: 0, generation: 90, startFrame: target)
        let lease = try graph.prepareFirst(feed.source, mediaFrame: target)
        let prepared = try await chunks(feed, lease: lease)
        XCTAssertEqual(prepared.first?.startFrame, target)
        XCTAssertNotEqual(lease.graph, oldLease.graph)
        XCTAssertEqual(graph.position?.mediaFrame, target)
        XCTAssertThrowsError(try graph.append(oldChunks[0], to: lease))
        for chunk in prepared { try graph.append(chunk, to: lease) }
        try graph.seal(lease); try graph.start()
        _ = try graph.renderOffline(frames: 1200)
        XCTAssertNil(try graph.poll().naturalEnd)
        XCTAssertEqual(graph.position?.mediaFrame, target + 1200)
        _ = try graph.renderOffline(frames: 2500)
        XCTAssertEqual(try graph.poll().naturalEnd, lease)
        XCTAssertEqual(graph.position?.mediaFrame, 6000)
    }

}
#endif
