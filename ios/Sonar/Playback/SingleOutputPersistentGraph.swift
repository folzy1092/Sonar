import AVFoundation
import Darwin
import Synchronization

/// Numeric observation at the common mixer, NOT the speaker/headphone. No sample arrays,
/// file identity, audio content, device names, microphones or platform route identifiers.
struct SingleOutputMixerBlock: Sendable {
    enum Signal: String, Sendable, Equatable { case unknown, quiet, signal }
    let sequence: UInt64
    let ageMs: Double
    let frames, channels: Int
    let rate: Double?
    let mixerSampleTime: Int64?
    let callbackCadenceMs: Double? // between observed callback entries, not hardware presentation cadence
    let leftPeak, rightPeak, leftMeanSquare, rightMeanSquare: Double?
    var signal: Signal {
        guard frames > 0, let rate, rate > 0, let leftPeak, leftMeanSquare != nil,
              channels == 1 || (channels == 2 && rightPeak != nil && rightMeanSquare != nil) else { return .unknown }
        // Numeric threshold only (~ -100 dBFS peak); do not claim acoustic silence.
        return max(leftPeak, rightPeak ?? 0) <= 0.00001 ? .quiet : .signal
    }
}

struct SingleOutputMixerReport: Sendable {
    let graphEpoch: UUID
    let routeEpoch: UInt64?
    let offline, installed, running, captureUnstable: Bool
    let nativeRenderedFrames: Int64?
    let callbacksPublished, callbacksDropped, omittedOrOverwritten: UInt64
    let lastDropAgeMs: Double?
    let blocks: [SingleOutputMixerBlock]
    var currentSignal: SingleOutputMixerBlock.Signal {
        guard installed, running, !captureUnstable, let last = blocks.last, last.sequence == callbacksPublished,
              let rate = last.rate, rate > 0, last.ageMs >= 0,
              lastDropAgeMs.map({ $0 > last.ageMs }) ?? true,
              last.ageMs <= max(250, 3_000 * Double(last.frames) / rate) else { return .unknown }
        return last.signal
    }
}

/// One producer (common mixer tap), one control-side reader. A second overlapping callback
/// is dropped, not queued or blocked. Immutable preallocated cells hold atomics only. All
/// operations on the render path are bounded loops, atomics or numeric buffer reads; no locks,
/// logging, heap-backed recording of PCM, notification dispatch or work scheduling.
private final class SingleOutputMixerRecorder: @unchecked Sendable {
    static let capacity = 2_048
    private static let maximumFrames = 16_384
    private static let absent = Double.nan.bitPattern
    private static let noSampleTime = Int64.min

    private final class Cell: @unchecked Sendable {
        let sequence = Atomic<UInt64>(0)
        let tick = Atomic<UInt64>(0), cadence = Atomic<UInt64>(0)
        let frames = Atomic<Int>(0), channels = Atomic<Int>(0)
        let rate = Atomic<UInt64>(SingleOutputMixerRecorder.absent)
        let sampleTime = Atomic<Int64>(SingleOutputMixerRecorder.noSampleTime)
        let leftPeak = Atomic<UInt64>(SingleOutputMixerRecorder.absent)
        let rightPeak = Atomic<UInt64>(SingleOutputMixerRecorder.absent)
        let leftEnergy = Atomic<UInt64>(SingleOutputMixerRecorder.absent)
        let rightEnergy = Atomic<UInt64>(SingleOutputMixerRecorder.absent)
    }
    private let cells = (0..<SingleOutputMixerRecorder.capacity).map { _ in Cell() }
    private let published = Atomic<UInt64>(0), dropped = Atomic<UInt64>(0)
    private let lastDropTick = Atomic<UInt64>(0)
    private let lastTick = Atomic<UInt64>(0), active = Atomic<Int>(0)

