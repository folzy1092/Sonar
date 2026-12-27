import Foundation

/// Время по порядку воспроизведения. На каждом тике меняется только позиция, без обхода очереди.
enum QueueTime: Equatable {
    case unbounded, unknown, estimate(seconds: Double, rate: Double)

    static func estimate(_ lengths: [Double], rate: Double, overlap: Double,
                         entry: (start: Double, skip: Double)? = nil) -> Self {
        guard !lengths.isEmpty, rate.isFinite, rate > 0 else { return .unknown }
        var total = 0.0
        for (i, length) in lengths.enumerated() {
            guard length > 0, length.isFinite else { return .unknown }
            total += length / rate
            guard i > 0 else { continue }
            let from = lengths[i - 1]
            if i == 1, let entry, (0...from).contains(entry.start), (0..<length).contains(entry.skip) {
                total -= (from - entry.start + entry.skip) / rate
            } else {
                total -= Fades.overlapSpan(seconds: overlap, outgoing: from / rate, incoming: length / rate)
            }
        }
        return total.isFinite ? .estimate(seconds: total, rate: rate) : .unknown
    }
}
