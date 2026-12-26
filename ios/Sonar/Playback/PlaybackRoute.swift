import AVFoundation

/// Actual route identity is compared in memory only. Do not write device IDs, names or this type to logs.
struct SingleOutputRoutePort: Equatable, Sendable {
    let type, uid: String
    init(_ port: AVAudioSessionPortDescription) {
        type = port.portType.rawValue; uid = port.uid
    }

    static func outputs(_ route: AVAudioSessionRouteDescription) -> [Self] {
        route.outputs.map(Self.init).sorted { ($0.type, $0.uid) < ($1.type, $1.uid) }
    }
}

struct SingleOutputRoute: Equatable {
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

/// Только наблюдение прохождения сигнала через обработчик. Оно ничего
/// не говорит о громкости устройства и о том, слышит ли пользователь музыку.
struct PlaybackRoute: Equatable {
    enum Family {
        case wired, bluetooth, airPlay, speaker, other

        init(_ ports: [AVAudioSession.Port]) {
            guard ports.count == 1, let port = ports.first else { self = .other; return }
            switch port {
            case .headphones: self = .wired
            case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE: self = .bluetooth
            case .airPlay: self = .airPlay
            case .builtInSpeaker: self = .speaker
            default: self = .other
            }
        }
    }
    enum Processing { case confirmed, unknown, hls }
    let family: Family
    let processing: Processing

    /// Граница подтверждения сдвигается при смене устройства, даже если
    /// профиль Bluetooth и частота у обоих совпадают. ID остаются в памяти.
    struct Monitor {
        private var lastRoute: SingleOutputRoute?
        private var lastRevision: Int?
        private var lastGeneration: Int?
        private var since = 0.0

        mutating func sample(route: SingleOutputRoute, revision: Int, generation: Int, hls: Bool,
                             playing: Bool, external: Bool, block: Double, now: Double) -> PlaybackRoute {
            let family = Family(route.ports.map { AVAudioSession.Port(rawValue: $0.type) })
            let ready = playing && !external && !hls && family != .other && route.isValid
            if !ready || lastRoute != route || lastRevision != revision || lastGeneration != generation {
                lastRoute = route
                lastRevision = revision
                lastGeneration = generation
                since = now
            }
            let fresh = block > since && (0...0.25).contains(now - block)
            return PlaybackRoute(family: family, processing: hls ? .hls : ready && fresh ? .confirmed : .unknown)
        }
    }
}
