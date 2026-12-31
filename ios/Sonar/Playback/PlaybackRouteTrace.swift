import AVFoundation
import MediaToolbox

/// Только наблюдение. Номер относится к объекту, не к адресу, треку или номеру слота.
/// Ссылки слабые, журнал не продлевает жизнь плеера, элемента или его графа.
@MainActor
final class PlaybackRouteTrace {
    typealias Field = PlaybackTrace.Field

    final class Identity {
        weak var owner: AnyObject?
        let id: Int
        let created: Int
        var prepared = -1
        var attached = -1
        var playRequest = -1
        init(_ object: AnyObject, id: Int, created: Int) {
            owner = object
            self.id = id
            self.created = created
        }
    }
    private var objects: [ObjectIdentifier: Identity] = [:]
    private var next = 0
    private(set) var generation = 0
    private(set) var changedAt = -Double.infinity
    private var lastHeartbeat = -Double.infinity
    private var latestActionMarker = 0
    private var lastManualRate = -Double.infinity
    private var lastManualRateMarker: Int?

    @discardableResult
    func identify(_ object: AnyObject) -> Identity {
        let key = ObjectIdentifier(object)
        if let old = objects[key], old.owner === object { return old }
        if objects.count >= 24 { objects = objects.filter { $0.value.owner != nil } }
        next += 1
        let identity = Identity(object, id: next, created: generation)
        objects[key] = identity
        return identity
    }

    func requestedPlay(_ item: AnyObject) {
        identify(item).playRequest = generation
    }

    func change(at now: Double) {
        generation += 1
        changedAt = now
    }

    func firstAction(_ marker: Int) -> Bool {
        guard latestActionMarker != marker else { return false }
        latestActionMarker = marker
        return true
    }

    /// A slider may issue many writes per second. Retain at most one pair
    /// per half second, except the first explicitly marked rate action.
    /// No rate/audio control or timer is introduced by this gate.
    func manualRate(at now: Double, marker: Int?) -> (record: Bool, markAction: Bool) {
        guard now.isFinite else { return (false, false) }
        let first = marker != nil && marker != lastManualRateMarker
        guard first || now - lastManualRate >= 0.5 else { return (false, false) }
        lastManualRate = now
        if let marker { lastManualRateMarker = marker }
        return (true, first)
    }

    func heartbeat(at now: Double) -> Bool {
        guard now - lastHeartbeat >= 5 else { return false }
        lastHeartbeat = now
        return true
    }

    /// Пропуск при приостановке приложения обозначается фактическим временем следующего
    /// среза. Не воспроизводим несколько пропущенных состояний одним и тем же замером.
    static let checkpoints = [50, 100, 250, 500, 1_000, 2_000, 5_000]
    static func nextPoint(after previous: Int, elapsed: Int) -> Int? {
        checkpoints.last { $0 > previous && $0 <= elapsed }
    }

    static func session(_ session: AVAudioSession) -> [Field] {
        let categories: [AVAudioSession.Category] = [.playback, .ambient, .soloAmbient, .playAndRecord, .record, .multiRoute]
        let modes: [AVAudioSession.Mode] = [.default, .voiceChat, .videoChat, .gameChat, .measurement, .spokenAudio,
                                             .moviePlayback, .videoRecording, .voicePrompt]
        return [.init("category", categories.firstIndex(of: session.category) ?? -1),
                .init("mode", modes.firstIndex(of: session.mode) ?? -1),
                .init("options", Int(truncatingIfNeeded: session.categoryOptions.rawValue)),
                .init("hz", PlaybackFlight.ms(session.sampleRate / 1000)),
                .init("ioUs", PlaybackFlight.ms(session.ioBufferDuration * 1000)),
                .init("latencyUs", PlaybackFlight.ms(session.outputLatency * 1000)),
                .init("channels", session.outputNumberOfChannels),
                .init("volumeMilli", PlaybackTrace.rateMilli(session.outputVolume)),
                .init("secondary", session.secondaryAudioShouldBeSilencedHint),
                .init("otherAudio", session.isOtherAudioPlaying),
                .init("preferredHz", PlaybackFlight.ms(session.preferredSampleRate / 1000)),
                .init("preferredIoUs", PlaybackFlight.ms(session.preferredIOBufferDuration * 1000)),
                .init("maxOutChannels", session.maximumOutputNumberOfChannels),
                .init("outPorts", session.currentRoute.outputs.count)]
    }

