import AVFoundation
import Darwin

/// A one-shot, local-file experiment. It never replaces a live item, opens a remote URL,
/// loads the whole track into RAM, touches the microphone, or promotes one output device to another.
enum SingleOutputPairError: Error {
    case unavailableFile, unsupportedFormat, invalidPosition, notPrepared, unavailableOutput
}

/// Machine-readable, privacy-safe interruption reason. Never describe this trial as silent/successful.
enum SingleOutputPairPauseReason: String, Sendable {
    case routeChanged, configurationChanged, interruption, mediaLost, mediaReset, startFailed
}

/// Actual route identity is compared in memory only. Do not write device IDs, names or this type to logs.
private struct SingleOutputRoutePort: Equatable, Sendable {
    let type, uid: String
    init(_ port: AVAudioSessionPortDescription) {
        type = port.portType.rawValue; uid = port.uid
    }

    static func outputs(_ route: AVAudioSessionRouteDescription) -> [Self] {
        route.outputs.map(Self.init).sorted { ($0.type, $0.uid) < ($1.type, $1.uid) }
    }
}

private struct SingleOutputRoute: Equatable {
    let ports: [SingleOutputRoutePort]
    let channels: Int
    let sampleRate: Double
    let category, mode: String

    init(_ session: AVAudioSession = .sharedInstance()) {
        ports = SingleOutputRoutePort.outputs(session.currentRoute)
        channels = Int(session.outputNumberOfChannels)
        sampleRate = session.sampleRate
        category = session.category.rawValue
        mode = session.mode.rawValue
    }

    var isValid: Bool {
        !ports.isEmpty && channels > 0 && sampleRate.isFinite && sampleRate > 0
    }
}

private struct SingleOutputGraphFormat: Equatable {
    let hardwareChannels, mixerChannels: AVAudioChannelCount
    let hardwareRate, mixerRate: Double

    init(_ engine: AVAudioEngine) {
        let hardware = engine.outputNode.outputFormat(forBus: 0)
        let mixer = engine.mainMixerNode.outputFormat(forBus: 0)
        hardwareChannels = hardware.channelCount; hardwareRate = hardware.sampleRate
        mixerChannels = mixer.channelCount; mixerRate = mixer.sampleRate
    }

    var isValid: Bool {
        hardwareChannels > 0 && mixerChannels > 0 && hardwareRate.isFinite && mixerRate.isFinite
            && hardwareRate > 0 && mixerRate > 0
    }
}

/// Built by ONE worker; transferred exactly once to the main actor after preparation finishes.
/// The AVAudioFile instances stay OPEN for the entire session, including scheduling completion.
private final class SingleOutputPairSources: @unchecked Sendable {
    let first, second: AVAudioFile
    let plan: SingleOutputPairPlan
    let tail, head: [AVAudioPCMBuffer]

    init(first: AVAudioFile, second: AVAudioFile, plan: SingleOutputPairPlan,
         tail: [AVAudioPCMBuffer], head: [AVAudioPCMBuffer]) {
        self.first = first; self.second = second; self.plan = plan
        self.tail = tail; self.head = head
    }

