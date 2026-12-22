import Foundation

/// Local, opt-in-to-send playback timeline. Fixed vocabulary: no URLs, file paths, titles, IDs
/// from providers, HTTP headers, NSError descriptions/userInfo, or Bluetooth device names.
enum PlaybackTrace {
    static let exportBytes = 2 * 1024 * 1024
    static func rateMilli(_ value: Float?) -> Int {
        guard let value, value.isFinite, abs(value) <= 100 else { return -1 }
        return Int((value * 1000).rounded())
    }

    enum Lane: String { case current, preload, blendB, promoted }
    struct Field {
        let text: String
        init(_ key: StaticString, _ value: Int) { text = "\(key)=\(value)" }
        init(_ key: StaticString, _ value: Bool) { text = "\(key)=\(value ? 1 : 0)" }
        init(_ key: StaticString, fixed value: StaticString) { text = "\(key)=\(value)" }
        // Dynamic text is accepted only from this closed vocabulary.
        init(_ key: StaticString, tag: String?) {
            let allowed = ["sc","ym","yt","vk","sp","local","unavailable","preview","premium","failed","preferred","pinned",
                           "pcm_fresh","hls_transport","timeout","stopped"]
            text = "\(key)=\(tag.flatMap { allowed.contains($0) ? $0 : nil } ?? "none")"
        }
    }

    /// The caller can supply a typed provider HTTP code, never the body or message containing it.
    static func failure(_ error: Error?, http: Int? = nil) -> [Field] {
        guard let error else { return [Field("error", fixed: "unknown")] }
        var e = error as NSError
        for _ in 0..<4 {
            if e.domain == NSURLErrorDomain {
                let reason: StaticString
                switch e.code {
                case NSURLErrorCancelled: reason = "cancelled"
                case NSURLErrorNotConnectedToInternet: reason = "offline"
                case NSURLErrorNetworkConnectionLost: reason = "connection_lost"
                case NSURLErrorTimedOut: reason = "timeout"
                case NSURLErrorDNSLookupFailed, NSURLErrorCannotFindHost: reason = "dns"
                case NSURLErrorCannotConnectToHost: reason = "connect"
                default: reason = "transport"
                }
                return [Field("error", fixed: reason), Field("urlCode", e.code)]
            }
            guard let next = e.userInfo[NSUnderlyingErrorKey] as? NSError, next !== e else { break }
            e = next
        }
        if let http, (100...599).contains(http) {
            return [Field("error", fixed: http == 401 ? "rejected_401" : "http"), Field("status", http)]
        }
        if error is CancellationError { return [Field("error", fixed: "cancelled")] }
        let family: StaticString
        switch e.domain {
        case "AVFoundationErrorDomain": family = "av"
        case "CoreMediaErrorDomain": family = "media"
        case NSOSStatusErrorDomain: family = "audio"
        default: return [Field("error", fixed: "other")]
        }
        return [Field("error", fixed: family), Field("code", e.code)]
    }

    struct Attempt {
        let id: Int
        let track: Int
        let generation: Int
        let lane: Lane
        let start: TimeInterval

        func line(_ stage: StaticString, fields: [Field] = [], now: TimeInterval = ProcessInfo.processInfo.systemUptime,
                  date: Date = Date()) -> String {
            "\(LogLine.stamp(date)) PLAY op=\(id) track=\(track) gen=\(generation) lane=\(lane.rawValue) +\(Int(max(0, now-start)*1000))ms \(stage)"
            + (fields.isEmpty ? "" : " " + fields.map(\.text).joined(separator: " "))
        }
    }

    /// Stable only in this process/account and recent working set. Raw refs never leave this lookup.
    struct Identity {
        private var entries: [(ref: String, n: Int)] = []
        private var next = 0
        mutating func number(_ ref: String) -> Int {
            if let found = entries.first(where: { $0.ref == ref }) { return found.n }
            if entries.count >= 256 { entries.removeFirst() }
            next += 1
            entries.append((ref, next))
            return next
        }
    }

    /// Whole records with amortized O(1) eviction. Only playback milestones enter this ring,
    /// so bursts from unrelated background/auth jobs cannot erase the original attempt.
    struct Ring {
        var limit = exportBytes - 256 * 1024
        private var records: [String?] = []
        private var head = 0
        private(set) var bytes = 0
        mutating func add(_ line: String) {
            let cost = line.utf8.count + 1
            guard cost <= limit else { return }
            while bytes + cost > limit, let first = records[head] {
                bytes -= first.utf8.count + 1
                records[head] = nil
                head += 1
            }
            if head >= 1024 && head * 2 >= records.count { records.removeFirst(head); head = 0 }
            records.append(line)
            bytes += cost
        }
        var text: String { records[head...].compactMap { $0 }.joined(separator: "\n") }
    }
}
