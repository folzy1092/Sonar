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
        init(_ key: StaticString, scope: PlaybackOutputWatch.Scope) { text = "\(key)=\(scope.rawValue)" }
        init(_ key: StaticString, output value: PlaybackOutputWatch.Condition) { text = "\(key)=\(value.rawValue)" }
        init(blendID: String) {
            let parts = blendID.split(separator: "-", omittingEmptySubsequences: false)
            let valid = parts.count == 2 && parts[0].utf8.first == 116 && (2...10).contains(parts[0].utf8.count)
                && parts[0].utf8.dropFirst().allSatisfy { (48...57).contains($0) } && parts[1].utf8.count == 4
                && parts[1].utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
            text = "blendId=\(valid ? blendID : "none")"
        }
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

    /// Keep a few complete flights, independently of high-volume ordinary traces. Never cut a row.
    struct Flights {
        private struct Chunk { let op, phase, marker: Int; let text: String }
        private var chunks: [Chunk] = []
        mutating func save(op: Int, phase: Int, marker: Int, text: String) {
            guard !text.isEmpty, text.utf8.count <= 6144, (1...13).contains(phase) else { return }
            chunks.removeAll { $0.op == op && $0.phase == phase && $0.marker == marker }
            if phase == 8 { chunks.removeAll { $0.phase == 8 || $0.phase == 11 } } // latest explicitly requested export
            chunks.append(.init(op: op, phase: phase, marker: marker, text: text))
            let automatic = Set(chunks.filter { $0.phase < 6 }.map(\.op)).sorted().suffix(3)
            let manual = Set(chunks.filter { $0.marker > 0 }.map(\.marker)).sorted().suffix(2)
            chunks.removeAll { ($0.phase < 6 && !automatic.contains($0.op)) || ($0.marker > 0 && !manual.contains($0.marker)) }
        }
        // At most (3*5 + 2*6 + 2) complete entries of 6 KiB.
        var text: String { chunks.map(\.text).joined(separator: "\n") }
    }

    /// Full-resolution numeric rows for the latest user marker, its outcome and latest export;
    /// each has a primary and optional peer. The aggregate archive separately retains two markers.
    struct CompactFlights {
        static let chunkLimit = 64 * 1024
        // Two ≤3-second post windows, not two extra 40-second chunks.
        static func limit(for phase: Int) -> Int { phase == 12 || phase == 13 ? 8192 : chunkLimit }
        private var byPhase: [Int: String] = [:]
        private var currentMarker: Int?
        mutating func save(phase: Int, marker: Int, text: String?) {
            switch phase {
            case 6:
                currentMarker = marker
                for p in [6,7,9,10,12,13] { byPhase.removeValue(forKey:p) }
            case 7,9,10,12,13:
                guard marker > 0, currentMarker == marker else { return }
                if phase == 7 { byPhase.removeValue(forKey:10) }
                if phase == 12 { byPhase.removeValue(forKey:13) }
            case 8: byPhase.removeValue(forKey:11)
            case 11: break
            default: return
            }
            byPhase.removeValue(forKey:phase)
            guard let text, !text.isEmpty, text.utf8.count <= Self.limit(for: phase) else { return }
            byPhase[phase] = text
        }
        var text: String { [6,9,12,13,7,10,8,11].compactMap { byPhase[$0] }.joined(separator:"\n") }
    }

    /// Whole records with amortized O(1) eviction. Only playback milestones enter this ring,
    /// so bursts from unrelated background/auth jobs cannot erase the original attempt.
    struct Ring {
        var limit = exportBytes - 640 * 1024
        // Поколение вывода и замеры двух дек сохраняются отдельно от объёмного потока PLAY.
        // Под метку закрепляем 121 секунду (включая обе граничные секунды). При шквале
        // событий сохраняем по меньшей мере приоритетный срез каждой секунды.
        private struct Row { let sequence: Int, line: String, priority: Int }
        private struct Second {
            var tick = -1, bytes = 0
            var rows: [Row] = []
            mutating func append(_ row: Row, tick: Int) {
                if self.tick != tick { self = Second(tick: tick) }
                let cost = row.line.utf8.count + 1
                // A short handoff/marker burst may contain several full two-deck snapshots.
                // Bound each second (and the export) even when multiple probes coincide.
                let secondLimit = 8 * 1024
                guard cost <= secondLimit else { return }
                while bytes + cost > secondLimit {
                    guard let index = rows.indices.min(by: { rows[$0].priority < rows[$1].priority }),
                          rows[index].priority <= row.priority else { return }
                    bytes -= rows.remove(at: index).line.utf8.count + 1
                }
                rows.append(row)
                bytes += cost
            }
        }
        private var history = Array(repeating: Second(), count: 121)
        private var pinned: [Row] = []
        private var sequence = 0
        private var records: [String?] = []
        mutating func route(_ line: String, uptime: Double, priority: Int, pin: Bool) {
            guard uptime.isFinite, uptime >= 0, uptime < 1e12, line.utf8.count < limit else { return }
            add(line)
            let tick = Int(uptime), index = tick % history.count
            history[index].append(Row(sequence: sequence, line: line, priority: priority), tick: tick)
            if pin {
                pinned = history.filter { $0.tick >= tick - 120 && $0.tick <= tick }
                    .sorted { $0.tick < $1.tick }.flatMap(\.rows)
            }
        }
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
            sequence += 1
            records.append(line)
            bytes += cost
        }
        var text: String {
            // Возвращаем только уже вытесненные замеры. Один снимок в экспорте ровно один раз.
            var first = head, used = bytes, saved: [String] = []
            for row in pinned {
                guard row.sequence <= sequence - (records.count - first) else { break }
                let cost = row.line.utf8.count + 1
                while used + cost > limit, first < records.count {
                    used -= (records[first]?.utf8.count ?? 0) + 1
                    first += 1
                }
                if used + cost <= limit { saved.append(row.line); used += cost }
            }
            return (saved + records[first...].compactMap { $0 }).joined(separator: "\n")
        }
    }
}