    static func load(first a: URL, second b: URL, overlap: Double) async throws -> SingleOutputPairSources {
        // Caller additionally restricts the choices to authorized, complete offline downloads.
        let localFormats: Set<String> = ["mp3", "m4a", "aac", "flac", "wav", "aiff", "aif", "caf", "mp4"]
        for url in [a, b] {
            guard url.isFileURL, (url.host ?? "").isEmpty || url.host == "localhost",
                  localFormats.contains(url.pathExtension.lowercased()),
                  try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
                throw SingleOutputPairError.unavailableFile
            }
        }
        // Reject playlists/unsupported containers before asset property loading, even when mislabeled as audio.
        let first = try read(a), second = try read(b)
        for url in [a, b] {
            let asset = AVURLAsset(url: url, options: [
                AVURLAssetReferenceRestrictionsKey: NSNumber(value: AVAssetReferenceRestrictions.forbidAll.rawValue)
            ])
            guard !(try await asset.load(.hasProtectedContent)) else {
                throw SingleOutputPairError.unavailableFile
            }
            try Task.checkCancellation()
        }
        let fmtA = first.processingFormat, fmtB = second.processingFormat
        guard let plan = SingleOutputPairPlan(firstFrames: first.length, firstRate: fmtA.sampleRate,
                                              secondFrames: second.length, secondRate: fmtB.sampleRate,
                                              overlap: overlap) else { throw SingleOutputPairError.unsupportedFormat }
        // Only the two short envelopes are materialized. Each channel is scaled on a worker;
        // outside the envelopes AVAudioPlayerNode streams segments directly from the open files.
        let tail = try envelope(first, start: first.length - plan.outgoingFadeFrames,
                                length: plan.outgoingFadeFrames, outgoing: true)
        let head = try envelope(second, start: 0, length: plan.incomingFadeFrames, outgoing: false)
        try Task.checkCancellation()
        return .init(first: first, second: second, plan: plan, tail: tail, head: head)
    }

    private static func read(_ url: URL) throws -> AVAudioFile {
        let file = try AVAudioFile(forReading: url, commonFormat: .pcmFormatFloat32, interleaved: false)
        guard (1...2).contains(file.processingFormat.channelCount), !file.processingFormat.isInterleaved,
              file.length > 0 else { throw SingleOutputPairError.unsupportedFormat }
        return file
    }

    private static func envelope(_ file: AVAudioFile, start: Int64, length: Int64,
                                 outgoing: Bool) throws -> [AVAudioPCMBuffer] {
        guard length > 0 else { return [] }
        file.framePosition = start
        var chunks: [AVAudioPCMBuffer] = [], filled: Int64 = 0
        while filled < length {
            try Task.checkCancellation()
            let n = AVAudioFrameCount(min(4096, length - filled))
            guard let block = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: n) else {
                throw SingleOutputPairError.unsupportedFormat
            }
            try file.read(into: block, frameCount: n)
            guard block.frameLength > 0, let channels = block.floatChannelData else {
                throw SingleOutputPairError.unavailableFile
            }
            for i in 0..<Int(block.frameLength) {
                let t = Double(filled + Int64(i)) / Double(length - 1)
                let gains = SingleOutputPairPlan.gains(at: t)
                let gain = outgoing ? gains.outgoing : gains.incoming
                for c in 0..<Int(block.format.channelCount) { channels[c][i] *= gain }
            }
            chunks.append(block)
            filled += Int64(block.frameLength)
        }
        return chunks
    }
}

/// NotificationCenter retains block observers even after the owner dies. UI calls stop() on exit;
/// this holder also unregisters on destruction if presentation is torn down unexpectedly.
private final class SingleOutputObservers {
    var session: [NSObjectProtocol] = []
    var configuration: NSObjectProtocol?
    func clearGraph() {
        if let configuration { NotificationCenter.default.removeObserver(configuration) }
        configuration = nil
    }
    func clear() {
        clearGraph()
        for token in session { NotificationCenter.default.removeObserver(token) }
        session.removeAll()
    }
    deinit { clear() }
}

@MainActor
final class SingleOutputPairTransport {
    private struct Graph {
        let engine: AVAudioEngine
        let a, b: AVAudioPlayerNode
    }
    private var sources: SingleOutputPairSources?
    private var graph: Graph?
    private var worker: Task<SingleOutputPairSources, any Error>?
    private let observers = SingleOutputObservers()
    private var prepareEpoch: UInt64 = 0
    private var scheduleEpoch: UInt64 = 0
    private var graphEpoch: UInt64 = 0
    private var routeAtStart: SingleOutputRoute?
    private var formatAtStart: SingleOutputGraphFormat?
    private var ownStartup: ClosedRange<UInt64>?
    private var anchor: UInt64?
    private var interrupted = false
    private var lastKnownPosition: Double = 0
    private var base: Double = 0
    private(set) var duration: Double = 0
    private(set) var transitionStart: Double = 0
    private(set) var isPlaying = false
    private(set) var pauseReason: SingleOutputPairPauseReason?