    func capture(_ buffer: AVAudioPCMBuffer, _ time: AVAudioTime) {
        let tick = mach_absolute_time()
        let before = active.wrappingAdd(1, ordering: .acquiringAndReleasing).oldValue
        defer { active.wrappingSubtract(1, ordering: .acquiringAndReleasing) }
        guard before == 0 else { noteDrop(at: tick); return }
        let previousTick = lastTick.load(ordering: .relaxed)
        let previous = published.load(ordering: .relaxed)
        guard previous < UInt64.max else { noteDrop(at: tick); return }
        let sequence = previous + 1
        let cell = cells[Int(previous % UInt64(Self.capacity))]
        // Invalid/unsupported buffer observations still publish a numeric header with unknown levels.
        let format = buffer.format
        let count = Int(buffer.frameLength), channels = Int(format.channelCount)
        let sampleRate = format.sampleRate
        var peakL = Double.nan, peakR = Double.nan, energyL = Double.nan, energyR = Double.nan
        if (1...Self.maximumFrames).contains(count), count <= Int(buffer.frameCapacity),
           (1...2).contains(channels), format.commonFormat == .pcmFormatFloat32,
           !format.isInterleaved, let planes = buffer.floatChannelData {
            var pL = 0.0, pR = 0.0, eL = 0.0, eR = 0.0
            var validL = true, validR = true
            for i in 0..<count {
                let left = Double(planes[0][i])
                if left.isFinite { pL = max(pL, abs(left)); eL += left * left } else { validL = false }
                if channels == 2 {
                    let right = Double(planes[1][i])
                    if right.isFinite { pR = max(pR, abs(right)); eR += right * right } else { validR = false }
                }
            }
            if validL { peakL = pL; energyL = eL / Double(count) }
            if channels == 2, validR { peakR = pR; energyR = eR / Double(count) }
        }
        // Atomic seqlock with sequentially-consistent fields: the reader cannot mistake a
        // concurrently overwritten numeric cell for a coherent older callback. No spin/wait.
        cell.sequence.store(0, ordering: .sequentiallyConsistent)
        cell.tick.store(tick, ordering: .sequentiallyConsistent)
        cell.cadence.store(previousTick > 0 && tick > previousTick ? tick - previousTick : 0,
                           ordering: .sequentiallyConsistent)
        cell.frames.store(count, ordering: .sequentiallyConsistent)
        cell.channels.store(channels, ordering: .sequentiallyConsistent)
        cell.rate.store(sampleRate.isFinite && sampleRate > 0 ? sampleRate.bitPattern : Self.absent,
                        ordering: .sequentiallyConsistent)
        cell.sampleTime.store(time.isSampleTimeValid ? time.sampleTime : Self.noSampleTime,
                              ordering: .sequentiallyConsistent)
        cell.leftPeak.store(peakL.bitPattern, ordering: .sequentiallyConsistent)
        cell.rightPeak.store(peakR.bitPattern, ordering: .sequentiallyConsistent)
        cell.leftEnergy.store(energyL.bitPattern, ordering: .sequentiallyConsistent)
        cell.rightEnergy.store(energyR.bitPattern, ordering: .sequentiallyConsistent)
        cell.sequence.store(sequence, ordering: .sequentiallyConsistent)
        lastTick.store(tick, ordering: .relaxed)
        published.store(sequence, ordering: .releasing)
    }

    private func noteDrop(at tick: UInt64) {
        lastDropTick.max(tick, ordering: .releasing)
        dropped.wrappingAdd(1, ordering: .releasing)
    }

    /// Control-side only; may allocate bounded numeric output. Missing/overwritten cells are omitted,
    /// counted and never represented as zeros. Times are relative to the snapshot, not device latency.
    func snapshot(now: UInt64, limit: Int) -> (published: UInt64, dropped: UInt64, omitted: UInt64, dropAge: Double?, unstable: Bool, blocks: [SingleOutputMixerBlock]) {
        let activeBefore = active.load(ordering: .acquiring)
        let last = published.load(ordering: .acquiring)
        let count = min(last, UInt64(max(0, min(limit, Self.capacity))))
        var result: [SingleOutputMixerBlock] = []
        result.reserveCapacity(Int(count))
        func metric(_ bits: UInt64) -> Double? {
            let x = Double(bitPattern: bits)
            return x.isFinite ? x : nil
        }
        if count > 0 {
            for id in (last - count + 1)...last {
                let cell = cells[Int((id - 1) % UInt64(Self.capacity))]
                guard cell.sequence.load(ordering: .sequentiallyConsistent) == id else { continue }
                let tick = cell.tick.load(ordering: .sequentiallyConsistent)
                let cadence = cell.cadence.load(ordering: .sequentiallyConsistent)
                let frames = cell.frames.load(ordering: .sequentiallyConsistent)
                let channels = cell.channels.load(ordering: .sequentiallyConsistent)
                let rate = metric(cell.rate.load(ordering: .sequentiallyConsistent))
                let sample = cell.sampleTime.load(ordering: .sequentiallyConsistent)
                let peakL = metric(cell.leftPeak.load(ordering: .sequentiallyConsistent))
                let peakR = metric(cell.rightPeak.load(ordering: .sequentiallyConsistent))
                let energyL = metric(cell.leftEnergy.load(ordering: .sequentiallyConsistent))
                let energyR = metric(cell.rightEnergy.load(ordering: .sequentiallyConsistent))
                guard cell.sequence.load(ordering: .sequentiallyConsistent) == id, tick <= now, tick > 0 else { continue }
                result.append(.init(sequence: id, ageMs: AVAudioTime.seconds(forHostTime: now - tick) * 1_000,
                                    frames: frames, channels: channels, rate: rate,
                                    mixerSampleTime: sample == Self.noSampleTime ? nil : sample,
                                    callbackCadenceMs: cadence > 0 ? AVAudioTime.seconds(forHostTime: cadence) * 1_000 : nil,
                                    leftPeak: peakL, rightPeak: peakR, leftMeanSquare: energyL, rightMeanSquare: energyR))
            }
        }
        let dropCount = dropped.load(ordering: .acquiring)
        let dropTick = lastDropTick.load(ordering: .acquiring)
        // If a concurrent callback dropped after the snapshot timestamp, mark as age zero,
        // not an older successful reading.
        let dropAge = dropTick > 0 ? AVAudioTime.seconds(forHostTime: now >= dropTick ? now - dropTick : 0) * 1_000 : nil
        let unstable = activeBefore != 0 || active.load(ordering: .acquiring) != 0 ||
            published.load(ordering: .acquiring) != last
        return (last, dropCount, last - UInt64(result.count), dropAge, unstable, result)
    }
}