/// Diagnostic state only. It never writes to the player. A signal in a tap is not an acoustic measurement.
struct PlaybackOutputWatch {
    enum Condition: String {
        case inactive, hls, settling, seeking, noTap, invalidBuffer, noBlock, staleTap, quietInput, attenuated, liveTap, unmeasured, delayedPoll
        var event: StaticString {
            switch self {
            case .noBlock, .staleTap: return "output.stale"
            case .attenuated: return "output.dsp_silent"
            case .noTap, .unmeasured, .delayedPoll, .invalidBuffer, .seeking, .hls: return "output.unknown"
            default: return "output.monitor"
            }
        }
    }

    // Peak dBFS of this block. -120 is the reporting floor, never "proven silence".
    static func db(_ peak: Float?) -> Int? {
        guard let peak, peak.isFinite, peak >= 0 else { return nil }
        return Int(max(-120, min(24, 20 * log10(Double(max(peak, 0.000001))))).rounded())
    }

    enum Scope: String { case current, preEpoch, invalid, missing, seekPending }

    // Same monotonic clock for an audio callback and the epoch boundary. Compare before rounding to ms.
    static func scope(validAt: Double?, invalidAt: Double?, after start: Double, seeking: Bool) -> Scope {
        if seeking { return .seekPending }
        if let bad = invalidAt, bad > start, bad >= (validAt ?? 0) { return .invalid }
        if let good = validAt, good > start { return .current }
        return validAt != nil || invalidAt != nil ? .preEpoch : .missing
    }

    static func isFresh(_ ageMs: Int) -> Bool { (0..<1500).contains(ageMs) }

    static func classify(expected: Bool, hls: Bool, hasTap: Bool, delayed: Bool,
                         window: Double, ageMs: Int?, scope: Scope, input: Int?, output: Int?) -> Condition {
        guard expected else { return .inactive }
        guard !delayed else { return .delayedPoll }
        guard !hls else { return .hls }
        guard hasTap else { return .noTap }
        if scope == .seekPending { return .seeking }
        if scope == .invalid { return .invalidBuffer } // a newer malformed callback supersedes any saved valid peak
        guard scope == .current, let ageMs else { return window < 1.5 ? .settling : .noBlock }
        guard isFresh(ageMs) else { return .staleTap }
        guard let input, let output else { return .unmeasured } // bypass: don't scan an otherwise untouched buffer
        if input >= -54 && output <= -80 && input - output >= 35 { return .attenuated }
        if input < -54 && output < -54 { return .quietInput }
        return .liveTap
    }

    static func delay(_ elapsed: Double, background: Bool) -> Double {
        // Absolute milestones; a late wake never replays missed samples.
        if !background, let next = [0.25, 1, 3, 5, 10, 15].first(where: { $0 > elapsed + 0.02 }) {
            return max(0.05, next - elapsed)
        }
        return background ? 15 : 5
    }
    private var last: Condition?
    private var lastAt: Double?
    mutating func event(_ condition: Condition, elapsed: Double) -> StaticString? {
        let changed = condition != last
        let recovered = last == .staleTap || last == .noBlock || last == .attenuated || last == .invalidBuffer
        // Sparse stable state once per minute; dense milestones immediately after handoff.
        guard changed || elapsed <= 15.1 || elapsed - (lastAt ?? 0) >= 60 else { return nil }
        last = condition
        lastAt = elapsed
        if changed && recovered && condition == .liveTap { return "output.recovered" } // tap only
        return condition.event
    }
}
