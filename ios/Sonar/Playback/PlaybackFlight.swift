import Foundation

/// A flight is fixed numeric summaries only: no audio, resource URL, account or port name.
enum PlaybackFlightPhase: Int, Sendable {
    case attached = 1, retiring, early, middle, late, marker, outcome, export, peerMarker, peerOutcome, peerExport, afterMarker, peerAfterMarker
    var edges: [Int] {
        switch self {
        case .attached, .retiring: return [-30, -20, -10, -5, -2, -1, 0]
        case .afterMarker, .peerAfterMarker: return [-2, -1, 0]
        case .early: return [-3, -2, -1, 0]
        case .middle, .late: return [-20, -15, -10, -5, -2, 0]
        case .marker, .outcome, .export, .peerMarker, .peerOutcome, .peerExport: return [-40, -30, -20, -10, -5, -2, -1, 0]
        }
    }
}

enum PlaybackFlight {
    typealias F = PlaybackTrace.Field
    static func ms(_ seconds: Double) -> Int {
        guard seconds.isFinite else { return -1 }
        return Int(max(-999_999_999, min(999_999_999, (seconds * 1000).rounded())))
    }
    static let csvColumns = "firstMs,lastMs,valid,invalid,unknown,signal,quiet,reduced,atten,inputMaxDb,outputMaxDb,cadenceMs,budgetMs,cadenceEndMs,sourceMs,dspMs,drops,sourceCode,geomMask"
    static let stereoColumns = "channelMask,layoutMask,prePairs,preRejected,preLDb,preRDb,preCorrMilli,preHotLMilli,preHotRMilli,postPairs,postRejected,postLDb,postRDb,postCorrMilli,postHotLMilli,postHotRMilli"
    private static func stereoValues(_ s: BlendPCMFlightBucket.Stereo) -> [Int?] {
        [s.pairs, s.rejected, PlaybackOutputWatch.db(s.leftRMS), PlaybackOutputWatch.db(s.rightRMS),
         s.correlationMilli, s.hotLMilli, s.hotRMilli]
    }
    /// Runs on the journal queue, not on the audio thread. Whole measured bins only; '?' is not 0.
    /// The caller records capture/slot/graph/fence in the header, never guessed from a media title.
    static func csv(_ report: BlendPCMFlightReport?, now: Double, graph: Double?, phase: PlaybackFlightPhase,
                    op: Int, gen: Int, marker: Int, at: Int, slot: Int, path: Int, serial: Int, epoch: Int,
                    postStart: Double? = nil) -> String? {
        guard phase.rawValue >= PlaybackFlightPhase.marker.rawValue else { return nil }
        let post = phase == .afterMarker || phase == .peerAfterMarker
        let start: Double
        if post {
            guard let postStart, (2...3).contains(now - postStart) else { return nil }
            start = postStart
        } else { start = now - 40 }
        let all = report?.buckets ?? []
        let eligible = all.filter { graph != nil && path == 0 && $0.graphStartSec == graph &&
            $0.firstSec >= start && $0.lastSec >= $0.firstSec && $0.lastSec <= now }
        let other = all.filter { graph != nil && $0.graphStartSec != graph }.count
        let edges = all.filter { $0.firstSec < start && $0.lastSec >= start || $0.firstSec <= now && $0.lastSec > now }.count
        let stereo = eligible.contains { $0.channelMask != 0 }
        let columns = stereo ? csvColumns + "," + stereoColumns : csvColumns
        let base = "PCM100 v\(stereo ? 2 : 1) op=\(op) gen=\(gen) phase=\(phase.rawValue) marker=\(marker) atMs=\(at) slot=\(slot) path=\(path) serial=\(serial) epoch=\(epoch) graphAgeMs=\(graph.map { ms(now-$0) } ?? -1) windowMs=\(post ? ms(now-start) : 40000) otherGraph=\(other) edge=\(edges) dropTotal=\(report?.droppedTotal ?? -1)"
        // Reserve exact framing plus the largest possible count text. On overflow prefer the recent
        // tail, explicitly reporting every excluded eligible row. Formatting never invents empty bins.
        var left = PlaybackTrace.CompactFlights.limit(for: phase.rawValue) - (base + " rows=450 omitted=450\n" + columns).utf8.count
        var rows: [String] = []
        func time(_ ms: Double) -> String { ms >= 0 && ms.isFinite ? String(Self.ms(ms/1000)) : "?" }
        for b in eligible.suffix(450).reversed() {
            let counts = [ms(b.firstSec-now),ms(b.lastSec-now),b.valid,b.invalid,b.unknown,b.signal,b.quiet,b.reduced,b.attenuated]
            let levels = [b.maxInputPeak,b.maxOutputPeak].map { PlaybackOutputWatch.db($0).map(String.init) ?? "?" }
            let timing = [time(b.maxCadenceMs),time(b.budgetAtMaxCadenceMs),
                b.cadenceEndSec > 0 ? String(ms(b.cadenceEndSec-now)) : "?",time(b.maxSourceMs),time(b.maxDSPMs)]
            let tail = [b.droppedBeforeOrWithin,Int(b.lastError),Int(b.invalidMask)].map(String.init)
            let shapes = stereo ? ([b.channelMask, b.layoutMask].map(String.init) +
                (stereoValues(b.beforeStereo) + stereoValues(b.afterStereo)).map { $0.map(String.init) ?? "?" }) : []
            let row = "B," + (counts.map(String.init) + levels + timing + tail + shapes).joined(separator: ",")
            let cost = row.utf8.count+1
            guard cost <= left else { break }
            left -= cost; rows.append(row)
        }
        let head = base + " rows=\(rows.count) omitted=\(eligible.count-rows.count)\n" + columns
        return ([head] + rows.reversed()).joined(separator: "\n")
    }