/// Live lastRenderTime identifies a render timestamp, not the exact final consumed sample.
/// The upper value is a conservative control-side acceptance bound (elapsed host interval plus
/// render capacity), not a measured position or a claim that those samples rendered.
struct SingleOutputPauseEvidence: Equatable, Sendable {
    let lowerBound: Int64
    let upperAcceptanceBound: Int64
    let exactManual: Bool
}

/// A live clock derives media progress from native MIXER sample observations. Host time is used
/// solely to calibrate the shared start/resume anchor and compare timestamps from native nodes;
/// there is no wall-clock extrapolation between mixer observations. This model is separately
/// exercised with synthetic timestamps. Physical hardware and idle-node behavior still need CI/device proof.
struct SingleOutputLiveClock {
    enum Failure: Error, Equatable { case unavailable, contradictory }
    struct Stamp: Equatable {
        let host: UInt64
        let sample: Int64
        let rate: Double
    }
    struct NodeStamp: Equatable {
        let slot: Int
        let host: UInt64
        let playerFrame: Int64
        let rate: Double
    }
    private struct Calibration {
        let stamp: Stamp
        let exactFrame: Double
    }
    let rate: Double
    let anchorHost: UInt64
    let anchorFrame: Int64
    private(set) var cursor: Int64
    private var base: Calibration?
    private var last: Stamp?
    private var offsets: [Int: Double] = [:]
    private var nodeHosts: [Int: UInt64] = [:]

    init(rate: Double, anchorHost: UInt64, anchorFrame: Int64) {
        self.rate = rate; self.anchorHost = anchorHost; self.anchorFrame = anchorFrame; cursor = anchorFrame
    }

    private static func elapsed(_ later: UInt64, _ earlier: UInt64) -> Double {
        later >= earlier ? AVAudioTime.seconds(forHostTime: later - earlier)
            : -AVAudioTime.seconds(forHostTime: earlier - later)
    }

    mutating func mixer(_ stamp: Stamp) throws -> Int64 {
        guard rate.isFinite, rate > 0, stamp.rate.isFinite, (8_000...192_000).contains(stamp.rate), stamp.host > 0 else {
            throw Failure.unavailable
        }
        // Pre-anchor render is intentional (engine started before common scheduled node launch).
        guard stamp.host >= anchorHost else {
            guard base == nil else { throw Failure.contradictory }
            return cursor
        }
        if let prior = last {
            guard stamp.rate == prior.rate, stamp.host >= prior.host, stamp.sample >= prior.sample else {
                throw Failure.contradictory
            }
            let sampleDelta = (Double(stamp.sample) - Double(prior.sample)) * rate / stamp.rate
            let hostDelta = Self.elapsed(stamp.host, prior.host) * rate
            // Allow bounded timestamp quantization and device clock drift between observations;
            // do not recalibrate position or continually subtract a changing error.
            let tolerance = max(64, hostDelta * 0.002 + 32)
            guard abs(sampleDelta - hostDelta) <= tolerance else { throw Failure.contradictory }
        }
        if base == nil {
            let exact = Double(anchorFrame) + Self.elapsed(stamp.host, anchorHost) * rate
            base = Calibration(stamp: stamp, exactFrame: exact)
        }
        guard let base, let exact = frame(at: stamp), exact.isFinite,
              exact >= Double(anchorFrame), exact < Double(Int64.max / 4) else { throw Failure.contradictory }
        let measured = Int64(exact.rounded(.down))
        guard measured >= cursor, stamp.rate == base.stamp.rate else { throw Failure.contradictory }
        last = stamp; cursor = measured
        return cursor
    }

    private func frame(at stamp: Stamp) -> Double? {
        guard let base, stamp.rate == base.stamp.rate else { return nil }
        return base.exactFrame + (Double(stamp.sample) - Double(base.stamp.sample)) * rate / stamp.rate
    }

    /// Snapshot is taken while the engine is running. No AVAudioNode timestamp is needed after
    /// pause. Host elapsed time bounds possible additional rendering only; it is never position.
    func pauseEvidence(stoppedHost: UInt64, maximumMixerFrames: UInt32) throws -> SingleOutputPauseEvidence {
        guard stoppedHost > 0, (1...16_384).contains(maximumMixerFrames), rate.isFinite, rate > 0 else {
            throw Failure.unavailable
        }
        let observedHost = last?.host ?? anchorHost
        let mixerRate = last?.rate ?? rate
        let elapsed = max(0, Self.elapsed(stoppedHost, observedHost))
        // If control was suspended for too long, the bound is too weak to resume safely.
        guard elapsed <= 0.5 else { throw Failure.unavailable }
        let budget = ceil(elapsed * rate * 1.01 + 2 * Double(maximumMixerFrames) * rate / mixerRate + 256)
        guard budget.isFinite, budget >= 0, budget < Double(Int64.max / 4) else { throw Failure.contradictory }
        let (upper, overflow) = cursor.addingReportingOverflow(Int64(budget))
        guard !overflow else { throw Failure.contradictory }
        return .init(lowerBound: cursor, upperAcceptanceBound: upper, exactManual: false)
    }

