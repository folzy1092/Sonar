import Foundation

enum WaveDiscovery: Equatable, Sendable {
    case low, medium, high

    init(_ raw: String?) {
        switch raw {
        case "low": self = .low
        case "high": self = .high
        default: self = .medium
        }
    }

    private func target(_ count: Int) -> Int {
        let tenths = self == .low ? 1 : self == .medium ? 4 : 7
        return count / 10 * tenths + ((count % 10) * tenths + 5) / 10
    }

    struct Choice {
        let reference: String
        let artist: String
        let seed: String?
        let known: Bool
        let fresh: Bool
        let forgotten: Bool
        var evidence: Int = 0
    }

    /// Совпадает с windows/src-tauri/src/wave_discovery.rs и WaveDiscovery.kt.
    func order(_ ranked: [Choice], count: Int, served: [String: Int], tail: Set<String>,
               artistCap: Int, sessionCap: Int, seedCap: Int) -> [Int] {
        let size = min(count, ranked.count)
        guard size > 0 else { return [] }
        var out: [Int] = []
        var artists: [String: Int] = [:]
        var seeds: [String: Int] = [:]
        var used = Set<String>()
        var unknown = 0
        var forgotten = 0
        while out.count < size {
            let wantUnknown = target(out.count + 1) > unknown
            let wantForgotten = [2, 5, 8].filter { $0 <= out.count }.count > forgotten
            let last = out.last.map { ranked[$0].artist }
            var best: (index: Int, score: Int)?
            for (index, track) in ranked.enumerated() {
                let played = artists[track.artist, default: 0]
                guard !used.contains(track.reference), !(out.isEmpty && tail.contains(track.artist)),
                      last != track.artist, played < artistCap, played + served[track.artist, default: 0] < sessionCap
                else { continue }
                let capped = track.seed.map { seeds[$0, default: 0] >= seedCap } ?? false
                let score = track.evidence * 16 + (track.fresh ? 0 : 8) + (track.known == wantUnknown ? 4 : 0)
                    + (capped ? 2 : 0) + (track.forgotten == wantForgotten ? 0 : 1)
                if best.map({ score < $0.score }) ?? true { best = (index, score) }
            }
            guard let index = best?.index else { break }
            let track = ranked[index]
            used.insert(track.reference)
            artists[track.artist, default: 0] += 1
            if let seed = track.seed { seeds[seed, default: 0] += 1 }
            if !track.known { unknown += 1 }
            if track.forgotten { forgotten += 1 }
            out.append(index)
        }
        return out
    }
}