    var position: Double {
        // A stopped engine/changed output without a delivered notification must not keep the trial "playing".
        if isPlaying {
            if routeAtStart != SingleOutputRoute() {
                invalidateTrial(.routeChanged)
            } else if let graph, graph.engine.isRunning, formatAtStart == SingleOutputGraphFormat(graph.engine) {
                // still our original running graph
            } else {
                invalidateTrial(.configurationChanged)
            }
        }
        return measuredPosition()
    }

    private func measuredPosition() -> Double {
        // Never advance purely from wall time while the render graph is stalled.
        guard isPlaying else { return base }
        guard let graph, let anchor, let last = graph.engine.outputNode.lastRenderTime,
              last.isHostTimeValid, last.hostTime > anchor else { return lastKnownPosition }
        lastKnownPosition = min(duration, max(lastKnownPosition, base + AVAudioTime.seconds(forHostTime: last.hostTime - anchor)))
        return lastKnownPosition
    }

    func prepare(first: URL, second: URL, overlap: Double) async throws {
        // A cancelled UI task can first acquire MainActor after the next selection has already started.
        try Task.checkCancellation()
        stop()
        let epoch = prepareEpoch
        let task = Task.detached(priority: .userInitiated) {
            try await SingleOutputPairSources.load(first: first, second: second, overlap: overlap)
        }
        worker = task
        defer { if prepareEpoch == epoch { worker = nil } }
        let loaded = try await withTaskCancellationHandler(operation: {
            try await task.value
        }, onCancel: { task.cancel() })
        try Task.checkCancellation()
        guard epoch == prepareEpoch else { throw CancellationError() }
        sources = loaded; duration = loaded.plan.duration; transitionStart = loaded.plan.transitionStart
        installSessionObservers(epoch: epoch)
    }

    func play() throws {
        guard let source = sources else { throw SingleOutputPairError.notPrepared }
        guard !isPlaying else { return }
        guard !interrupted else { throw SingleOutputPairError.unavailableOutput }
        let startRoute = SingleOutputRoute()
        guard startRoute.isValid else {
            pauseReason = .startFailed
            discardGraph()
            throw SingleOutputPairError.unavailableOutput
        }
        // Play after a natural end is an explicit replay. Reaching the end by seek never auto-replays.
        if base >= duration { base = 0 }
        pauseReason = nil
        // An existing paused graph may describe a previous hardware route. Build before playback, not at the handoff.
        if graph != nil, routeAtStart != startRoute { discardGraph() }
        let startupBegan = mach_absolute_time()
        if graph == nil { makeGraph(source) }
        guard let g = graph else {
            pauseReason = .startFailed
            throw SingleOutputPairError.unavailableOutput
        }
        do {
            g.engine.prepare()
            try g.engine.start()
            let actualFormat = SingleOutputGraphFormat(g.engine)
            guard actualFormat.isValid, g.engine.isRunning else { throw SingleOutputPairError.unavailableOutput }
            guard startRoute == SingleOutputRoute() else {
                pauseReason = .routeChanged
                throw SingleOutputPairError.unavailableOutput
            }
            scheduleEpoch &+= 1
            let ticket = scheduleEpoch
            try schedule(g, source, at: base, ticket: ticket)
            // Synchronize BOTH node timelines at a future output host-time. There is no timer, graph
            // mutation, or play() call at the A→B boundary. Node B's cues use its native sample clock.
            let start = mach_absolute_time() + AVAudioTime.hostTime(forSeconds: 0.08)
            let when = AVAudioTime(hostTime: start)
            g.a.play(at: when); g.b.play(at: when)
            // Own setup can issue a delayed configuration notification. Commit only the actual route/format.
            guard startRoute == SingleOutputRoute(), g.engine.isRunning,
                  actualFormat == SingleOutputGraphFormat(g.engine) else {
                pauseReason = .configurationChanged
                throw SingleOutputPairError.unavailableOutput
            }
            routeAtStart = startRoute; formatAtStart = actualFormat
            ownStartup = startupBegan...mach_absolute_time()
            anchor = start; lastKnownPosition = base; isPlaying = true; pauseReason = nil
        } catch {
            if pauseReason != .routeChanged && pauseReason != .configurationChanged {
                pauseReason = .startFailed
            }
            haltGraph()
            discardGraph()
            throw error
        }
    }