    /// First fresh post-resume native player samples establish what actually survived the pause.
    /// Choose a conservative common coordinate within the preserved schedule interval. Never use
    /// the pause duration or its upper bound itself as media position. A contradictory actual node
    /// offset fails terminally instead of silently shifting future sample schedules.
    static func reconciledResumeFrame(evidence: SingleOutputPauseEvidence, anchorHost: UInt64,
                                      mixer: Stamp, nodes: [NodeStamp], rate: Double) throws -> Int64 {
        guard mixer.host >= anchorHost, rate.isFinite, rate > 0 else { throw Failure.unavailable }
        guard evidence.lowerBound >= 0, evidence.upperAcceptanceBound >= evidence.lowerBound,
              evidence.upperAcceptanceBound < Int64.max / 4 else { throw Failure.contradictory }
        var estimates: [Double] = []
        for node in nodes {
            guard node.host >= anchorHost, node.rate == rate,
                  abs(Self.elapsed(node.host, mixer.host) * rate) <= 8_192 else { continue }
            let estimate = Double(node.playerFrame) - Self.elapsed(node.host, anchorHost) * rate
            guard estimate.isFinite, estimate >= Double(evidence.lowerBound) - 2,
                  estimate <= Double(evidence.upperAcceptanceBound) + 2 else { throw Failure.contradictory }
            estimates.append(estimate)
        }
        guard let low = estimates.min(), let high = estimates.max() else { throw Failure.unavailable }
        guard high - low <= 256 else { throw Failure.contradictory }
        return min(evidence.upperAcceptanceBound, max(evidence.lowerBound, Int64(low.rounded(.down))))
    }

    /// Check the documented player timeline (start/resume, excluding pause intervals) against
    /// the common native mixer anchor. An idle node may have no observation: callers must not
    /// synthesize one, but may schedule it on the shared, never-reset player timeline. There is
    /// no arbitrary offset correction/relabeling of already scheduled sample coordinates.
    mutating func node(slot: Int, host: UInt64, playerFrame: Int64, playerRate: Double) throws -> Bool {
        guard (0...1).contains(slot), let last, let exact = frame(at: last), host >= anchorHost,
              playerRate == rate else { return false }
        let relative = Self.elapsed(host, last.host) * rate
        // The clocks must relate to the same recent mixer interval; an idle stale stamp proves nothing.
        guard abs(relative) <= 8_192 else { return false }
        let offset = Double(playerFrame) - (exact + relative)
        guard offset.isFinite, abs(offset) <= 256 else { throw Failure.contradictory }
        if let previous = offsets[slot], let previousHost = nodeHosts[slot] {
            guard host >= previousHost, abs(offset - previous) <= 256 else { throw Failure.contradictory }
        }
        offsets[slot] = offset; nodeHosts[slot] = host
        return true
    }
}

/// Native transport foundation for an opt-in local queue. NOT a replacement for the existing
/// PlaybackEngine and NOT an acoustic measurement. Callers must authorize/prepare sources separately,
/// normalize to `format`, and own interruption, route invalidation and fallback.
/// Successful handoff does not stop or recreate either node, the mixer, or the engine.
@MainActor
final class SingleOutputPersistentGraph {
    enum GraphError: Error, Equatable {
        case invalidFormat, invalidSlot, invalidFrame, invalidState, occupiedSlot, staleLease
        case insufficientLead, bufferLimit, unavailableClock, clockDiscontinuity, renderFailed
    }

    struct Lease: Equatable {
        let slot: Int
        fileprivate let owner: UUID
        fileprivate let generation: UInt64
    }
    struct Identity: Equatable {
        let engine, mixer, first, second: ObjectIdentifier
    }
    private struct Slot {
        let lease: Lease
        let start: AVAudioFramePosition
        var end: AVAudioFramePosition
        var sealed = false
    }

    let format: AVAudioFormat
    let maximumChunkFrames: AVAudioFrameCount = 4096
    let maximumQueuedFrames: AVAudioFramePosition = 65_536
    private let owner = UUID()
    private let engine = AVAudioEngine()
    private let nodes = [AVAudioPlayerNode(), AVAudioPlayerNode()]
    private var slots: [Slot?] = [nil, nil]
    private var generation: UInt64 = 0
    private var started = false
    private var terminal = false
    private var offline = false
    private(set) var isPaused = false
    private(set) var clockEpoch = UUID()
    private var liveClock: SingleOutputLiveClock?
    private(set) var pauseEvidence: SingleOutputPauseEvidence?
    private var pendingResumeEvidence: SingleOutputPauseEvidence?
    var positionNeedsReconciliation: Bool {
        (isPaused && pauseEvidence?.exactManual == false) || pendingResumeEvidence != nil
    }
    private var contradictoryIdle: Set<Int> = []
    private struct RouteStamp: Equatable {
        let outputs: [String]
        let sessionRate: Double
        let channels: Int
        let mixerRate: Double
        init(engine: AVAudioEngine) {
            let session = AVAudioSession.sharedInstance()
            // Opaque local comparison only; never export route identifiers/names.
            outputs = session.currentRoute.outputs.map { $0.portType.rawValue + ":" + $0.uid }.sorted()
            sessionRate = session.sampleRate; channels = session.outputNumberOfChannels
            mixerRate = engine.mainMixerNode.outputFormat(forBus: 0).sampleRate
        }
        var valid: Bool { !outputs.isEmpty && sessionRate.isFinite && sessionRate > 0 && channels > 0 && mixerRate.isFinite && mixerRate > 0 }
    }
    private var routeAtStart: RouteStamp?
    private var lastCursor: AVAudioFramePosition = 0
    private var diagnostics: SingleOutputMixerRecorder?
    private var diagnosticRouteEpoch: UInt64?
    private var diagnosticTapInstalled = false