    // Публичные геттеры AVPlayer, доступные с iOS 26 и 27. CI также собирает с SDK 18.
    // В старом SDK проверяем селектор перед KVC. -1 означает «нет замера».
    static func outputFlags(_ player: AVPlayer) -> [Field] {
        var suppression = -1, disconnected = -1
        if #available(iOS 26, *) {
            #if compiler(>=6.2)
            suppression = player.audioOutputSuppressedDueToNonMixableAudioRoute ? 1 : 0
            #else
            suppression = flag(player, "audioOutputSuppressedDueToNonMixableAudioRoute")
            #endif
        }
        if #available(iOS 27, *) {
            #if compiler(>=6.4)
            disconnected = player.disconnectedFromSystemAudio ? 1 : 0
            #else
            disconnected = flag(player, "disconnectedFromSystemAudio")
            #endif
        }
        return [.init("suppressed", suppression), .init("disconnected", disconnected)]
    }

    private static func flag(_ player: AVPlayer, _ name: String) -> Int {
        guard player.responds(to: NSSelectorFromString(name)) else { return -1 }
        return (player.value(forKey: name) as? NSNumber)?.intValue ?? -1
    }

    func deck(slot: Int, player: AVQueuePlayer, item: AVPlayerItem?, wrapper: BlendPlayerDeck?,
              primary: AVPlayerItem?, preload: AVPlayerItem?, now: Double, logs: Bool) -> [Field] {
        let transport = identify(player)
        var fields: [Field] = [.init("slot", slot), .init("player", transport.id), .init("playerBorn", transport.created),
            .init("state", player.timeControlStatus.rawValue), .init("rate", PlaybackTrace.rateMilli(player.rate)),
            .init("gain", PlaybackTrace.rateMilli(player.volume)), .init("muted", player.isMuted),
            .init("external", player.isExternalPlaybackActive)]
        let waiting: StaticString
        switch player.reasonForWaitingToPlay {
        case .evaluatingBufferingRate: waiting = "buffer_rate"
        case .toMinimizeStalls: waiting = "minimize_stalls"
        case .noItemToPlay: waiting = "no_item"
        case nil: waiting = "none"
        default: waiting = "other"
        }
        fields += [.init("waiting", fixed: waiting), .init("playerStatus", player.status.rawValue)]
        fields += Self.outputFlags(player)
        guard let item else { return fields + [.init("item", 0)] }
        let key = identify(item)
        let mix = item.audioMix
        let tap = mix?.inputParameters.first(where: { $0.audioTapProcessor != nil })?.audioTapProcessor
        let timebase = item.timebase
        let owns = player.currentItem === item
        fields.append(Field("item", key.id))
        fields.append(Field("itemBorn", key.created))
        fields.append(Field("prepared", key.prepared))
        fields.append(Field("attached", key.attached))
        fields.append(Field("playRequested", key.playRequest))
        fields.append(Field("serial", wrapper?.traceSerial ?? -1))
        fields.append(Field("native", owns))
        fields.append(Field("primary", item === primary))
        fields.append(Field("preload", item === preload))
        fields.append(Field("mix", mix.map { identify($0).id } ?? 0))
        fields.append(Field("tap", tap.map { identify($0).id } ?? 0))
        fields.append(Field("timebase", timebase.map { identify($0).id } ?? 0))
        fields.append(Field("clockRate", timebase.map { PlaybackFlight.ms(CMTimebaseGetEffectiveRate($0)) } ?? -1))
        let position = item.currentTime().seconds
        fields.append(Field("posMs", PlaybackFlight.ms(position)))
        let ahead = item.loadedTimeRanges.compactMap { value -> Double? in
            let range = value.timeRangeValue
            let start = range.start.seconds, end = CMTimeRangeGetEnd(range).seconds
            guard position.isFinite, start.isFinite, end.isFinite, start <= position, end >= position else { return nil }
            return end - position
        }.max()
        fields.append(Field("bufferAheadMs", ahead.map { PlaybackFlight.ms($0) } ?? -1))
        fields.append(Field("status", item.status.rawValue))
        fields += [.init("empty", item.isPlaybackBufferEmpty), .init("keepUp", item.isPlaybackLikelyToKeepUp),
                   .init("ranges", item.loadedTimeRanges.count)]
        if let error = item.error { fields += PlaybackTrace.failure(error) }
        if logs {
            fields += [.init("access", item.accessLog()?.events.count ?? -1),
                       .init("lastError", item.errorLog()?.events.last?.errorStatusCode ?? 0)]
        }
        if let dsp = wrapper?.dsp {
            let sample = dsp.pcmObservation
            let format = dsp.routeFormat
            fields.append(Field("prepares", sample.prepares))
            fields.append(Field("unprepares", sample.unprepares))
            let age = sample.block == 0 ? -1 : PlaybackFlight.ms(now - BlendClock.seconds(ticks: sample.block))
            // Instant observation of a lane, not proof of acoustic output or a new handoff epoch.
            let fresh = sample.block > max(sample.began, sample.lastBad) && age >= 0 && PlaybackOutputWatch.isFresh(age)
            fields.append(Field("ageMs", age))
            fields.append(Field("laneFresh", fresh))
            fields.append(Field("laneInDb", fresh ? PlaybackOutputWatch.db(sample.inputPeak) ?? -999 : -999))
            fields.append(Field("laneOutDb", fresh ? PlaybackOutputWatch.db(sample.outputPeak) ?? -999 : -999))
            fields.append(Field("laneProgram", fresh ? (sample.programActive.map { $0 ? 1 : 0 } ?? -1) : -1))
            fields.append(Field("laneFxMask", fresh ? (sample.effectsMask ?? -1) : -1))
            fields.append(Field("laneDipMilli", fresh ? PlaybackTrace.rateMilli(sample.appliedDip) : -1))
            fields.append(Field("valid", sample.validBlocks))
            fields.append(Field("bad", sample.badBlocks))
            fields.append(Field("badMask", format.badMask))
            fields.append(Field("badCode", format.badCode))
            fields.append(Field("tapHz", PlaybackFlight.ms(format.rate / 1000)))
            fields.append(Field("tapCh", format.channels))
            fields.append(Field("format", format.id))
            fields.append(Field("flags", format.flags))
            fields.append(Field("bits", format.bits))
            fields.append(Field("stride", format.stride))
            fields.append(Field("maxFrames", format.maxFrames))
        }
        return fields
    }
}