    func pause() {
        guard isPlaying else { return }
        base = measuredPosition()
        haltGraph()
    }

    private func invalidateTrial(_ reason: SingleOutputPairPauseReason) {
        if isPlaying {
            // Store the reason before changing state. Paused/failed trials must never count as acoustic outcomes.
            pauseReason = reason
            // A reconfigured clock is not comparable to the prior anchor; retain the last observed position.
            base = lastKnownPosition
            haltGraph()
        }
        discardGraph()
    }

    func seek(to seconds: Double) throws {
        guard seconds.isFinite else { throw SingleOutputPairError.invalidPosition }
        guard sources != nil else { throw SingleOutputPairError.notPrepared }
        let resume = isPlaying
        if resume { pause() }
        base = max(0, min(duration, seconds))
        if resume && base < duration { try play() }
    }

    func stop() {
        prepareEpoch &+= 1
        worker?.cancel(); worker = nil
        observers.clear()
        haltGraph()
        discardGraph()
        sources = nil; duration = 0; transitionStart = 0; base = 0
        interrupted = false; lastKnownPosition = 0; pauseReason = nil
    }

    private func haltGraph() {
        scheduleEpoch &+= 1
        isPlaying = false; anchor = nil
        guard let g = graph else { return }
        g.engine.pause()
        g.a.stop(); g.b.stop()
    }

    private func discardGraph() {
        graphEpoch &+= 1
        observers.clearGraph()
        graph = nil; routeAtStart = nil; formatAtStart = nil; ownStartup = nil
    }

    private func buildGraph(_ source: SingleOutputPairSources) -> Graph {
        let engine = AVAudioEngine(), a = AVAudioPlayerNode(), b = AVAudioPlayerNode()
        engine.attach(a); engine.attach(b)
        let mix = engine.mainMixerNode
        engine.connect(a, to: mix, fromBus: 0, toBus: 0, format: source.first.processingFormat)
        engine.connect(b, to: mix, fromBus: 0, toBus: 1, format: source.second.processingFormat)
        // Constant -3.1 dB headroom for coherent material during an equal-power overlap.
        mix.outputVolume = 0.7
        return .init(engine: engine, a: a, b: b)
    }