    init(sampleRate: Double = 48_000) throws {
        guard sampleRate.isFinite, (8_000...192_000).contains(sampleRate),
              let format = AVAudioFormat(standardFormatWithSampleRate: sampleRate, channels: 2) else {
            throw GraphError.invalidFormat
        }
        self.format = format
        let mixer = engine.mainMixerNode
        for (index, node) in nodes.enumerated() {
            engine.attach(node)
            engine.connect(node, to: mixer, fromBus: 0, toBus: AVAudioNodeBus(index), format: format)
        }
        // Fixed headroom; any actual per-source fade/effect envelope is in the scheduled PCM.
        mixer.outputVolume = 0.7
    }

    var identity: Identity {
        .init(engine: ObjectIdentifier(engine), mixer: ObjectIdentifier(engine.mainMixerNode),
              first: ObjectIdentifier(nodes[0]), second: ObjectIdentifier(nodes[1]))
    }
    var isRunning: Bool { started && !terminal && !isPaused && engine.isRunning }
    var nodesPlaying: [Bool] { nodes.map(\.isPlaying) }
    /// Real native observations, independent of logical started/terminal flags. The terminal graph
    /// rejects every future schedule; a pristine empty graph also has no pending native schedules.
    var nativeOutputActive: Bool { engine.isRunning || nodes.contains(where: { $0.isPlaying }) }
    /// Native start receipt for one exact slot lease, NOT sample-clock/mixer or acoustic evidence.
    /// Idle B is expected to be playing its anchored node timeline with no scheduled audio yet.
    struct StartObservation: Equatable, Sendable {
        let engineRunning, firstNodePlaying, secondNodePlaying: Bool
        let graphStarted, activeSlotScheduled: Bool
        var running: Bool {
            engineRunning && firstNodePlaying && secondNodePlaying && graphStarted && activeSlotScheduled
        }
    }

    func startObservation(for lease: Lease) -> StartObservation {
        // The schedule frontier advances only after actual native scheduleBuffer calls. A reserved
        // empty slot, a stale lease or an exhausted measured interval cannot establish start.
        let scheduled: Bool
        if slots.indices.contains(lease.slot), let slot = slots[lease.slot], slot.lease == lease {
            scheduled = slot.start <= lastCursor && lastCursor < slot.end
        } else { scheduled = false }
        return .init(engineRunning: engine.isRunning, firstNodePlaying: nodes[0].isPlaying,
                     secondNodePlaying: nodes[1].isPlaying, graphStarted: started && !terminal && !isPaused,
                     activeSlotScheduled: scheduled)
    }

    var stopObservation: SingleOutputOwnership.GraphStop {
        .init(engineStopped: !engine.isRunning, firstNodeStopped: !nodes[0].isPlaying,
              secondNodeStopped: !nodes[1].isPlaying,
              pendingSchedulesFenced: terminal ? slots.allSatisfy { $0 == nil }
                  : !started && slots.allSatisfy { $0.map { $0.start == $0.end } ?? true })
    }

    /// Common native mixer sample clock, not a min of node clocks (the idle node can lack a stamp).
    /// A valid mixer clock is not proof of audible output. Contradictory epochs fail terminally;
    /// transient missing stamps return unavailable without fabricating a new cursor.
    func renderedFrames() throws -> AVAudioFramePosition {
        guard !terminal else { throw GraphError.invalidState }
        guard started else { return 0 }
        if isPaused { return lastCursor }
        guard isRunning, nodesPlaying.allSatisfy({ $0 }) else { throw GraphError.invalidState }
        if offline {
            let cursor = engine.manualRenderingSampleTime
            guard cursor >= lastCursor else { invalidate(); throw GraphError.clockDiscontinuity }
            lastCursor = cursor
            return lastCursor
        }
        return try readLiveClock(validateNodes: true)
    }

