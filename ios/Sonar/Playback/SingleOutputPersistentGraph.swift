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

/// Native transport foundation for an opt-in local queue. NOT a replacement for the existing
/// PlaybackEngine and NOT an acoustic measurement. Callers must authorize/prepare sources separately,
/// normalize to `format`, and own interruption, route invalidation and fallback.
/// Successful handoff does not stop or recreate either node, the mixer, or the engine.
@MainActor
final class SingleOutputPersistentGraph {
    enum GraphError: Error, Equatable {
        case invalidFormat, invalidSlot, invalidFrame, invalidState, occupiedSlot, staleLease
        case insufficientLead, bufferLimit, unavailableClock, renderFailed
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
    var isRunning: Bool { started && !terminal && engine.isRunning }
    var nodesPlaying: [Bool] { nodes.map(\.isPlaying) }
    /// Real native observations, independent of logical started/terminal flags. The terminal graph
    /// rejects every future schedule; a pristine empty graph also has no pending native schedules.
    var nativeOutputActive: Bool { engine.isRunning || nodes.contains(where: { $0.isPlaying }) }
    var stopObservation: SingleOutputOwnership.GraphStop {
        .init(engineStopped: !engine.isRunning, firstNodeStopped: !nodes[0].isPlaying,
              secondNodeStopped: !nodes[1].isPlaying,
              pendingSchedulesFenced: terminal ? slots.allSatisfy { $0 == nil }
                  : !started && slots.allSatisfy { $0.map { $0.start == $0.end } ?? true })
    }

    /// Lower bound derived from the native sample clock, not a wall clock or tap PCM.
    /// If either clock is unavailable during live rendering, do not claim new progress.
    func renderedFrames() throws -> AVAudioFramePosition {
        guard !terminal else { throw GraphError.invalidState }
        guard started else { return 0 }
        guard isRunning, nodesPlaying.allSatisfy({ $0 }) else { throw GraphError.invalidState }
        if offline {
            lastCursor = engine.manualRenderingSampleTime
            return lastCursor
        }
        var readings: [AVAudioFramePosition] = []
        for node in nodes {
            guard let renderTime = node.lastRenderTime,
                  let playerTime = node.playerTime(forNodeTime: renderTime),
                  playerTime.isSampleTimeValid, playerTime.sampleRate == format.sampleRate else {
                throw GraphError.unavailableClock
            }
            readings.append(playerTime.sampleTime)
        }
        guard let cursor = readings.min(), cursor >= lastCursor else { throw GraphError.unavailableClock }
        lastCursor = cursor
        return lastCursor
    }

    /// Reserve an empty physical slot for one immutable source generation. Reusing the slot does not
    /// reset its native player clock. Cross-graph and stale leases cannot schedule, seal or retire it.
    func reserve(slot: Int, at frame: AVAudioFramePosition) throws -> Lease {
        guard !terminal, !started || isRunning else { throw GraphError.invalidState }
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
        guard !slot.sealed, !started || isRunning else { throw GraphError.invalidState }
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
        guard started, slot.sealed, (try renderedFrames()) >= slot.end else { throw GraphError.invalidState }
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
                nodes.forEach { $0.play() }
            } else {
                let anchor = AVAudioTime(hostTime: mach_absolute_time() + AVAudioTime.hostTime(forSeconds: 0.08))
                nodes.forEach { $0.play(at: anchor) }
            }
            started = true
        } catch {
            invalidate()
            throw error
        }
    }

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
