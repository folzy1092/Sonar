import Foundation

/// Интервалы по настенным часам. Позиция в записи служит для порога, а не для длительности дня.
struct PlaySpan: Codable, Equatable, Sendable {
    let start: Date
    var end: Date
}

struct ListeningIntervals {
    private(set) var spans: [PlaySpan] = []
    private var wall: Date?

    mutating func pause() { wall = nil }

    mutating func promoted(seconds: Double, now: Date) {
        spans = seconds.isFinite && seconds > 0 ? [PlaySpan(start: now.addingTimeInterval(-seconds), end: now)] : []
        wall = now
    }

    mutating func tick(_ now: Date, delta: Double) {
        defer { wall = now }
        guard let wall, now > wall, delta > 0, delta < 2 else { return }
        let start = now.timeIntervalSince(wall) < 2 ? wall : now.addingTimeInterval(-min(delta, 0.5))
        if spans.last?.end == start { spans[spans.count - 1].end = now }
        else { spans.append(PlaySpan(start: start, end: now)) }
    }
}