    private func readLiveClock(validateNodes: Bool) throws -> Int64 {
        guard let routeAtStart, routeAtStart == RouteStamp(engine: engine) else {
            invalidateForRouteChange(); throw GraphError.clockDiscontinuity
        }
        guard var clock = liveClock, let time = engine.mainMixerNode.lastRenderTime,
              time.isSampleTimeValid, time.isHostTimeValid else { throw GraphError.unavailableClock }
        do {
            let stamp = SingleOutputLiveClock.Stamp(host: time.hostTime, sample: time.sampleTime, rate: time.sampleRate)
            if let evidence = pendingResumeEvidence {
                guard stamp.host >= clock.anchorHost else { throw GraphError.unavailableClock }
                var observations: [SingleOutputLiveClock.NodeStamp] = []
                for index in nodes.indices {
                    if let renderTime = nodes[index].lastRenderTime, renderTime.isHostTimeValid,
                       let playerTime = nodes[index].playerTime(forNodeTime: renderTime), playerTime.isSampleTimeValid {
                        observations.append(.init(slot: index, host: renderTime.hostTime,
                                                  playerFrame: playerTime.sampleTime, rate: playerTime.sampleRate))
                    }
                }
                // Prefer nodes actually within their scheduled source interval; an idle node can
                // be absent or stale. At EOF, fresh native player timing can still prove the epoch.
                let covered = observations.filter { node in
                    slots[node.slot].map { node.playerFrame >= $0.start && node.playerFrame < $0.end } ?? false
                }
                let reconciled = try SingleOutputLiveClock.reconciledResumeFrame(evidence: evidence,
                    anchorHost: clock.anchorHost, mixer: stamp, nodes: covered.isEmpty ? observations : covered,
                    rate: format.sampleRate)
                clock = SingleOutputLiveClock(rate: format.sampleRate, anchorHost: clock.anchorHost, anchorFrame: reconciled)
                // Leave pending until the normal mixer + active-node validation below also succeeds.
            }
            let cursor = try clock.mixer(stamp)
            // Validate actual node samples only where a source is scheduled at this mixer frame.
            // An empty/idle node's missing playerTime must never stall its audible sibling.
            if validateNodes, time.hostTime >= clock.anchorHost {
                for index in nodes.indices {
                    let covered = slots[index].map { cursor >= $0.start && cursor < $0.end } ?? false
                    if let renderTime = nodes[index].lastRenderTime, renderTime.isHostTimeValid,
                       let playerTime = nodes[index].playerTime(forNodeTime: renderTime), playerTime.isSampleTimeValid {
                        do {
                            let valid = try clock.node(slot: index, host: renderTime.hostTime,
                                                       playerFrame: playerTime.sampleTime, playerRate: playerTime.sampleRate)
                            if valid { contradictoryIdle.remove(index) }
                            if covered, !valid { liveClock = clock; throw GraphError.unavailableClock }
                        } catch SingleOutputLiveClock.Failure.contradictory where !covered {
                            // A truly contradictory idle stamp is evidence to reject its future
                            // admission, not a reason to interrupt the healthy current source.
                            contradictoryIdle.insert(index)
                        }
                    } else if covered { liveClock = clock; throw GraphError.unavailableClock }
                }
            }
            guard cursor >= lastCursor else { throw SingleOutputLiveClock.Failure.contradictory }
            liveClock = clock; lastCursor = cursor; pendingResumeEvidence = nil
            return cursor
        } catch SingleOutputLiveClock.Failure.contradictory {
            invalidate(); throw GraphError.clockDiscontinuity
        } catch SingleOutputLiveClock.Failure.unavailable {
            throw GraphError.unavailableClock
        }
    }

    /// Preflight for admission before installing/fading a second source. An idle node without
    /// playerTime uses its same uninterrupted native start/resume anchor, never guessed offset.
    /// Apple documents sample-time scheduling relative to this player timeline and pause intervals.
    /// https://developer.apple.com/documentation/avfaudio/avaudioplayernode
    func validateSchedulingClock(for lease: Lease) throws {
        _ = try matchingSlot(lease)
        guard !isPaused else { throw GraphError.invalidState }
        guard started, !offline else { return }
        guard liveClock != nil, nodesPlaying.allSatisfy({ $0 }) else { throw GraphError.unavailableClock }
        _ = try renderedFrames()
        guard !contradictoryIdle.contains(lease.slot) else { throw GraphError.unavailableClock }
    }

    /// Reserve an empty physical slot for one immutable source generation. Reusing the slot does not
    /// reset its native player clock. Cross-graph and stale leases cannot schedule, seal or retire it.
    func reserve(slot: Int, at frame: AVAudioFramePosition) throws -> Lease {
        guard !terminal, !isPaused, !started || isRunning else { throw GraphError.invalidState }
        guard slots.indices.contains(slot) else { throw GraphError.invalidSlot }
        guard slots[slot] == nil else { throw GraphError.occupiedSlot }
        guard frame >= 0, frame >= (try renderedFrames()) else { throw GraphError.invalidFrame }
        guard generation < UInt64.max else { throw GraphError.invalidState }
        generation += 1
        let lease = Lease(slot: slot, owner: owner, generation: generation)
        slots[slot] = Slot(lease: lease, start: frame, end: frame)
        return lease
    }