    // age/gaps are relative to the ACTUAL capture; do not interpolate missing callbacks.
    static func rows(_ report: BlendPCMFlightReport?, now: Double, graph: Double?, phase: PlaybackFlightPhase,
                     context: [F]) -> [[F]] {
        let edges = phase.edges, buckets = report?.buckets ?? []
        var rows: [[F]] = zip(edges, edges.dropFirst()).map { lo, hi in
            let a = now + Double(lo), z = now + Double(hi)
            let all = buckets.filter { $0.firstSec >= a && ($0.firstSec < z || (hi == 0 && $0.firstSec == now)) }
            let good = all.filter { graph != nil && $0.graphStartSec == graph && $0.lastSec <= z }
            var fields: [F] = [.init("fromMs", lo * 1000), .init("toMs", hi * 1000), .init("bins", good.count),
                .init("otherGraph", all.filter { $0.graphStartSec != graph }.count),
                .init("crossEdge", buckets.filter { $0.firstSec < a && $0.lastSec >= a || $0.firstSec < z && $0.lastSec > z }.count),
                .init("dropTotal", report?.droppedTotal ?? -1)]
            // Empty has no counts or levels: in particular, it does not mean a silent source.
            guard let first = good.first, let last = good.last else { return context + fields }
            func sum(_ key: KeyPath<BlendPCMFlightBucket, Int>) -> Int { good.reduce(0) { $0 + $1[keyPath: key] } }
            func peakMs(_ value: Double?) -> Int {
                guard let value, value.isFinite, value >= 0 else { return -1 }
                return Int(min(999_999_999, value.rounded()))
            }
            let worst = good.max { $0.maxCadenceMs < $1.maxCadenceMs }
            fields += [.init("firstMs", ms(first.firstSec-now)), .init("lastMs", ms(last.lastSec-now)),
                .init("valid", sum(\.valid)), .init("invalid", sum(\.invalid)), .init("unknown", sum(\.unknown)),
                .init("quiet", sum(\.quiet)), .init("reduced", sum(\.reduced)), .init("atten", sum(\.attenuated)), .init("signal", sum(\.signal)),
                .init("frames", sum(\.frames)), .init("requested", sum(\.requestedFrames)),
                .init("programBlocks", sum(\.activeProgramBlocks)), .init("dipBlocks", sum(\.dipBlocks)),
                .init("geomMask", Int(good.reduce(UInt32(0)) { $0 | UInt32($1.invalidMask) })),
                .init("sourceFlags", Int(good.reduce(UInt32(0)) { $0 | $1.flags })),
                .init("drops", sum(\.droppedBeforeOrWithin)),
                .init("cadenceMs", peakMs(worst?.maxCadenceMs)), .init("budgetMs", peakMs(worst?.budgetAtMaxCadenceMs)),
                .init("sourceMs", peakMs(good.map(\.maxSourceMs).max())), .init("dspMs", peakMs(good.map(\.maxDSPMs).max()))]
            if let worst, worst.maxCadenceMs >= 0, worst.cadenceEndSec > 0 {
                fields.append(.init("cadenceEndMs", ms(worst.cadenceEndSec-now)))
            }
            let channelMask = good.reduce(0) { $0 | $1.channelMask }
            if channelMask != 0 {
                var pre = BlendPCMFlightBucket.Stereo(), post = BlendPCMFlightBucket.Stereo()
                for b in good { pre.merge(b.beforeStereo); post.merge(b.afterStereo) }
                let keys: [StaticString] = ["channelMask", "layoutMask", "prePairs", "preRejected", "preLDb", "preRDb",
                    "preCorrMilli", "preHotLMilli", "preHotRMilli", "postPairs", "postRejected", "postLDb", "postRDb",
                    "postCorrMilli", "postHotLMilli", "postHotRMilli"]
                let values = [channelMask, good.reduce(0) { $0 | $1.layoutMask }].map(Optional.some) +
                    stereoValues(pre) + stereoValues(post)
                for (key, value) in zip(keys, values) {
                    if let value { fields.append(.init(key, value)) }
                }
            }
            // Maxima may come from different frames/blocks. NEVER subtract them to infer attenuation.
            if let db = PlaybackOutputWatch.db(good.compactMap(\.maxInputPeak).max()) { fields.append(.init("inputMaxDb", db)) }
            if let db = PlaybackOutputWatch.db(good.compactMap(\.maxOutputPeak).max()) { fields.append(.init("outputMaxDb", db)) }
            if let e = good.last(where: { $0.lastError != 0 }) { fields.append(.init("sourceCode", Int(e.lastError))) }
            if let start = first.firstMediaMs { fields.append(.init("firstMediaMs", peakMs(start))) }
            if let end = last.lastMediaMs { fields.append(.init("lastMediaMs", peakMs(end))) }
            return context + fields
        }
        // Keep separate hot 100ms buckets even when two rate writes lie in the same multi-second interval.
        // Top two per class, chronologically ordered; not an exhaustive sample trace.
        let eligible = buckets.filter { graph != nil && $0.graphStartSec == graph &&
            $0.firstSec >= now + Double(edges[0]) && $0.lastSec <= now }
        var hot: [Double: BlendPCMFlightBucket] = [:]
        func select(_ score: (BlendPCMFlightBucket) -> Double) {
            for b in eligible.filter({ score($0) > 0 }).sorted(by: {
                let x = score($0), y = score($1)
                return x == y ? $0.firstSec < $1.firstSec : x > y
            }).prefix(2) { hot[b.firstSec] = b }
        }
        select { $0.maxCadenceMs >= 0 && $0.budgetAtMaxCadenceMs > 0 ?
            $0.maxCadenceMs - $0.budgetAtMaxCadenceMs - 20 : 0 }
        select { Double($0.invalid + $0.attenuated) }
        if eligible.contains(where: { $0.signal > 0 }) {
            select { $0.quiet > 0 && $0.quiet == $0.valid ? Double($0.quiet) : 0 }
        }
        for b in hot.values.sorted(by: { $0.firstSec < $1.firstSec }) {
            var peaks: [F] = []
            if let db = PlaybackOutputWatch.db(b.maxInputPeak) { peaks.append(.init("inputMaxDb", db)) }
            if let db = PlaybackOutputWatch.db(b.maxOutputPeak) { peaks.append(.init("outputMaxDb", db)) }
            rows.append(context + peaks + [.init("detail", 1), .init("firstMs", ms(b.firstSec-now)), .init("lastMs", ms(b.lastSec-now)),
                .init("invalid", b.invalid), .init("atten", b.attenuated), .init("signal", b.signal), .init("quiet", b.quiet),
                .init("sourceMs", b.maxSourceMs < 0 ? -1 : ms(b.maxSourceMs/1000)),
                .init("dspMs", b.maxDSPMs < 0 ? -1 : ms(b.maxDSPMs/1000)),
                .init("programBlocks", b.activeProgramBlocks), .init("dipBlocks", b.dipBlocks),
                .init("drops", b.droppedBeforeOrWithin), .init("geomMask", Int(b.invalidMask)),
                .init("cadenceMs", b.maxCadenceMs < 0 ? -1 : ms(b.maxCadenceMs/1000)),
                .init("budgetMs", b.budgetAtMaxCadenceMs < 0 ? -1 : ms(b.budgetAtMaxCadenceMs/1000)),
                .init("cadenceEndMs", b.cadenceEndSec > 0 ? ms(b.cadenceEndSec-now) : -1)])
        }
        return rows
    }
}
