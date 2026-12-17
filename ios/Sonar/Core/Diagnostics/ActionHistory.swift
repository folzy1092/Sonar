import Foundation

/// Only enum values and local sequence numbers are persisted.
enum DiagnosticAction: String, Sendable {
    case start, foreground, background, open, screen, close, player, settings
    case home, library, search, profile, playlist, artist, album, friends, community, rooms
    case play, pause, next, source, offline, online, load, file, hls, cancel, error
    case stats, security, privacy, subscription, look, appIcon, tabs, audio, playerView
    case queue, taste, miniPlayer, gestures, soundcloud, yandex, youtube, apiKey, general, updates, storage
}

struct ActionHistory: Sendable {
    private let start = DispatchTime.now().uptimeNanoseconds
    private var serial = 0
    private var last = ""
    private var lines: [String] = []
    var text: String { lines.joined() }

    mutating func add(_ action: DiagnosticAction, _ target: DiagnosticAction? = nil, op: Int? = nil) -> Int {
        let label = action.rawValue + (target.map { " " + $0.rawValue } ?? "") + (op.map { " #\($0)" } ?? "")
        guard label != last || action == .load else { return serial }
        serial += 1
        last = label
        let ms = (DispatchTime.now().uptimeNanoseconds - start) / 1_000_000
        if lines.count == 50 { lines.removeFirst() }
        lines.append("\(serial) +\(ms)ms \(label)\n")
        return serial
    }

    static func recover(_ text: String) -> String {
        text.split(separator: "\n", omittingEmptySubsequences: false).dropLast().reversed().lazy.compactMap { line -> String? in
            let parts = line.split(separator: " ")
            guard line.utf8.count <= 160, (3...5).contains(parts.count), UInt(parts[0]) != nil,
                  parts[1].hasPrefix("+"), parts[1].hasSuffix("ms"), UInt(parts[1].dropFirst().dropLast(2)) != nil,
                  DiagnosticAction(rawValue: String(parts[2])) != nil,
                  parts.dropFirst(3).allSatisfy({ DiagnosticAction(rawValue: String($0)) != nil ||
                      ($0.hasPrefix("#") && UInt($0.dropFirst()) != nil) }) else { return nil }
            return String(line) + "\n"
        }.prefix(50).reversed().joined()
    }
}