    /// Append strictly contiguous, bounded PCM. An independent buffer copy prevents caller mutation
    /// or decoder reuse from corrupting an enqueued native buffer. Never queue whole unbounded tracks.
    /// The caller can retry bufferLimit once confirmed graph progress releases queue capacity.
    func append(_ buffer: AVAudioPCMBuffer, to lease: Lease,
                at frame: AVAudioFramePosition) throws {
        var slot = try matchingSlot(lease)
        guard !slot.sealed, !isPaused, !started || isRunning else { throw GraphError.invalidState }
        guard buffer.format.commonFormat == .pcmFormatFloat32,
              !buffer.format.isInterleaved, buffer.format.channelCount == 2,
              buffer.format.sampleRate == format.sampleRate,
              buffer.frameLength > 0, buffer.frameLength <= maximumChunkFrames,
              let input = buffer.floatChannelData,
              let copy = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: buffer.frameLength),
              let output = copy.floatChannelData else { throw GraphError.invalidFormat }
        let count = AVAudioFramePosition(buffer.frameLength)
        guard frame == slot.end, frame <= AVAudioFramePosition.max - count else {
            throw GraphError.invalidFrame
        }
        try validateSchedulingClock(for: lease)
        let cursor = try renderedFrames()
        let end = frame + count
        // Bound both the queued duration and schedule horizon. This also rejects distant sparse schedules.
        guard end - cursor <= maximumQueuedFrames else { throw GraphError.bufferLimit }
        // Live render callback races scheduling; caller must prefill before approaching underrun.
        // Offline rendering is strictly sequential and cannot race this call.
        let lead = started && !offline ? AVAudioFramePosition(maximumChunkFrames) : 0
        guard frame >= cursor, frame - cursor >= lead else { throw GraphError.insufficientLead }
        for channel in 0..<2 {
            for i in 0..<Int(buffer.frameLength) {
                let value = input[channel][i]
                guard value.isFinite else { throw GraphError.invalidFormat }
                output[channel][i] = value
            }
        }
        copy.frameLength = buffer.frameLength
        // AVAudioPlayerNode schedules in its own sample timeline; both nodes share one start anchor.
        // Use explicit sample times for EVERY chunk. nil can schedule "near future" when a prior
        // command has been consumed and would hide a discontinuity after a delayed refill.
        let at = AVAudioTime(sampleTime: frame, atRate: format.sampleRate)
        nodes[lease.slot].scheduleBuffer(copy, at: at, options: [], completionHandler: nil)
        slot.end = end
        slots[lease.slot] = slot
    }

    func seal(_ lease: Lease) throws {
        var slot = try matchingSlot(lease)
        guard slot.end > slot.start, !slot.sealed else { throw GraphError.invalidState }
        slot.sealed = true
        slots[lease.slot] = slot
    }

    /// Retire only after the actual graph sample cursor has reached the last submitted frame.
    /// It is metadata-only: no .stop(), .pause(), .reset(), engine restart or mixer reconfiguration.
    func retire(_ lease: Lease) throws {
        let slot = try matchingSlot(lease)
        guard started, !isPaused, slot.sealed, (try renderedFrames()) >= slot.end else { throw GraphError.invalidState }
        slots[lease.slot] = nil
    }

    /// Revoke a reservation only if nothing was ever scheduled on it. No native node operation.
    func cancelEmpty(_ lease: Lease) throws {
        let slot = try matchingSlot(lease)
        guard slot.end == slot.start, !slot.sealed else { throw GraphError.invalidState }
        slots[lease.slot] = nil
    }

    private func matchingSlot(_ lease: Lease) throws -> Slot {
        guard !terminal else { throw GraphError.invalidState }
        guard slots.indices.contains(lease.slot), let slot = slots[lease.slot], slot.lease == lease else {
            throw GraphError.staleLease
        }
        return slot
    }

    /// Start exactly once (after initial bounded buffers were queued). Caller must have configured
    /// and activated its playback audio session before calling this in live mode.
    func start() throws {
        guard !terminal, !started,
              slots.contains(where: { $0.map { $0.start == 0 && $0.end > 0 } ?? false }) else {
            throw GraphError.invalidState
        }
        do {
            installDiagnosticTapIfRequested()
            engine.prepare()
            try engine.start()
            guard engine.isRunning else { throw GraphError.invalidState }
            if offline {
                // No rendering can occur until explicit renderOffline calls; same zero sample epoch.
                clockEpoch = UUID()
                nodes.forEach { $0.play() }
            } else {
                let route = RouteStamp(engine: engine)
                guard route.valid else { throw GraphError.unavailableClock }
                routeAtStart = route
                startLiveAnchor(at: 0)
            }
            started = true
        } catch {
            invalidate()
            throw error
        }
    }

    private func startLiveAnchor(at frame: Int64, resumeEvidence: SingleOutputPauseEvidence? = nil) {
        let host = mach_absolute_time() + AVAudioTime.hostTime(forSeconds: 0.08)
        clockEpoch = UUID()
        liveClock = SingleOutputLiveClock(rate: format.sampleRate, anchorHost: host, anchorFrame: frame)
        contradictoryIdle.removeAll()
        pendingResumeEvidence = resumeEvidence
        // Both permanently connected nodes share ONE real host start/resume anchor. All sample
        // schedules are relative to their documented player timeline; never stop/reset idle nodes.
        let anchor = AVAudioTime(hostTime: host)
        nodes.forEach { $0.play(at: anchor) }
    }

    /// User pause only: preserve the last validated native observation BEFORE touching AVAudioEngine.
    /// Apple documents lastRenderTime as nil if the engine is not running. Its render timestamp is
    /// also not an exact consumed-frame counter. No post-pause timestamp is required or queried.
    func pause() throws -> Int64 {
        guard started, !terminal, !isPaused, isRunning else { throw GraphError.invalidState }
        // A missing pre-pause clock is uncertain; no native pause command has been sent yet.
        let observed = try renderedFrames()
        let clockBefore = liveClock
        let maximumMixerFrames = engine.mainMixerNode.auAudioUnit.maximumFramesToRender
        do {
            engine.pause()
            nodes.forEach { $0.pause() }
            guard !nativeOutputActive else { throw GraphError.invalidState }
            if offline {
                let frozen = engine.manualRenderingSampleTime
                guard frozen >= observed else { throw GraphError.clockDiscontinuity }
                lastCursor = frozen
                pauseEvidence = .init(lowerBound: frozen, upperAcceptanceBound: frozen, exactManual: true)
            } else {
                guard let clockBefore else { throw GraphError.unavailableClock }
                pauseEvidence = try clockBefore.pauseEvidence(stoppedHost: mach_absolute_time(), maximumMixerFrames: maximumMixerFrames)
                // This is explicitly a lower bound. Keep it until actual resumed clock calibration.
                lastCursor = observed
            }
            isPaused = true
            return lastCursor
        } catch { invalidate(); throw error }
    }

    /// Resume the SAME native graph and queued player sample timeline. Device reconfiguration has
    /// a separate terminal path. A new measured clock epoch excludes elapsed time during pause.
    func resume() throws {
        guard started, !terminal, isPaused, !nativeOutputActive else { throw GraphError.invalidState }
        do {
            if !offline {
                guard let routeAtStart, routeAtStart == RouteStamp(engine: engine) else { throw GraphError.clockDiscontinuity }
            }
            try engine.start()
            guard engine.isRunning else { throw GraphError.invalidState }
            if offline {
                guard engine.manualRenderingSampleTime == lastCursor else { throw GraphError.clockDiscontinuity }
                clockEpoch = UUID()
                nodes.forEach { $0.play() }
            } else {
                guard let pauseEvidence, !pauseEvidence.exactManual,
                      pauseEvidence.lowerBound == lastCursor else { throw GraphError.clockDiscontinuity }
                startLiveAnchor(at: lastCursor, resumeEvidence: pauseEvidence)
            }
            isPaused = false
        } catch { invalidate(); throw error }
    }

    /// The owner dispatches actual route/configuration or media-service changes to these terminal
    /// methods. Never auto-resume, seek, or make a second graph on a changed audio epoch.
    func invalidateForRouteChange() { invalidate() }
    func invalidateForMediaReset() { invalidate() }

    /// Opt in before start; no tap by default. `routeEpoch` is a caller-owned opaque generation,
    /// NOT a route/device identifier. The caller must invalidate/recreate on a route epoch change.
    func enableOutputDiagnostics(routeEpoch: UInt64) throws {
        guard !terminal, !started, diagnostics == nil else { throw GraphError.invalidState }
        diagnostics = SingleOutputMixerRecorder()
        diagnosticRouteEpoch = routeEpoch
    }

    private func installDiagnosticTapIfRequested() {
        guard let recorder = diagnostics, !diagnosticTapInstalled else { return }
        let mixer = engine.mainMixerNode
        let output = mixer.outputFormat(forBus: 0)
        // nil tap format avoids changing the output format. Invalid/unavailable graph format
        // remains explicitly unknown; diagnostics cannot be a reason to interrupt playback.
        guard output.channelCount > 0, output.sampleRate.isFinite, output.sampleRate > 0 else { return }
        mixer.installTap(onBus: 0, bufferSize: 1_024, format: nil) { @Sendable [recorder] buffer, time in
            recorder.capture(buffer, time)
        }
        diagnosticTapInstalled = true
    }

    /// Caller may attach this bounded numeric report to an explicit diagnostic marker/export.
    /// A valid mixer block or advancing native cursor says nothing about acoustic audibility.
    func outputDiagnostics(maxBlocks: Int = 256) -> SingleOutputMixerReport {
        let now = mach_absolute_time()
        let report = diagnostics?.snapshot(now: now, limit: maxBlocks)
        return .init(graphEpoch: owner, routeEpoch: diagnosticRouteEpoch, offline: offline,
                     installed: diagnosticTapInstalled, running: isRunning,
                     captureUnstable: report?.unstable ?? false,
                     nativeRenderedFrames: started && isRunning ? (try? renderedFrames()) : nil,
                     callbacksPublished: report?.published ?? 0, callbacksDropped: report?.dropped ?? 0,
                     omittedOrOverwritten: report?.omitted ?? 0, lastDropAgeMs: report?.dropAge,
                     blocks: report?.blocks ?? [])
    }

    /// Terminal only. An invalidated graph may not be restarted; reconstruct as a separate epoch
    /// after explicit stop/seek/interruption/route change policy. Never use as a normal handoff.
    func invalidate() {
        guard !terminal else { return }
        terminal = true
        isPaused = false; liveClock = nil; pauseEvidence = nil; pendingResumeEvidence = nil
        contradictoryIdle.removeAll(); routeAtStart = nil; clockEpoch = UUID()
        nodes.forEach { $0.stop() }
        engine.stop()
        if diagnosticTapInstalled {
            engine.mainMixerNode.removeTap(onBus: 0)
            diagnosticTapInstalled = false
        }
        slots = [nil, nil]
    }

    #if DEBUG
    /// XCTest-only. Fixed output format, no physical audio device. One bounded render call.
    func enableOfflineRendering() throws {
        guard !started, !terminal, !offline else { throw GraphError.invalidState }
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: maximumChunkFrames)
        offline = true
    }

    func renderOffline(frames: AVAudioFrameCount) throws -> AVAudioPCMBuffer {
        guard offline, isRunning, frames > 0, frames <= maximumChunkFrames,
              let block = AVAudioPCMBuffer(pcmFormat: engine.manualRenderingFormat, frameCapacity: frames) else {
            throw GraphError.invalidState
        }
        for _ in 0..<20 {
            switch try engine.renderOffline(frames, to: block) {
            case .success:
                guard block.frameLength == frames else { throw GraphError.renderFailed }
                return block
            case .cannotDoInCurrentContext:
                continue
            default:
                throw GraphError.renderFailed
            }
        }
        throw GraphError.renderFailed
    }
    #endif
}
