import Foundation

/// Разовая проверка состава сета по двум индексам офлайн-плеера. Строки считаем
/// по вхождениям, место — по файлам. Временный кэш и заготовки дек сюда не входят.
struct SetOffline: Sendable {
    struct Choice: Sendable {
        let slot: Int
        let track: Track
        let stamp: AudioFileStamp
        let analysis: BlendAnalysis?
    }

    let total: Int
    private(set) var ready = 0
    private(set) var bytes: Int64 = 0
    private(set) var analyzed = 0
    private(set) var missing = [Int]()
    private(set) var choice: Choice?

    /// Как и при прогнозе времени, анализ короткого фрагмента не подходит целому треку.
    private static func fullMap(_ map: BlendAnalysis?, for track: Track) -> BlendAnalysis? {
        var item = SetTimeTrack(ref: track.ref, durationMs: Double(track.durationMs), analysis: map, rate: 1)
        item.useFullAnalysis()
        return item.analysis
    }

    static func check(_ slots: [Int], tracks: [Track], excluding: Set<String>, suggest: Bool,
                      files: [DownloadStore.FileSnapshot], maps: URL) -> Self? {
        var report = Self(total: slots.count)
        var used = Set<AudioFileStamp.ID>()
        var known = [String: BlendAnalysis?]()
        for slot in slots {
            guard !Task.isCancelled, tracks.indices.contains(slot) else { return nil }
            let track = tracks[slot], ref = track.ref
            if known[ref] == nil { known[ref] = .some(BlendAnalysisFiles.read([ref], in: maps)[ref]) }
            if fullMap(known[ref] ?? nil, for: track) != nil { report.analyzed += 1 }
            guard track.available, let stamp = files.lazy.compactMap({ $0.stamp(ref) }).first else {
                report.missing.append(slot)
                continue
            }
            report.ready += 1
            if used.insert(stamp.id).inserted { report.bytes += stamp.bytes }
        }

        guard !Task.isCancelled else { return nil }
        guard suggest, report.missing.count == 1, let slot = report.missing.first else { return report }
        let duration = max(0, tracks[slot].durationMs)
        // Порядок файлов в словаре непостоянный. Ближайшая карта выигрывает,
        // при отсутствии карт оставляем первый подходящий файл.
        var pool = [(distance: Int, track: Track, stamp: AudioFileStamp)]()
        var seen = excluding
        for source in files {
            for (ref, entry) in source.entries {
                guard !Task.isCancelled else { return nil }
                let track = entry.track
                guard !seen.contains(ref), track.ref == ref, track.available, track.durationMs > 0,
                      let stamp = source.stamp(ref) else { continue }
                seen.insert(ref)
                pool.append((abs(track.durationMs - duration), track, stamp))
            }
        }
        pool.sort { $0.distance == $1.distance ? $0.track.ref < $1.track.ref : $0.distance < $1.distance }
        for item in pool {
            guard !Task.isCancelled else { return nil }
            let ref = item.track.ref
            let analysis = fullMap(BlendAnalysisFiles.read([ref], in: maps)[ref], for: item.track)
            if report.choice == nil || analysis != nil {
                report.choice = Choice(slot: slot, track: item.track, stamp: item.stamp, analysis: analysis)
            }
            if analysis != nil { break }
        }
        return Task.isCancelled ? nil : report
    }
}
