import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputPlaybackAdapterTests: XCTestCase {
    private typealias Adapter = SingleOutputPlaybackAdapter
    private typealias Runner = SingleOutputQueueRunner
    private let rate: Int64 = 48_000
    private let seconds: Int64 = 3

    @MainActor private final class QueueGate {
        var identity = Adapter.QueueIdentity(queueID: 1, generation: 1)
        var sessionReady = true
    }
    private func fixture(count: Int) throws -> (URL, DownloadStore, [URL]) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: Double(rate), channels: 2))
        var entries: [DownloadStore.Entry] = [], urls: [URL] = []
        for index in 0..<count {
            let track = makeTrack("sc:\(index+1)", "synthetic", durationMs: Int(seconds * 1000))
            let name = DownloadStore.fileName(ref: track.ref, ext: "wav")
            let url = dir.appendingPathComponent(name)
            do {
                // Synthetic numeric stereo fixture only. No protected audio, fetched content,
                // fake clock, or fabricated AVPlayerItem is used to establish output.
                let file = try AVAudioFile(forWriting: url, settings: format.settings)
                let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4096))
                let planes = try XCTUnwrap(buffer.floatChannelData)
                var frame: Int64 = 0
                while frame < seconds * rate {
                    let n = Int(min(4096, seconds * rate - frame))
                    buffer.frameLength = AVAudioFrameCount(n)
                    for i in 0..<n {
                        let t = Double(frame + Int64(i)) / Double(rate)
                        planes[0][i] = Float(0.18 * sin(2 * .pi * Double(400 + index * 400) * t))
                        planes[1][i] = Float(0.18 * sin(2 * .pi * Double(600 + index * 400) * t))
                    }
                    try file.write(from: buffer); frame += Int64(n)
                }
            }
            let bytes = try XCTUnwrap((FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value)
            entries.append(.init(track: track, file: name, quality: "synthetic", bytes: bytes, cover: nil))
            urls.append(url)
        }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        return (dir, DownloadStore(fetcher: FakeFetcher(body: Data()), directory: dir), urls)
    }
    private func requests(_ overlaps: [Int64]) -> [Runner.Request] {
        overlaps.enumerated().map { index, overlap in
            .init(ref: "sc:\(index+1)", generation: UInt64(index+1),
                  requirements: .init(rate: 1, liveBeatSync: false, liveRateOrPitchAutomation: false),
                  parameters: AudioTapParams.Values(), leveler: false, overlapToNext: overlap * rate)
        }
    }
    private func adapter(store: DownloadStore, gate: QueueGate) throws -> (Adapter, AVQueuePlayer, AVQueuePlayer) {
        let first = AVQueuePlayer(), second = AVQueuePlayer()
        let hooks = SingleOutputNativeBackendCommands.Hooks(prepared: { _, _ in nil },
            start: { _, _, _ in throw Adapter.Failure.wrongState }, isCurrent: { _, _ in false },
            fenceGapless: { _, _, _ in throw Adapter.Failure.wrongState },
            fence: { _ in XCTFail("unowned native backend must not receive stop command") },
            pendingWorkFenced: { true }, roomSyncFenced: { true })
        let native = try SingleOutputNativeBackendCommands(backend: .nativePlayer, first: first, second: second, hooks: hooks)
        let room = try SingleOutputNativeBackendCommands(backend: .room, first: first, second: second, hooks: hooks)
        let adapter = try Adapter(store: store, native: native, room: room, isQueueCurrent: { $0 == gate.identity },
                                  audioSessionReady: { _, _ in gate.sessionReady })
        return (adapter, first, second)
    }
    private func tone(_ plane: UnsafeMutablePointer<Float>, count: Int, hz: Double) -> Double {
        var re = 0.0, im = 0.0
        for i in 0..<count {
            let angle = Double(i) * 2 * .pi * hz / Double(rate)
            re += Double(plane[i]) * cos(angle); im += Double(plane[i]) * sin(angle)
        }
        return 2 * hypot(re, im) / Double(count)
    }
    private func stop(_ adapter: Adapter) {
        if let owner = adapter.owner { _ = try? adapter.invalidate(in: adapter.environment, owner: owner, reason: .explicitStop) }
    }

    func testRealRunnerAdmissionRefusesActualNonemptyNativeQueueThenPublishesRealPromotionAndEnd() async throws {
        let (dir, store, urls) = try fixture(count: 2); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, native, standby) = try adapter(store: store, gate: gate)
        defer { stop(a); native.removeAllItems(); standby.removeAllItems() }
        a.enableOfflineRenderingForNextPreparation()
        let token = try await a.prepareGraph(gate.identity, requests: requests([1, 0]))
        XCTAssertNil(a.owner)
        XCTAssertEqual(a.phase, .idle)
        // Real local asset in real AVQueuePlayer. It is not played; its presence proves that
        // paused/nonplaying is insufficient to admit the other backend. Do not auto-remove it.
        let item = AVPlayerItem(url: urls[0])
        XCTAssertTrue(native.canInsert(item, after: nil))
        native.insert(item, after: nil)
        XCTAssertThrowsError(try a.startGraph(token)) { error in
            XCTAssertEqual(error as? SingleOutputCommandDispatcher.Failure, .unownedOutputNotQuiescent(.nativePlayer))
        }
        XCTAssertTrue(native.currentItem === item)
        XCTAssertNil(a.owner)
        native.removeAllItems()
        let session = try a.startGraph(token)
        XCTAssertTrue(try a.graphNativeOutputActive(session))
        XCTAssertNil(a.snapshot?.position) // startup alone is not a measured native clock
        XCTAssertEqual(a.snapshot?.status, .waiting)
        let preRender = try await a.stepGraph(session)
        XCTAssertEqual(preRender.snapshot.status, .waiting)
        XCTAssertNil(preRender.snapshot.position)
        let identity = try a.graphIdentity(session)
        var events: [Adapter.Event] = [], observedUpdates = 0, lastFrames: [UInt64: Int64] = [:]
        a.onUpdate = { _ in observedUpdates += 1 }
        defer { a.onUpdate = nil }
        var frame: Int64 = 0, overlapChecks = 0
        var firstTrackPosition: Adapter.TrackPosition?
        let end = (seconds * 2 - 1) * rate
        while frame < end {
            try await a.waitForPreparation(session)
            let n = AVAudioFrameCount(min(2400, end - frame))
            let buffer = try a.renderOffline(session, frames: n)
            let planes = try XCTUnwrap(buffer.floatChannelData)
            XCTAssertEqual(buffer.frameLength, n)
            // Every 5 ms numeric mixed window must have signal in both channels after startup.
            for channel in 0..<2 {
                for offset in stride(from: 0, to: Int(n), by: 240) where offset + 240 <= Int(n) && frame + Int64(offset) >= 1200 {
                    let square = (offset..<(offset+240)).reduce(0.0) { $0 + Double(planes[channel][$1]) * Double(planes[channel][$1]) }
                    XCTAssertGreaterThan(sqrt(square/240), 0.015)
                }
            }
            if frame == 120_000 {
                XCTAssertGreaterThan(tone(planes[0], count: Int(n), hz: 400), 0.03)
                XCTAssertGreaterThan(tone(planes[0], count: Int(n), hz: 800), 0.03)
                XCTAssertGreaterThan(tone(planes[1], count: Int(n), hz: 600), 0.03)
                XCTAssertGreaterThan(tone(planes[1], count: Int(n), hz: 1000), 0.03)
                overlapChecks += 1
            }
            frame += Int64(n)
            let update = try await a.stepGraph(session)
            events += update.events
            if update.snapshot.status == .running {
                let position = try XCTUnwrap(update.snapshot.position)
                XCTAssertEqual(position.evidence, .observedRenderFrame)
                XCTAssertFalse(update.snapshot.positionNeedsReconciliation)
                XCTAssertGreaterThanOrEqual(position.frame, lastFrames[position.sourceGeneration] ?? 0)
                XCTAssertLessThanOrEqual(position.frame, position.durationFrames)
                XCTAssertEqual(position.durationFrames, seconds * rate)
                lastFrames[position.sourceGeneration] = position.frame
                if position.sourceGeneration == 1, firstTrackPosition == nil {
                    firstTrackPosition = position
                    do {
                        _ = try await a.stopForExplicitSeek(session, expected: position, to: 48_000,
                            targetQueue: .init(queueID: 2, generation: 2), sourceGeneration: 2, playIntent: nil)
                        XCTFail("seek reused a queued tail generation")
                    } catch Adapter.Failure.staleSession { }
                    XCTAssertEqual(a.owner, session.owner)
                }
                if update.events.contains(.promoted(ref: "sc:2", generation: 2)), let stale = firstTrackPosition {
                    do {
                        _ = try await a.stopForExplicitSeek(session, expected: stale, to: 48_000,
                            targetQueue: .init(queueID: 2, generation: 2), sourceGeneration: 3, playIntent: nil)
                        XCTFail("old track seek changed the actual promoted owner")
                    } catch Adapter.Failure.staleSession { }
                    XCTAssertEqual(a.owner, session.owner)
                }
                XCTAssertEqual(try a.graphIdentity(session), identity)
                XCTAssertTrue(native.items().isEmpty && standby.items().isEmpty)
            } else {
                XCTAssertEqual(update.snapshot.status, .ended)
                guard case .confirmed? = update.stop else { return XCTFail("natural end not actually retired") }
            }
        }
        XCTAssertEqual(overlapChecks, 1)
        XCTAssertGreaterThan(observedUpdates, 0)
        XCTAssertGreaterThan(lastFrames[1] ?? 0, 0)
        XCTAssertGreaterThan(lastFrames[2] ?? 0, 0)
        XCTAssertEqual(events, [.promoted(ref: "sc:2", generation: 2), .ended(ref: "sc:2", generation: 2)])
        XCTAssertEqual(a.snapshot?.status, .ended)
        XCTAssertEqual(a.recoveryReason, .naturalEnd)
        XCTAssertNil(a.owner)
        XCTAssertThrowsError(try a.renderOffline(session, frames: 2400))
    }

    func testQueueReplacementFencesOldActualRunnerAndRejectsLateSessionEvents() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let first = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let session = try a.startGraph(first)
        _ = try a.renderOffline(session, frames: 2400)
        let observed = try await a.stepGraph(session)
        XCTAssertGreaterThan(try XCTUnwrap(observed.snapshot.position).frame, 0)
        let previousEnvironment = a.environment
        gate.identity = .init(queueID: 2, generation: 2)
        do { _ = try await a.stepGraph(session); XCTFail("stale app queue published old output") }
        catch Adapter.Failure.staleQueue { }
        XCTAssertNil(a.owner)
        XCTAssertNil(a.snapshot)
        XCTAssertNotEqual(a.environment, previousEnvironment)
        XCTAssertFalse(a.acceptsPlaybackEvent(session.owner))
        XCTAssertThrowsError(try a.renderOffline(session, frames: 2400))
        try a.authorizeRecovery(in: a.environment)
        a.enableOfflineRenderingForNextPreparation()
        let next = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let nextSession = try a.startGraph(next)
        XCTAssertThrowsError(try a.invalidate(in: previousEnvironment, owner: session.owner, reason: .routeChanged))
        XCTAssertTrue(a.acceptsPlaybackEvent(nextSession.owner))
        XCTAssertTrue(try a.graphNativeOutputActive(nextSession))
    }

    func testPreparedRunnerReplacementCannotStartStaleQueue() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let previous = try await a.prepareGraph(gate.identity, requests: requests([0]))
        gate.identity = .init(queueID: 2, generation: 2)
        a.enableOfflineRenderingForNextPreparation()
        let next = try await a.prepareGraph(gate.identity, requests: requests([0]))
        XCTAssertThrowsError(try a.startGraph(previous))
        XCTAssertNil(a.owner)
        let session = try a.startGraph(next)
        XCTAssertTrue(try a.graphNativeOutputActive(session))
    }

    func testRealOfflinePauseResumePreservesGraphOwnershipAndMeasuredPosition() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let token = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let session = try a.startGraph(token)
        let identity = try a.graphIdentity(session)
        _ = try a.renderOffline(session, frames: 2400)
        let before = try await a.stepGraph(session)
        let oldFrame = try XCTUnwrap(before.snapshot.position).frame
        let paused = try await a.pauseGraph(session)
        XCTAssertEqual(paused.snapshot.status, .paused)
        XCTAssertFalse(paused.snapshot.positionNeedsReconciliation) // synthetic offline native pause has an exact frame
        XCTAssertEqual(paused.snapshot.position?.evidence, .observedRenderFrame)
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(paused.snapshot.position).frame, oldFrame)
        XCTAssertEqual(a.owner, session.owner)
        XCTAssertEqual(try a.graphIdentity(session), identity)
        XCTAssertThrowsError(try a.renderOffline(session, frames: 2400))
        let resumed = try a.resumeGraph(session)
        XCTAssertEqual(resumed.snapshot.status, .waiting)
        XCTAssertNil(resumed.snapshot.position) // no native clock observed since resume yet
        XCTAssertEqual(try a.graphIdentity(session), identity)
        _ = try a.renderOffline(session, frames: 2400)
        let after = try await a.stepGraph(session)
        XCTAssertGreaterThan(try XCTUnwrap(after.snapshot.position).frame, oldFrame)
        XCTAssertEqual(a.owner, session.owner)
        XCTAssertEqual(try a.graphIdentity(session), identity)
    }


    func testExplicitPausedSeekStopsOldGraphRebuildsSilentlyAndRequiresNewPlay() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let initial = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let session = try a.startGraph(initial)
        let oldIdentity = try a.graphIdentity(session)
        _ = try a.renderOffline(session, frames: 2400)
        _ = try await a.stepGraph(session)
        let paused = try await a.pauseGraph(session)
        let expected = try XCTUnwrap(paused.snapshot.position)
        let nextQueue = Adapter.QueueIdentity(queueID: 1, generation: 2)
        let handoff = try await a.stopForExplicitSeek(session, expected: expected, to: rate,
            targetQueue: nextQueue, sourceGeneration: 2, playIntent: nil)
        XCTAssertTrue(handoff.wasPaused)
        XCTAssertEqual(handoff.targetFrame, rate)
        XCTAssertNil(a.owner)
        XCTAssertEqual(a.recoveryReason, .explicitStop)
        XCTAssertThrowsError(try a.renderOffline(session, frames: 2400))
        gate.identity = nextQueue
        a.enableOfflineRenderingForNextPreparation()
        let token = try await a.prepareExplicitSeek(handoff)
        XCTAssertNil(a.owner)
        XCTAssertThrowsError(try a.startGraph(token)) // generic/autoplay start cannot consume a seek token
        XCTAssertThrowsError(try a.retainedPlayPermitForSeek(token))
        XCTAssertNil(a.owner) // paused seek does NOT start despite requested prior playing intent
        do { _ = try await a.prepareExplicitSeek(handoff); XCTFail("seek plan reused") }
        catch Adapter.Failure.staleQueue { }
        let permit = try a.explicitPlayPermitForSeek(token)
        let next = try a.startSeekGraph(token, permit: permit)
        XCTAssertThrowsError(try a.startSeekGraph(token, permit: permit))
        XCTAssertNotEqual(try a.graphIdentity(next), oldIdentity)
        let block = try a.renderOffline(next, frames: 2400)
        let planes = try XCTUnwrap(block.floatChannelData)
        XCTAssertGreaterThan(tone(planes[0], count: 2400, hz: 400), 0.06)
        XCTAssertGreaterThan(tone(planes[1], count: 2400, hz: 600), 0.06)
        let update = try await a.stepGraph(next)
        let p = try XCTUnwrap(update.snapshot.position)
        XCTAssertEqual(p.sourceGeneration, 2)
        XCTAssertGreaterThanOrEqual(p.frame, rate + 2400)
        XCTAssertFalse(a.acceptsPlaybackEvent(session.owner))
    }

    func testExplicitPlayingSeekRequiresRetainedCurrentUserIntentBeforeNewOutput() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let token = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let session = try a.startGraph(token)
        _ = try a.renderOffline(session, frames: 2400)
        let observed = try await a.stepGraph(session)
        let nextQueue = Adapter.QueueIdentity(queueID: 1, generation: 2)
        let expectation = try XCTUnwrap(observed.snapshot.position)
        let intent = try a.recordUserPlay(gate.identity)
        let handoff = try await a.stopForExplicitSeek(session, expected: expectation, to: rate,
            targetQueue: nextQueue, sourceGeneration: 2, playIntent: intent)
        XCTAssertFalse(handoff.wasPaused)
        gate.identity = nextQueue
        a.enableOfflineRenderingForNextPreparation()
        let prepared = try await a.prepareExplicitSeek(handoff)
        XCTAssertNil(a.owner)
        let retained = try a.retainedPlayPermitForSeek(prepared)
        try a.recordUserPause(nextQueue)
        XCTAssertThrowsError(try a.startSeekGraph(prepared, permit: retained))
        XCTAssertThrowsError(try a.retainedPlayPermitForSeek(prepared))
        XCTAssertNil(a.owner)
        let explicit = try a.explicitPlayPermitForSeek(prepared)
        let new = try a.startSeekGraph(prepared, permit: explicit)
        _ = try a.renderOffline(new, frames: 2400)
        let update = try await a.stepGraph(new)
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(update.snapshot.position).frame, rate + 2400)
        XCTAssertEqual(update.snapshot.session.queue, nextQueue)
        XCTAssertFalse(a.acceptsPlaybackEvent(session.owner))
    }


    func testRealNativeBridgePendingItemIsNotRunningAndStopClearsActualQueues() throws {
        let (dir, store, urls) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate(), first = AVQueuePlayer(), second = AVQueuePlayer()
        let item = AVPlayerItem(url: urls[0]), wrongItem = AVPlayerItem(url: urls[0])
        var preparedItem = item
        var currentFence = true
        var lease: SingleOutputOwnership.Lease?
        let track = Adapter.NativeTrackIdentity(queue: gate.identity, ref: "sc:1", generation: 1)
        var pendingWorkFenced = true, fenceCalls = 0
        let hooks = SingleOutputNativeBackendCommands.Hooks(prepared: { _, requested in
                requested == track ? .init(player: first, item: preparedItem, track: track) : nil
            }, start: { _, granted, bound in
                guard bound.item === item, first.canInsert(item, after: nil) else { throw Adapter.Failure.wrongState }
                lease = granted; pendingWorkFenced = false
                first.insert(item, after: nil)
            }, isCurrent: { granted, binding in currentFence && lease == granted && binding.item === item && binding.track == track },
            fenceGapless: { _, _, _ in throw Adapter.Failure.wrongState },
            fence: { stop in
                XCTAssertEqual(stop.owner, lease)
                fenceCalls += 1; pendingWorkFenced = true; lease = nil
                first.cancelPendingPrerolls(); second.cancelPendingPrerolls()
            }, pendingWorkFenced: { pendingWorkFenced }, roomSyncFenced: { true })
        let native = try SingleOutputNativeBackendCommands(backend: .nativePlayer, first: first, second: second, hooks: hooks)
        let room = try SingleOutputNativeBackendCommands(backend: .room, first: first, second: second, hooks: hooks)
        let a = try Adapter(store: store, native: native, room: room, isQueueCurrent: { $0 == gate.identity },
                                  audioSessionReady: { _, _ in gate.sessionReady })
        defer { stop(a); first.removeAllItems(); second.removeAllItems() }
        let prepared = try a.prepareNative(backend: .nativePlayer, source: .eligibleLocal, track: track, in: a.environment)
        try a.acknowledgeNativePrepared(prepared)
        gate.sessionReady = false
        XCTAssertThrowsError(try a.startNative(prepared))
        XCTAssertNil(first.currentItem); XCTAssertNil(a.owner)
        gate.sessionReady = true
        gate.identity = .init(queueID: 99, generation: 2)
        XCTAssertThrowsError(try a.startNative(prepared))
        XCTAssertNil(first.currentItem); XCTAssertNil(a.owner)
        gate.identity = track.queue
        preparedItem = wrongItem
        XCTAssertThrowsError(try a.startNative(prepared))
        XCTAssertNil(first.currentItem); XCTAssertNil(a.owner)
        preparedItem = item
        let (outcome, event) = try a.startNative(prepared)
        guard case let .pending(owner) = outcome, let event else { return XCTFail("native pending startup treated as playing") }
        XCTAssertTrue(first.currentItem === item)
        XCTAssertFalse(a.acceptsPlaybackEvent(owner))
        XCTAssertFalse(a.acceptsNativeEvent(event, item: item)) // pending start is not a running callback
        let impossibleGapless = SingleOutputNativeBackendCommands.Binding(player: first, item: wrongItem,
            track: .init(queue: track.queue, ref: "sc:2", generation: 2))
        XCTAssertThrowsError(try a.adoptNativeGapless(event, next: impossibleGapless))
        XCTAssertThrowsError(try a.refreshNativeStart(event, item: wrongItem))
        currentFence = false
        XCTAssertThrowsError(try a.refreshNativeStart(event, item: item))
        currentFence = true
        XCTAssertEqual(a.owner, owner); XCTAssertTrue(first.currentItem === item)
        XCTAssertEqual(first.rate, 0)
        guard case .confirmed? = try a.invalidate(in: a.environment, owner: owner, reason: .explicitStop) else {
            return XCTFail("real native stop was not acknowledged")
        }
        XCTAssertEqual(fenceCalls, 1)
        XCTAssertTrue(first.items().isEmpty && second.items().isEmpty)
        XCTAssertEqual(first.rate, 0); XCTAssertEqual(second.rate, 0)
        XCTAssertNil(a.owner)
        XCTAssertThrowsError(try a.refreshNativeStart(event, item: item))
    }


    func testClaimedGraphValidationFailureRetiresRealDormantRunnerAndSessionGatePreventsStart() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let prepared = try await a.prepareGraph(gate.identity, requests: requests([0]))
        gate.sessionReady = false
        XCTAssertThrowsError(try a.startGraph(prepared)) { XCTAssertEqual($0 as? Adapter.Failure, .audioSessionUnavailable) }
        XCTAssertNil(a.owner)
        gate.sessionReady = true
        a.rejectGraphAfterClaimForTesting()
        do { _ = try a.startGraph(prepared); XCTFail("post-claim validation failure started graph") }
        catch Adapter.Failure.startFailed(let stop) {
            guard case .confirmed = stop else { return XCTFail("real dormant Runner did not acknowledge stop") }
        }
        XCTAssertNil(a.owner)
        XCTAssertEqual(a.recoveryReason, .startFailed)
    }

    func testRouteInvalidationRevokesIssuedSeekPermitWithoutNewOutput() async throws {
        let (dir, store, _) = try fixture(count: 1); defer { try? FileManager.default.removeItem(at: dir) }
        let gate = QueueGate()
        let (a, _, _) = try adapter(store: store, gate: gate)
        defer { stop(a) }
        a.enableOfflineRenderingForNextPreparation()
        let token = try await a.prepareGraph(gate.identity, requests: requests([0]))
        let session = try a.startGraph(token)
        let play = try a.recordUserPlay(gate.identity)
        _ = try a.renderOffline(session, frames: 2400)
        let observed = try await a.stepGraph(session)
        let next = Adapter.QueueIdentity(queueID: 2, generation: 2)
        let expected = try XCTUnwrap(observed.snapshot.position)
        let seek = try await a.stopForExplicitSeek(session, expected: expected, to: rate,
                                                   targetQueue: next, sourceGeneration: 2, playIntent: play)
        gate.identity = next
        a.enableOfflineRenderingForNextPreparation()
        let prepared = try await a.prepareExplicitSeek(seek)
        let permit = try a.retainedPlayPermitForSeek(prepared)
        let oldEnvironment = a.environment
        XCTAssertNil(try a.invalidate(in: oldEnvironment, owner: nil, reason: .routeChanged))
        XCTAssertThrowsError(try a.startSeekGraph(prepared, permit: permit))
        XCTAssertThrowsError(try a.retainedPlayPermitForSeek(prepared))
        XCTAssertNil(a.owner)
    }

}
#endif
