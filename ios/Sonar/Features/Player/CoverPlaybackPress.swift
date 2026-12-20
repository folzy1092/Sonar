import Foundation

/// Классификация касания обложки по самим событиям; отдельного таймера удержания нет.
struct CoverPlaybackPress {
    struct Key: Equatable {
        let ref: String
        let generation: Int
    }

    enum Result: Equatable { case waiting, tap(Key), reject }

    let key: Key
    let x: Double
    let y: Double
    let timestamp: Double
    private var finished = false

    init(key: Key, x: Double, y: Double, timestamp: Double) {
        self.key = key
        self.x = x
        self.y = y
        self.timestamp = timestamp
    }

    mutating func sample(x: Double, y: Double, timestamp: Double, key: Key?, ended: Bool) -> Result {
        let dx = x - self.x
        let dy = y - self.y
        let duration = timestamp - self.timestamp
        guard !finished, key == self.key, dx * dx + dy * dy <= 64, duration >= 0, duration < 0.38 else {
            finished = true
            return .reject
        }
        if ended {
            finished = true
            return .tap(self.key)
        }
        return .waiting
    }

    mutating func cancel() { finished = true }
}