    private func makeGraph(_ source: SingleOutputPairSources) {
        let graph = buildGraph(source)
        self.graph = graph
        let engine = graph.engine
        graphEpoch &+= 1
        let identity = graphEpoch
        observers.clearGraph()
        observers.configuration = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange,
                                                                      object: engine, queue: nil) { @Sendable [weak self] _ in
            // Apple posts on an internal queue. No synchronous graph teardown, actor assertion or wait here.
            let emitted = mach_absolute_time()
            Task { @MainActor [weak self] in
                guard let self, let existing = self.graph, self.graphEpoch == identity else { return }
                // Ignore only a queued notification emitted by our explicit startup, and only after verifying
                // the *same* running hardware/mixer and actual output. Never hide a stopped/reconfigured graph.
                if SingleOutputNotificationPolicy.ignoreStartupConfiguration(
                    playing: self.isPlaying, duringOwnSetup: self.ownStartup?.contains(emitted) == true,
                    running: existing.engine.isRunning, routeSame: self.routeAtStart == SingleOutputRoute(),
                    formatSame: self.formatAtStart == SingleOutputGraphFormat(existing.engine)) { return }
                self.invalidateTrial(.configurationChanged) // rebuild explicitly on Play; never auto-resume
            }
        }
    }

    private enum Part {
        case segment(AVAudioFile, Int64, Int64)
        case buffer(AVAudioPCMBuffer)
    }

    private func schedule(_ g: Graph, _ source: SingleOutputPairSources, at time: Double, ticket: UInt64?) throws {
        let p = source.plan
        guard let cursor = p.cursor(at: time) else { throw SingleOutputPairError.invalidPosition }
        let firstAt = cursor.firstAt
        let prefix = p.firstFrames - p.outgoingFadeFrames
        var outgoing: [Part] = []
        if firstAt < prefix { outgoing.append(.segment(source.first, firstAt, prefix - firstAt)) }
        outgoing += try Self.buffers(source.tail, skipping: max(0, firstAt - prefix))

        let secondAt = cursor.secondAt
        var incoming = try Self.buffers(source.head, skipping: secondAt)
        let bodyAt = max(secondAt, p.incomingFadeFrames)
        if bodyAt < p.secondFrames { incoming.append(.segment(source.second, bodyAt, p.secondFrames - bodyAt)) }
        guard !incoming.isEmpty else { throw SingleOutputPairError.unavailableFile }
        let delay = cursor.secondDelay
        enqueue(outgoing, on: g.a, firstAt: nil, end: nil)
        let begin = delay > 0 ? AVAudioTime(sampleTime: delay, atRate: p.secondRate) : nil
        guard let ticket else {
            // Manual offline rendering has no audio device and no played-back completion. Only source scheduling.
            enqueue(incoming, on: g.b, firstAt: begin, end: nil)
            return
        }
        enqueue(incoming, on: g.b, firstAt: begin) { [weak self] in
            // Never stop/reschedule from inside the audio completion callback; old callbacks cannot stop a replay.
            Task { @MainActor [weak self] in
                guard let self, self.scheduleEpoch == ticket, self.isPlaying else { return }
                _ = self.position
                guard self.isPlaying, self.scheduleEpoch == ticket else { return }
                self.base = self.duration
                self.haltGraph()
            }
        }
    }

    private static func buffers(_ chunks: [AVAudioPCMBuffer], skipping: Int64) throws -> [Part] {
        var skip = skipping, parts: [Part] = []
        for chunk in chunks {
            let count = Int64(chunk.frameLength)
            if skip >= count { skip -= count; continue }
            if skip == 0 { parts.append(.buffer(chunk)); continue }
            // Only a seek INTO an envelope needs a slice, at most one 4096-frame buffer per deck.
            let n = AVAudioFrameCount(count - skip)
            guard let slice = AVAudioPCMBuffer(pcmFormat: chunk.format, frameCapacity: n),
                  let dest = slice.floatChannelData, let src = chunk.floatChannelData else {
                throw SingleOutputPairError.unsupportedFormat
            }
            slice.frameLength = n
            for c in 0..<Int(chunk.format.channelCount) {
                dest[c].update(from: src[c] + Int(skip), count: Int(n))
            }
            parts.append(.buffer(slice)); skip = 0
        }
        return parts
    }

    private func enqueue(_ parts: [Part], on node: AVAudioPlayerNode, firstAt: AVAudioTime?,
                         end: (@Sendable () -> Void)?) {
        for (i, part) in parts.enumerated() {
            let at = i == 0 ? firstAt : nil
            let last = i == parts.count - 1 ? end : nil
            switch part {
            case let .segment(file, start, count):
                if let last {
                    node.scheduleSegment(file, startingFrame: start, frameCount: AVAudioFrameCount(count), at: at,
                                         completionCallbackType: .dataPlayedBack, completionHandler: Self.completed(last))
                } else {
                    node.scheduleSegment(file, startingFrame: start, frameCount: AVAudioFrameCount(count),
                                         at: at, completionHandler: nil)
                }
            case let .buffer(chunk):
                if let last {
                    node.scheduleBuffer(chunk, at: at, options: [], completionCallbackType: .dataPlayedBack, completionHandler: Self.completed(last))
                } else {
                    node.scheduleBuffer(chunk, at: at, options: [], completionHandler: nil)
                }
            }
        }
    }

    #if DEBUG
    /// XCTest-only, capped at one second of synthetic output. The same decode, envelopes, scheduling,
    /// graph and mixer run here; offline mode never reaches a device and cannot establish audibility.
    func renderCheckWindow(at seconds: Double, frames: Int) throws -> [Float] {
        try renderCheckStereoWindow(at: seconds, frames: frames).left
    }

    /// Retain the two independent channels for the stereo regression; never publish PCM in the journal.
    func renderCheckStereoWindow(at seconds: Double, frames: Int) throws -> (left: [Float], right: [Float]) {
        guard !isPlaying, let source = sources, source.plan.cursor(at: seconds) != nil,
              (1...48_000).contains(frames),
              let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2) else {
            throw SingleOutputPairError.invalidPosition
        }
        let g = buildGraph(source)
        try g.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 4096)
        defer { g.a.stop(); g.b.stop(); g.engine.stop() }
        try schedule(g, source, at: seconds, ticket: nil)
        try g.engine.start()
        g.a.play(); g.b.play()
        guard let block = AVAudioPCMBuffer(pcmFormat: g.engine.manualRenderingFormat, frameCapacity: 4096) else {
            throw SingleOutputPairError.unsupportedFormat
        }
        var leftResult: [Float] = [], rightResult: [Float] = [], retries = 0
        leftResult.reserveCapacity(frames); rightResult.reserveCapacity(frames)
        while leftResult.count < frames {
            let count = AVAudioFrameCount(min(frames - leftResult.count, Int(block.frameCapacity)))
            switch try g.engine.renderOffline(count, to: block) {
            case .success:
                guard block.frameLength > 0, block.format.channelCount == 2,
                      let channels = block.floatChannelData else {
                    throw SingleOutputPairError.unavailableOutput
                }
                leftResult.append(contentsOf: UnsafeBufferPointer(start: channels[0], count: Int(block.frameLength)))
                rightResult.append(contentsOf: UnsafeBufferPointer(start: channels[1], count: Int(block.frameLength)))
            case .cannotDoInCurrentContext where retries < 20:
                retries += 1
            default:
                throw SingleOutputPairError.unavailableOutput
            }
        }
        return (leftResult, rightResult)
    }
    #endif

    nonisolated private static func completed(_ end: @escaping @Sendable () -> Void)
        -> @Sendable (AVAudioPlayerNodeCompletionCallbackType) -> Void {
        { _ in end() }
    }

    private func installSessionObservers(epoch: UInt64) {
        let center = NotificationCenter.default
        for name in [AVAudioSession.interruptionNotification, AVAudioSession.routeChangeNotification,
                     AVAudioSession.mediaServicesWereResetNotification, AVAudioSession.mediaServicesWereLostNotification] {
            let token = center.addObserver(forName: name, object: nil, queue: .main) { @Sendable [weak self] note in
                let event = note.name
                let interruption = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
                let routeReason = (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? NSNumber)?.uintValue
                let oldPorts = (note.userInfo?[AVAudioSessionRouteChangePreviousRouteKey] as? AVAudioSessionRouteDescription)
                    .map(SingleOutputRoutePort.outputs)
                MainActor.assumeIsolated {
                    guard let self, self.prepareEpoch == epoch else { return }
                    switch event {
                    case AVAudioSession.mediaServicesWereResetNotification, AVAudioSession.mediaServicesWereLostNotification:
                        // Never call transport operations on an invalidated media server graph or decoder.
                        self.discardGraph()
                        self.stop() // handles/decoder are invalid too; only a new explicit prepare may use the output
                        self.pauseReason = event == AVAudioSession.mediaServicesWereResetNotification ? .mediaReset : .mediaLost
                    case AVAudioSession.interruptionNotification:
                        self.interrupted = interruption != AVAudioSession.InterruptionType.ended.rawValue
                        if self.interrupted { self.invalidateTrial(.interruption) }
                    default:
                        let actual = SingleOutputRoute()
                        // The UI's own .playback setup may deliver a delayed category-change event AFTER Play.
                        // Reject it ONLY when the actual output/configuration stayed the same and any previous
                        // route metadata is consistent. Never suppress new/old device or unspecified events.
                        if SingleOutputNotificationPolicy.ignoreCategoryChange(
                            categoryOnly: routeReason == AVAudioSession.RouteChangeReason.categoryChange.rawValue,
                            currentValid: actual.isValid, routeSame: self.routeAtStart == actual,
                            previousConsistent: oldPorts == nil || oldPorts == actual.ports) { return }
                        self.invalidateTrial(.routeChanged)
                    }
                }
            }
            observers.session.append(token)
        }
    }
}
