/// Исходная позиция и ширина фиксируются при касании и не пересчитываются
/// от бегущих часов или новой геометрии посреди жеста.
struct RelativeTimelineScrub {
    struct Key: Equatable {
        let ref: String
        let generation: Int
        let connectionEpoch: Int?

        init(ref: String, generation: Int, connectionEpoch: Int? = nil) {
            self.ref = ref
            self.generation = generation
            self.connectionEpoch = connectionEpoch
        }
    }

    struct Playback {
        let key: Key
        let position: Double
        let duration: Double
    }

    enum Result: Equatable {
        case none
        case reject
        case preview(Double)
        case commit(Double)
    }

    private static let slop = 8.0
    private static let maxTapTime = 0.4

    let playback: Playback
    private let width: Double
    private let x: Double
    private let y: Double
    private let timestamp: Double
    private var lastX: Double
    private var translated = 0.0
    private var dragging = false
    private var finished = false

    init?(playback: Playback, width: Double, x: Double, y: Double, timestamp: Double) {
        guard width.isFinite, width > 0, playback.duration.isFinite, playback.duration > 0,
              playback.position.isFinite, x.isFinite, y.isFinite, timestamp.isFinite else { return nil }
        self.playback = playback
        self.width = width
        self.x = x
        lastX = x
        self.y = y
        self.timestamp = timestamp
    }

    mutating func sample(x: Double, y: Double, timestamp: Double, key: Key?, ended: Bool) -> Result {
        guard !finished else { return .none }
        guard key == playback.key, x.isFinite, y.isFinite, timestamp.isFinite else { return cancel() }
        let dx = x - self.x
        let dy = y - self.y
        if !dragging, max(abs(dx), abs(dy)) >= Self.slop {
            guard abs(dx) > abs(dy) else { return cancel() }
            dragging = true
        }
        if dragging {
            // Меняем чувствительность только для нового движения, без скачка при смене уровня.
            let divisor = abs(dy) >= 76 ? 10.0 : (abs(dy) >= 32 ? 4.0 : 1.0)
            translated += (x - lastX) / divisor
            lastX = x
            let position = clamp(playback.position + translated / width * playback.duration)
            if ended {
                finished = true
                return .commit(position)
            }
            return .preview(position)
        }
        guard ended else { return .none }
        let tapTime = timestamp - self.timestamp
        guard (0 ... Self.maxTapTime).contains(tapTime) else { return cancel() }
        finished = true
        return .commit(clamp(x / width * playback.duration))
    }

    mutating func cancel() -> Result {
        guard !finished else { return .none }
        finished = true
        return .reject
    }

    private func clamp(_ position: Double) -> Double {
        min(playback.duration, max(0, position))
    }
}
